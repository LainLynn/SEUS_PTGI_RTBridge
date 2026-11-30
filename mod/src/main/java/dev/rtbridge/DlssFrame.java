package dev.rtbridge;

import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.rtbridge.mixin.VulkanCommandEncoderAccessor;
import net.irisshaders.iris.targets.RenderTarget;
import net.irisshaders.iris.targets.RenderTargets;
import net.irisshaders.iris.uniforms.SystemTimeUniforms;

import java.util.List;

/**
 * Per-frame DLSS for SEUS PTGI HRR. The patched pack's composite6 (DLSS_ENABLED) writes colortex3, 5, 8, 9, 10;
 * we recognise that pass by its outputs, run DLSS on colortex8 (colour) + colortex9 (motion vectors) + depth
 * + colortex10 (entity/hand mask: favour the current frame where there are no motion vectors),
 * and copy the upscaled linear-HDR result into colortex12, which the patched composite7 reads next.
 */
final class DlssFrame {
    private static final int[] DLSS_PASS_OUTPUTS = {8, 9, 10, 12};
    /** Ray Reconstruction variant of the pass: + diffuse albedo, normal/roughness, specular albedo guides. */
    private static final int[] DLSS_RR_PASS_OUTPUTS = {8, 9, 10, 12, 13, 14, 15};
    private static final int OUTPUT_RR_DIFFUSE_ALBEDO = 4, OUTPUT_RR_NORMAL_ROUGHNESS = 5, OUTPUT_RR_SPECULAR_ALBEDO = 6;
    private static final int OUTPUT_COLOR = 0;      // colortex8: render-res linear HDR colour
    private static final int OUTPUT_MV = 1;         // colortex9: motion vectors
    private static final int OUTPUT_MASK = 2;       // colortex10: "trust current frame" mask
    private static final int OUTPUT_HDR_RESULT = 3; // colortex12: DLSS writes here, composite7 reads it
    static final int RESULT_COLORTEX = 12;
    private static final int PERF_QUALITY_MAX_PERF = 0; // DLSS "Performance": exactly the 50% SEUS HRR renders at
    private static final int FLAG_IS_HDR = 1;
    private static final int FLAG_MV_LOW_RES = 1 << 1;
    private static final int FLAG_AUTO_EXPOSURE = 1 << 6;
    private static final int FLAG_DEPTH_INVERTED = 1 << 3;
    private static final int MAX_CONSECUTIVE_FAILURES = 5;

    private final NativeBridge bridge;
    private final VulkanDevice device;
    private final DlssConfig config;

    private int failures;
    private int lastConfigGeneration = -1;
    private int lastSeenGeneration = -1;
    private boolean loggedFirstFrame;
    private long framesEvaluated;

    private final FrameGen frameGen;

    DlssFrame(NativeBridge bridge, VulkanDevice device, DlssConfig config, FrameGen frameGen) {
        this.bridge = bridge;
        this.device = device;
        this.config = config;
        this.frameGen = frameGen;
    }

    /** Called after every Iris composite/deferred pass draw. Cheap unless the pass is the DLSS input pass. */
    void afterPass(RenderTargets targets, List<GpuTextureView> outputs) {
        if (outputs == null) return;
        boolean rr;
        if (matches(targets, outputs, DLSS_PASS_OUTPUTS)) rr = false;
        else if (matches(targets, outputs, DLSS_RR_PASS_OUTPUTS)) rr = true;
        else return;

        config.refresh();
        boolean reloaded = config.generation() != lastSeenGeneration; // Reflex may have done the refresh already
        lastSeenGeneration = config.generation();
        if (reloaded) {
            failures = 0; // give it another go after a config edit
            frameGen.onConfigReloaded();
        }
        if (!config.enabled || failures >= MAX_CONSECUTIVE_FAILURES) return;

        try {
            evaluate(targets, outputs, rr);
        } catch (Throwable t) {
            failures++;
            RTBridge.LOGGER.error("[RTBridge] Frame failed ({} of {} before DLSS pauses)", failures, MAX_CONSECUTIVE_FAILURES, t);
        }
    }

    /** Same colortex set as expected, in any order. */
    static boolean matchesAnyOrder(RenderTargets targets, List<GpuTextureView> outputs, int[] expected) {
        if (outputs.size() != expected.length) return false;
        int[] got = new int[expected.length];
        for (int i = 0; i < got.length; i++) got[i] = colortexIndexOf(targets, outputs.get(i));
        int[] want = expected.clone();
        java.util.Arrays.sort(got);
        java.util.Arrays.sort(want);
        return java.util.Arrays.equals(got, want);
    }

    static boolean matches(RenderTargets targets, List<GpuTextureView> outputs, int[] expected) {
        if (outputs.size() != expected.length) return false;
        for (int i = 0; i < expected.length; i++) {
            if (colortexIndexOf(targets, outputs.get(i)) != expected[i]) return false;
        }
        return true;
    }

    private void evaluate(RenderTargets targets, List<GpuTextureView> outputs, boolean rr) {
        VulkanGpuTextureView colorView = (VulkanGpuTextureView) outputs.get(OUTPUT_COLOR);
        VulkanGpuTextureView mvView = (VulkanGpuTextureView) outputs.get(OUTPUT_MV);
        VulkanGpuTexture color = (VulkanGpuTexture) colorView.texture();
        VulkanGpuTexture mv = (VulkanGpuTexture) mvView.texture();
        VulkanGpuTextureView dstView = (VulkanGpuTextureView) outputs.get(OUTPUT_HDR_RESULT);
        VulkanGpuTexture dst = (VulkanGpuTexture) dstView.texture();
        // colortex12 is created with storage usage (RenderTargetsMixin) so DLSS can write into it directly.
        boolean direct = (dst.usage() & RenderTarget.USAGE_STORAGE) != 0;
        VulkanGpuTextureView maskView = config.entityMask ? (VulkanGpuTextureView) outputs.get(OUTPUT_MASK) : null;
        VulkanGpuTexture mask = maskView != null ? (VulkanGpuTexture) maskView.texture() : null;
        VulkanGpuTexture depth = (VulkanGpuTexture) targets.getDepthTexture();

        int outW = dst.getWidth(0), outH = dst.getHeight(0);
        int renderW = outW / 2, renderH = outH / 2; // SEUS HRR renders the scene into one quadrant
        int baseY = 0; // the render image starts at row 0 (OpenGL memory layout kept by Iris)

        // Jitter must match the patched pack's shaders.properties (DLSS_ENABLED branch):
        // 32-phase Halton(2,3), n = frameCounter % 32 + 1, JitterSampleOffset = (h*2-1)/viewWidth in NDC,
        // which is (h*2-1)/2 render pixels because the render image occupies one framebuffer quadrant.
        int phase = Math.floorMod(SystemTimeUniforms.COUNTER.getAsInt(), 32);
        float jx = halton(phase + 1, 2);
        float jy = halton(phase + 1, 3);
        float jitterX = (jx * 2f - 1f) * 0.5f;
        float jitterY = (jy * 2f - 1f) * 0.5f;

        boolean reset = lastConfigGeneration != config.generation();
        lastConfigGeneration = config.generation();

        long cmd = ((VulkanCommandEncoderAccessor) device.createCommandEncoder()).rtBridge$commandBuffer().address();
        long[] handles = {cmd, color.vkImage(), colorView.vkImageView(), depth.vkImage(), mv.vkImage(), mvView.vkImageView(), dst.vkImage(),
                mask != null ? mask.vkImage() : 0L, maskView != null ? maskView.vkImageView() : 0L,
                direct ? dst.vkImage() : 0L, direct ? dstView.vkImageView() : 0L,
                guideImage(outputs, rr, OUTPUT_RR_DIFFUSE_ALBEDO), guideView(outputs, rr, OUTPUT_RR_DIFFUSE_ALBEDO),
                guideImage(outputs, rr, OUTPUT_RR_SPECULAR_ALBEDO), guideView(outputs, rr, OUTPUT_RR_SPECULAR_ALBEDO),
                guideImage(outputs, rr, OUTPUT_RR_NORMAL_ROUGHNESS), guideView(outputs, rr, OUTPUT_RR_NORMAL_ROUGHNESS)};
        int[] ints = {
                VulkanConst.toVk(color.getFormat()), color.getWidth(0), color.getHeight(0),
                VulkanConst.toVk(depth.getFormat()), depth.getWidth(0), depth.getHeight(0),
                VulkanConst.toVk(mv.getFormat()), mv.getWidth(0), mv.getHeight(0),
                VulkanConst.toVk(dst.getFormat()), outW, outH,
                renderW, renderH, 0, baseY,
                reset || rr != lastFrameWasRR ? 1 : 0, PERF_QUALITY_MAX_PERF,
                FLAG_IS_HDR | FLAG_AUTO_EXPOSURE | FLAG_MV_LOW_RES | FLAG_DEPTH_INVERTED /* MC 26.x uses reverse-Z */,
                rr ? config.rrPreset : config.preset,
                mask != null ? VulkanConst.toVk(mask.getFormat()) : 0, mask != null ? mask.getWidth(0) : 0, mask != null ? mask.getHeight(0) : 0,
                0, // unused (was the depth probe)
                rr ? 1 : 0,
                guideInfo(outputs, rr, OUTPUT_RR_DIFFUSE_ALBEDO, 0), guideInfo(outputs, rr, OUTPUT_RR_DIFFUSE_ALBEDO, 1), guideInfo(outputs, rr, OUTPUT_RR_DIFFUSE_ALBEDO, 2),
                guideInfo(outputs, rr, OUTPUT_RR_SPECULAR_ALBEDO, 0), guideInfo(outputs, rr, OUTPUT_RR_SPECULAR_ALBEDO, 1), guideInfo(outputs, rr, OUTPUT_RR_SPECULAR_ALBEDO, 2),
                guideInfo(outputs, rr, OUTPUT_RR_NORMAL_ROUGHNESS, 0), guideInfo(outputs, rr, OUTPUT_RR_NORMAL_ROUGHNESS, 1), guideInfo(outputs, rr, OUTPUT_RR_NORMAL_ROUGHNESS, 2)};
        lastFrameWasRR = rr;
        float[] floats = {jitterX, jitterY, renderW, renderH};

        int r = bridge.evaluateFrame(handles, ints, floats);
        if (r == 2) {
            RTBridge.LOGGER.info("[RTBridge] {} feature created: {}x{} -> {}x{} (Performance, preset {}), colour fmt {}, depth fmt {}, mv fmt {}, out fmt {}, output {}",
                    rr ? "Ray Reconstruction" : "DLSS Super Resolution", renderW, renderH, outW, outH,
                    rr ? config.rrPresetName : config.presetName, ints[0], ints[3], ints[6], ints[9], direct ? "direct" : "via copy");
        } else if (r != NativeBridge.NGX_SUCCESS) {
            failures++;
            RTBridge.LOGGER.error("[RTBridge] DLSS evaluate failed: 0x{} {} ({} of {} before DLSS pauses; edit config.properties to retry)",
                    Integer.toHexString(r), bridge.lastError(), failures, MAX_CONSECUTIVE_FAILURES);
            return;
        }
        failures = 0;
        framesEvaluated++;
        lastEvaluatedAtCounter = SystemTimeUniforms.COUNTER.getAsInt();
        frameGen.onDlssPass(depth, mvView, renderW, renderH, 0, baseY, jitterX, jitterY, floats[2], floats[3], true);
        if (config.logTiming) logTiming();
        if (!loggedFirstFrame) {
            loggedFirstFrame = true;
            RTBridge.LOGGER.info("[RTBridge] First DLSS frame evaluated (jitter phase {} -> {}, {})", phase, jitterX, jitterY);
        }
    }

    private boolean lastFrameWasRR;

    /** Iris frame counter of the last DLSS evaluation (the pack uses the DLSS jitter sequence while DLSS runs). */
    static volatile int lastEvaluatedAtCounter = Integer.MIN_VALUE / 2;

    static boolean recentlyEvaluated() {
        return RayTracing.ranRecently(SystemTimeUniforms.COUNTER.getAsInt(), lastEvaluatedAtCounter);
    }

    private static long guideImage(List<GpuTextureView> outputs, boolean rr, int index) {
        return rr ? ((VulkanGpuTexture) outputs.get(index).texture()).vkImage() : 0L;
    }

    private static long guideView(List<GpuTextureView> outputs, boolean rr, int index) {
        return rr ? ((VulkanGpuTextureView) outputs.get(index)).vkImageView() : 0L;
    }

    /** what: 0 = VkFormat, 1 = width, 2 = height */
    private static int guideInfo(List<GpuTextureView> outputs, boolean rr, int index, int what) {
        if (!rr) return 0;
        GpuTexture t = outputs.get(index).texture();
        return switch (what) {
            case 0 -> VulkanConst.toVk(t.getFormat());
            case 1 -> t.getWidth(0);
            default -> t.getHeight(0);
        };
    }

    private long lastTimingLog = System.currentTimeMillis();

    /** Every 15 s: average GPU time of the DLSS block (barriers + DLSS + copy if any). */
    private void logTiming() {
        long now = System.currentTimeMillis();
        if (now - lastTimingLog < 15000) return;
        lastTimingLog = now;
        float us = bridge.readGpuTimeUs();
        if (us >= 0) RTBridge.LOGGER.info("[RTBridge] {} GPU time: {} ms per frame (average over the last 15 s)",
                lastFrameWasRR ? "Ray Reconstruction" : "DLSS", String.format("%.3f", us / 1000f));
    }

    void release() {
        bridge.releaseFrameResources();
        loggedFirstFrame = false;
    }

    static int colortexIndexOf(RenderTargets targets, GpuTextureView view) {
        GpuTexture tex = view.texture();
        for (int i = 0; i < targets.getRenderTargetCount(); i++) {
            RenderTarget t;
            try {
                t = targets.get(i);
                if (t == null) continue;
                if (t.getTextureView(false, false).texture() == tex || t.getTextureView(true, false).texture() == tex) return i;
            } catch (RuntimeException ignored) {
                // target not allocated
            }
        }
        return -1;
    }

    private static float halton(int index, int base) {
        double f = 1, r = 0;
        for (int i = index; i > 0; i /= base) {
            f /= base;
            r += f * (i % base);
        }
        return (float) r;
    }
}
