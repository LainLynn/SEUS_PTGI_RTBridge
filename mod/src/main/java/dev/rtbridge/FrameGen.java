package dev.rtbridge;

import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface;
import dev.rtbridge.mixin.FrontendGpuSurfaceAccessor;
import dev.rtbridge.mixin.VulkanCommandEncoderAccessor;
import dev.rtbridge.mixin.VulkanGpuSurfaceAccessor;
import net.irisshaders.iris.uniforms.CameraUniforms;
import net.irisshaders.iris.uniforms.CapturedRenderingState;
import com.mojang.renderpearl.api.device.GpuSurface;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.joml.Vector3d;

/**
 * DLSS Frame Generation. Inputs are captured during the frame; FG runs where Minecraft would blit to the swapchain.
 * Minecraft's acquire/blit/present are redirected. The real frame is copied into a ring slot and FG writes
 * the generated frame next to it; after Minecraft's submit the slot goes to the native present thread, which (on its
 * own queue) presents the generated frame, waits half a frame interval, then presents the real frame.
 *
 * Per frame: DLSS pass -> {@link #onDlssPass} (depth copy, MV/jitter), Iris final pass -> {@link #afterFinalPass}
 * (HUD-less copy), acquire -> {@link #beginFrame}, blit -> {@link #handoff},
 * present -> {@link #queuePresent}.
 *
 * Frame Warp ({@link FrameWarp}) uses the same captures and present thread, also with Frame Generation off.
 */
final class FrameGen {
    private static final int MAX_CONSECUTIVE_FAILURES = 5;

    private final NativeBridge bridge;
    private final VulkanDevice device;
    private final DlssConfig config;

    // Captured this frame
    private boolean dlssThisFrame, hudlessThisFrame;
    private long mvImage, mvView;
    private int mvFormat, mvW, mvH, renderW, renderH, baseX, baseY;
    private float jitterX, jitterY, mvScaleX, mvScaleY;
    private boolean depthInverted;

    // Previous frame (for clip-to-previous-clip)
    private final Matrix4f prevViewProj = new Matrix4f();
    private final Vector3d prevCameraPos = new Vector3d();
    private boolean havePrev;
    private boolean needReset = true;
    private int lastConfigGeneration = -1;

    private static final int VK_ERROR_OUT_OF_DATE_KHR = -1000001004;
    private static final int VK_SUBOPTIMAL_KHR = 1000001003;

    private int failures;
    private boolean loggedFirst;
    private long lastTimingLog = System.currentTimeMillis();

    /** The GPU/driver supports DLSS Frame Generation (set after NGX init). FSR frame generation runs anywhere. */
    boolean supported;
    private boolean lastBackendFsr;
    private boolean loggedBackend;

    /** True if this frame uses FSR, false for DLSS (only meaningful while {@link #enabled()}). */
    private boolean useFsr() {
        return config.frameGeneration == 3 || (config.frameGeneration == 1 && !supported);
    }

    FrameGen(NativeBridge bridge, VulkanDevice device, DlssConfig config) {
        this.bridge = bridge;
        this.device = device;
        this.config = config;
    }

    boolean enabled() {
        if (failures >= MAX_CONSECUTIVE_FAILURES) return false;
        return switch (config.frameGeneration) {
            case 1, 3 -> true;
            case 2 -> supported;
            default -> false;
        };
    }

    /** The present thread shows the frames: for Frame Generation, Frame Warp or both. */
    private boolean active() {
        return enabled() || (FrameWarp.wanted() && failures < MAX_CONSECUTIVE_FAILURES);
    }

    private long commandBuffer() {
        return ((VulkanCommandEncoderAccessor) device.createCommandEncoder()).rtBridge$commandBuffer().address();
    }

    /** From the DLSS pass: keep depth (copied) and the motion vectors / jitter for this frame. */
    void onDlssPass(VulkanGpuTexture depth, VulkanGpuTextureView mv, int renderW, int renderH, int baseX, int baseY,
                    float jitterX, float jitterY, float mvScaleX, float mvScaleY, boolean depthInverted) {
        if (!active()) return;
        int r = bridge.fgCaptureDepth(commandBuffer(), depth.vkImage(), VulkanConst.toVk(depth.getFormat()), renderW, renderH, baseX, baseY);
        if (r != NativeBridge.NGX_SUCCESS) {
            fail("depth capture failed: 0x" + Integer.toHexString(r) + " " + bridge.lastError());
            return;
        }
        GpuTexture mvTex = mv.texture();
        this.mvImage = ((VulkanGpuTexture) mvTex).vkImage();
        this.mvView = mv.vkImageView();
        this.mvFormat = VulkanConst.toVk(mvTex.getFormat());
        this.mvW = mvTex.getWidth(0);
        this.mvH = mvTex.getHeight(0);
        this.renderW = renderW;
        this.renderH = renderH;
        this.baseX = baseX;
        this.baseY = baseY;
        this.jitterX = jitterX;
        this.jitterY = jitterY;
        this.mvScaleX = mvScaleX;
        this.mvScaleY = mvScaleY;
        this.depthInverted = depthInverted;
        this.dlssThisFrame = true;
    }

    /** After Iris's final pass, before the HUD: keep a HUD-less copy of the frame. */
    void afterFinalPass() {
        if (!active() || !dlssThisFrame || Hdr.active()) return; // HDR: the HUD-less image comes from Hdr at the blit
        capture(Minecraft.getInstance().gameRenderer.mainRenderTarget().getColorTexture());
    }

    /** HDR: the PQ encoded frame without the HUD (same format as the frame FG gets). */
    void captureHudless(GpuTexture hudless) {
        if (!active() || !dlssThisFrame) return;
        capture(hudless);
    }

    private void capture(GpuTexture color) {
        try {
            if (!(color instanceof VulkanGpuTexture vt)) return;
            int r = bridge.fgCaptureHudless(commandBuffer(), vt.vkImage(), VulkanConst.toVk(vt.getFormat()), vt.getWidth(0), vt.getHeight(0));
            hudlessThisFrame = r == NativeBridge.NGX_SUCCESS;
            if (!hudlessThisFrame) fail("HUD-less capture failed: 0x" + Integer.toHexString(r) + " " + bridge.lastError());
        } catch (Throwable t) {
            fail("HUD-less capture failed: " + t);
        }
    }

    /** Minecraft presents this frame itself (FG off): forget this frame's captures. */
    void skipFrame() {
        dlssThisFrame = false;
        hudlessThisFrame = false;
    }

    // ---- Mode "on": present thread ------------------------------------------------------------------

    private boolean presentingThisFrame;
    private boolean presenterStarted;
    private int pendingSlot = -1;
    private boolean pendingHasGen;
    private boolean lastWide;
    private long lastStatsLog = System.currentTimeMillis();
    private long lastPresentedCount, lastSkippedCount;

    /** Frame start (instead of Minecraft's acquire): decide who presents this frame. */
    boolean beginFrame() {
        boolean want = active() && RTBridge.presentQueueFamily() >= 0;
        if (want && !presenterStarted) {
            presenterStarted = bridge.fgpStart(RTBridge.presentQueueFamily(), RTBridge.presentQueueIndex(), Reflex.available) == 1;
            if (presenterStarted) RTBridge.LOGGER.info("[RTBridge] Present thread started (queue family {}, index {})",
                    RTBridge.presentQueueFamily(), RTBridge.presentQueueIndex());
            else fail("could not start the present thread: " + bridge.lastError());
            want = presenterStarted;
        }
        if (!want && presentingThisFrame) {
            // Leaving present-thread mode: let it finish before Minecraft uses the swapchain again.
            bridge.fgpDrain(1000);
        }
        presentingThisFrame = want;
        return want;
    }

    boolean presentingThisFrame() {
        return presentingThisFrame;
    }

    /** Instead of Minecraft's blit: copy the real frame into a ring slot and generate the in-between frame next to it. */
    void handoff(GpuTextureView source) {
        pendingSlot = -1;
        pendingHasGen = false;
        try {
            if (!(source instanceof VulkanGpuTextureView sv) || !(sv.texture() instanceof VulkanGpuTexture st)) return;
            long[] gen = new long[2];
            int slot = bridge.fgpPrepare(commandBuffer(), st.vkImage(), VulkanConst.toVk(st.getFormat()), st.getWidth(0), st.getHeight(0), gen);
            if (slot < 0) {
                fail("no free frame slot (present thread stalled?) " + bridge.lastError());
                return;
            }
            pendingSlot = slot;
            boolean warp = FrameWarp.capture(commandBuffer(), slot, dlssThisFrame && hudlessThisFrame);
            boolean wide = FrameWarp.shown() < 1f;
            if (wide != lastWide) needReset = true; // (Frame Generation gets other pictures from here on)
            lastWide = wide;
            if (wide && !warp) { // only the warp can show a generated wide picture
                skipFrame();
                needReset = true;
            } else {
                pendingHasGen = generate(source, gen[0], gen[1], wide);
            }
        } catch (Throwable t) {
            fail("handoff failed: " + t);
        }
    }

    /** Instead of Minecraft's present (after its submit): queue the slot for the present thread. */
    void queuePresent() {
        if (pendingSlot < 0) return;
        try {
            VulkanCommandEncoderAccessor enc = (VulkanCommandEncoderAccessor) device.createCommandEncoder();
            long timeline = enc.rtBridge$submitSemaphore();
            long value = enc.rtBridge$currentSubmitIndex() - 1; // submit() signalled the old index, then incremented
            VulkanGpuSurfaceAccessor sc = surface();
            if (sc == null) return;
            bridge.fgpQueue(pendingSlot, timeline, value, pendingHasGen, sc.rtBridge$swapchain(), sc.rtBridge$width(), sc.rtBridge$height(),
                    Reflex.presentId());
            int err = bridge.fgpTakeError();
            if (err == VK_ERROR_OUT_OF_DATE_KHR || err == VK_SUBOPTIMAL_KHR) {
                // Minecraft recreates the swapchain next frame (its configure hook drains us first)
                sc.rtBridge$setOutOfDate(true);
                sc.rtBridge$setSuboptimal(true);
            } else if (err != 0) {
                fail("present thread error: VkResult " + err);
            }
            logPresentStats();
        } catch (Throwable t) {
            fail("queueing the frame failed: " + t);
        } finally {
            pendingSlot = -1;
        }
    }

    /** Before Minecraft (re)configures or destroys the swapchain: nothing of ours may still be using it. */
    void beforeSwapchainChange() {
        if (!presenterStarted) return;
        // Minecraft must not recreate/destroy the swapchain while the present thread still uses it. Frames for a
        // broken swapchain are dropped immediately, so this normally takes at most one in-flight present.
        long deadline = System.currentTimeMillis() + 10000;
        while (true) {
            if (bridge.fgpDrain(500) == 1 && bridge.fgpInvalidateSwapchain() == 1) return; // re-read images next time
            if (System.currentTimeMillis() > deadline) {
                RTBridge.LOGGER.error("[RTBridge] Present thread still busy after 10 s; continuing (may be unsafe)");
                return;
            }
        }
    }

    private static VulkanGpuSurfaceAccessor surface() {
        GpuSurface surface = Minecraft.getInstance().windowSurface();
        return ((FrontendGpuSurfaceAccessor) surface).rtBridge$backend() instanceof VulkanGpuSurface backend
                ? (VulkanGpuSurfaceAccessor) backend : null;
    }

    private void logPresentStats() {
        if (!config.logTiming) return;
        long now = System.currentTimeMillis();
        if (now - lastStatsLog < 15000) return;
        double secs = (now - lastStatsLog) / 1000.0;
        lastStatsLog = now;
        long[] st = bridge.fgpStats();
        RTBridge.LOGGER.info("[RTBridge] Presenting {} fps ({} generated frames skipped to catch up), frame interval {} ms; GPU done {} ms after the hand-off, real frame {} ms after the generated one; pictures {} ms off an even rhythm, {}% clearly uneven",
                String.format("%.1f", (st[0] - lastPresentedCount) / secs), st[1] - lastSkippedCount, String.format("%.2f", st[2] / 1000.0),
                String.format("%.1f", st[3] / 1000.0), String.format("%.1f", st[4] / 1000.0),
                String.format("%.1f", st[5] / 1000.0), String.format("%.1f", st[6] / 10.0));
        lastPresentedCount = st[0];
        lastSkippedCount = st[1];
    }

    /**
     * Runs FG for this frame into (outImage, outView). True if a frame was generated.
     * wide: from the uncropped pictures without the HUD (Frame Warp crops the result and adds the HUD).
     */
    private boolean generate(GpuTextureView source, long outImage, long outView, boolean wide) {
        boolean ran = dlssThisFrame;
        boolean hadHudless = hudlessThisFrame;
        dlssThisFrame = false;
        hudlessThisFrame = false;
        if (!enabled()) {
            needReset = true;
            return false;
        }
        if (!ran) {           // no world / DLSS off this frame: restart FG history next time
            needReset = true;
            havePrev = false;
            return false;
        }
        if (lastConfigGeneration != config.generation()) {
            lastConfigGeneration = config.generation();
            needReset = true;
        }
        try {
            if (!(source instanceof VulkanGpuTextureView sv) || !(sv.texture() instanceof VulkanGpuTexture st)) return false;

            // Camera data from Iris (camera-relative view, as the shaders use it)
            Matrix4f view = new Matrix4f(CapturedRenderingState.INSTANCE.getGbufferModelView());
            Matrix4f proj = new Matrix4f(CapturedRenderingState.INSTANCE.getGbufferProjection());
            Vector3d camPos = new Vector3d(CameraUniforms.getUnshiftedCameraPosition());
            Matrix4f viewProj = new Matrix4f(proj).mul(view);
            Matrix4f invViewProj = new Matrix4f(viewProj).invert();
            Matrix4f clipToPrevClip;
            if (havePrev) {
                Vector3d d = new Vector3d(camPos).sub(prevCameraPos);
                // prevClip = P_prev * V_prev * T(camCur - camPrev) * inv(P * V) * clip
                clipToPrevClip = new Matrix4f(prevViewProj).translate((float) d.x, (float) d.y, (float) d.z).mul(invViewProj);
            } else {
                clipToPrevClip = new Matrix4f();
            }
            // DLSS-FG reads clip space like its inputs: y = +1 at the image's first row and depth as stored (0..1,
            // near = 1 here: Minecraft keeps (1 - z) / 2 of the OpenGL-style z). Iris's matrices are OpenGL-style
            // (y up, z -1..1) and our images are stored bottom-up, so: y' = -y, z' = (w - z) / 2. With the OpenGL
            // ones the camera motion was right only while it was zero: DLSS-FG learned to distrust the matrices while
            // moving, trusted them again while the camera stood still, and the terrain jumped on moving off.
            Matrix4f toDlssClip = new Matrix4f().m11(-1f).m22(-0.5f).m32(0.5f);
            Matrix4f fromDlssClip = new Matrix4f(toDlssClip).invert();
            clipToPrevClip = new Matrix4f(toDlssClip).mul(clipToPrevClip).mul(fromDlssClip);
            Matrix4f prevClipToClip = new Matrix4f(clipToPrevClip).invert();
            Matrix4f invView = new Matrix4f(view).invert();
            Matrix4f viewToDlssClip = new Matrix4f(toDlssClip).mul(proj);
            Matrix4f dlssClipToView = new Matrix4f(viewToDlssClip).invert();

            float[] f = new float[84];
            // JOML stores column-major; that equals NGX's row-major post-multiplication layout.
            // (FSR reads none of the matrices; near / far / FOV below come from the OpenGL-style projection.)
            viewToDlssClip.get(f, 0);
            dlssClipToView.get(f, 16);
            clipToPrevClip.get(f, 32);
            prevClipToClip.get(f, 48);
            f[64] = (float) camPos.x; f[65] = (float) camPos.y; f[66] = (float) camPos.z;
            f[67] = invView.m10(); f[68] = invView.m11(); f[69] = invView.m12();      // up (column 1)
            f[70] = invView.m00(); f[71] = invView.m01(); f[72] = invView.m02();      // right (column 0)
            f[73] = -invView.m20(); f[74] = -invView.m21(); f[75] = -invView.m22();   // forward (-column 2)
            float m22 = proj.m22(), m32 = proj.m32();
            float near = m32 / (m22 - 1f), far = m32 / (m22 + 1f);
            if (!(near > 0f && far > near && Float.isFinite(far))) { near = 0.05f; far = 1024f; }
            f[76] = near;
            f[77] = far;
            f[78] = (float) (2.0 * Math.atan(1.0 / proj.m11()));
            f[79] = proj.m11() / proj.m00();
            f[80] = jitterX; f[81] = jitterY;
            f[82] = mvScaleX; f[83] = mvScaleY;

            long cmd = commandBuffer();
            long[] h = {cmd, st.vkImage(), sv.vkImageView(), mvImage, mvView, outImage, outView};
            int[] in = {VulkanConst.toVk(st.getFormat()), st.getWidth(0), st.getHeight(0), mvFormat, mvW, mvH,
                    renderW, renderH, baseX, baseY, needReset ? 1 : 0, depthInverted ? 1 : 0,
                    0, hadHudless ? 1 : 0, wide ? 1 : 0};
            boolean fsr = useFsr();
            if (fsr != lastBackendFsr || !loggedBackend) {
                if (loggedBackend) in[10] = 1; // switching between DLSS and FSR: no shared history
                lastBackendFsr = fsr;
                loggedBackend = true;
                RTBridge.LOGGER.info("[RTBridge] Frame Generation using {}", fsr ? "AMD FSR 3.1" : "NVIDIA DLSS");
            }
            int r = fsr ? bridge.fsrFgFrame(h, in, f) : bridge.fgFrame(h, in, f);
            if (r == 2) {
                RTBridge.LOGGER.info("[RTBridge] {} Frame Generation created: {}x{} (render {}x{}), backbuffer fmt {}, HUD-less {}",
                        fsr ? "FSR" : "DLSS", in[1], in[2], renderW, renderH, in[0], hadHudless ? "yes" : "no");
            } else if (r != NativeBridge.NGX_SUCCESS) {
                fail("evaluate failed: 0x" + Integer.toHexString(r) + " " + bridge.lastError());
                return false;
            }
            failures = 0;
            needReset = false;
            prevViewProj.set(viewProj);
            prevCameraPos.set(camPos);
            havePrev = true;
            if (!loggedFirst) {
                loggedFirst = true;
                RTBridge.LOGGER.info("[RTBridge] First generated frame");
            }
            logTiming();
            return true;
        } catch (Throwable t) {
            fail(t.toString());
            return false;
        }
    }

    private void logTiming() {
        if (!config.logTiming) return;
        long now = System.currentTimeMillis();
        if (now - lastTimingLog < 15000) return;
        lastTimingLog = now;
        float us = bridge.readFgGpuTimeUs();
        if (us >= 0) RTBridge.LOGGER.info("[RTBridge] Frame Generation GPU time: {} ms per frame (average over the last 15 s)",
                String.format("%.3f", us / 1000f));
    }

    private void fail(String what) {
        failures++;
        needReset = true;
        RTBridge.LOGGER.error("[RTBridge] Frame Generation: {} ({} of {} before it pauses; edit config.properties to retry)",
                what, failures, MAX_CONSECUTIVE_FAILURES);
    }

    void onConfigReloaded() {
        failures = 0;
    }
}
