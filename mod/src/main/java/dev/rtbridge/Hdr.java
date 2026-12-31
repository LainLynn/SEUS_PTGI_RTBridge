package dev.rtbridge;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.rtbridge.mixin.VulkanCommandEncoderAccessor;
import net.irisshaders.iris.targets.RenderTarget;
import net.irisshaders.iris.targets.RenderTargets;
import net.minecraft.client.Minecraft;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import static org.lwjgl.vulkan.KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR;
import static org.lwjgl.vulkan.KHRPushDescriptor.vkCmdPushDescriptorSetKHR;
import static org.lwjgl.vulkan.VK10.*;

/**
 * HDR output (config hdr=true, needs a restart): the swapchain is created as HDR10 (10 bit, PQ, Rec. 2020).
 *
 * In HDR mode the patched pack (RTBRIDGE_HDR) keeps highlights above SDR white: composite14 writes the picture
 * gamma-encoded in units of paper white (values above 1 = brighter than SDR white) into a 16 bit colortex0, composite15
 * anti-aliases it, and the final pass writes an SDR version of it into Minecraft's (8 bit) main image as usual, so the
 * HUD, screenshots and everything else keep working on SDR. Here, at the swapchain blit:
 *  - a copy of the main image from straight after the final pass (no HUD yet) and the main image as it is now (with
 *    the HUD) tell which pixels the HUD / GUI drew on (they differ);
 *  - those pixels are shown as SDR at paper white, all the others from the pack's HDR picture (colortex0, as written
 *    by composite15, with the final pass's sharpening);
 *  - the result is PQ encoded (Rec. 2020) into a 16 bit image that goes to the swapchain blit (or to Frame Generation,
 *    together with the same without the HUD as its HUD-less image).
 * Without a shader pack picture this frame (menus, shaders off, RT debug views) the whole main image is shown as SDR.
 */
public final class Hdr {
    /** VK_COLOR_SPACE_HDR10_ST2084_EXT */
    static final int COLOR_SPACE_HDR10 = 1000104008;
    static final String COLORSPACE_EXT = "VK_EXT_swapchain_colorspace", METADATA_EXT = "VK_EXT_hdr_metadata";

    /** hdr=true in the config when the game started (the swapchain format is picked once, at window creation). */
    private static final boolean REQUESTED = DlssConfig.instance().hdr;
    static boolean colorspaceExtension, metadataExtension;
    private static boolean swapchainHdr;
    private static boolean failed;

    private static final int PUSH_SIZE = 32;
    private static final String SHADER = """
            #version 460
            layout(local_size_x = 8, local_size_y = 8) in;
            layout(set = 0, binding = 0, rgba8) uniform readonly image2D finalImage;   // main image with the HUD
            layout(set = 0, binding = 1, rgba8) uniform readonly image2D hudlessImage; // main image before the HUD
            layout(set = 0, binding = 2) uniform sampler2D sceneTex;                   // the pack's HDR picture
            layout(set = 0, binding = 3, rgba16f) uniform writeonly image2D outImage;
            layout(set = 0, binding = 4, rgba16f) uniform writeonly image2D outHudless;
            layout(set = 0, binding = 5, rgba16f) uniform writeonly image2D outCropped; // outImage before the HUD (shown < 1)
            layout(push_constant) uniform Push {
                float paperWhite;  // nits
                float peak;        // nits
                float sharpening;  // the pack's POST_SHARPENING x gain
                float uiBrightness; // HUD / GUI brightness factor (on paper white)
                ivec2 size;
                int flags;         // 1: the pack's HDR picture is valid this frame
                float shown;       // Frame Warp's hidden margin: the part of the HDR picture that is shown (per axis);
            } pc;                  // the main images are cropped to it already, outHudless keeps all of it

            // Rec. 709 -> Rec. 2020 primaries (linear)
            const mat3 TO_2020 = mat3(0.6274040, 0.0690970, 0.0163916,
                                      0.3292820, 0.9195400, 0.0880132,
                                      0.0433136, 0.0113612, 0.8955950);

            vec3 pq(vec3 nits) {
                vec3 y = clamp(nits / 10000.0, 0.0, 1.0);
                vec3 p = pow(y, vec3(0.1593017578125));
                return pow((0.8359375 + 18.8515625 * p) / (1.0 + 18.6875 * p), vec3(78.84375));
            }

            vec3 encode(vec3 linear) { // linear in paper white units, Rec. 709
                vec3 nits = max(TO_2020 * linear, vec3(0.0)) * pc.paperWhite;
                return pq(min(nits, vec3(pc.peak)));
            }

            float luminance(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }

            """ + Overscan.SHARP + """
            // The pack's picture at uv (v: its value there) with the pack's final pass: sharpening from the four diagonal
            // half-texel neighbours (bilinear)
            vec3 picture(vec2 uv, vec3 v) {
                vec2 texel = 1.0 / vec2(pc.size);
                vec3 cs = textureLod(sceneTex, uv + 0.5 * texel * vec2(1.0, 1.0), 0.0).rgb
                        + textureLod(sceneTex, uv + 0.5 * texel * vec2(1.0, -1.0), 0.0).rgb
                        + textureLod(sceneTex, uv + 0.5 * texel * vec2(-1.0, 1.0), 0.0).rgb
                        + textureLod(sceneTex, uv + 0.5 * texel * vec2(-1.0, -1.0), 0.0).rgb;
                cs = (cs - v) / 3.0;
                v += clamp(dot(v - cs, vec3(0.333333)), -0.1, 0.1) * pc.sharpening * sqrt(max(luminance(v), 0.0))
                        * normalize(v + 1e-8);
                return pow(max(v, vec3(0.0)), vec3(2.2));
            }

            void main() {
                ivec2 p = ivec2(gl_GlobalInvocationID.xy);
                if (p.x >= pc.size.x || p.y >= pc.size.y) return;
                vec3 c = imageLoad(finalImage, p).rgb;
                vec3 ui = pow(c, vec3(2.2)) * pc.uiBrightness;
                vec3 withHud = ui, noHud = ui;
                if ((pc.flags & 1) != 0) {
                    vec3 s = imageLoad(hudlessImage, p).rgb;
                    bool hud = any(greaterThan(abs(c - s), vec3(0.5 / 255.0)));
                    vec2 uv = (vec2(p) + 0.5) / vec2(pc.size);
                    noHud = picture(uv, texelFetch(sceneTex, p, 0).rgb);
                    vec3 shown = noHud;
                    if (pc.shown < 1.0) {
                        vec2 at = (uv - 0.5) * pc.shown + 0.5;
                        shown = picture(at, sharp(sceneTex, at));
                        imageStore(outCropped, p, vec4(encode(shown), 1.0));
                    }
                    withHud = hud ? ui : shown;
                }
                imageStore(outImage, p, vec4(encode(withHud), 1.0));
                imageStore(outHudless, p, vec4(encode(noHud), 1.0));
            }
            """;

    private static VulkanDevice vulkanDevice;
    private static long vk;              // VkDevice handle the pipeline belongs to
    private static VkDevice device;
    private static long shaderModule, setLayout, pipelineLayout, pipeline, linearSampler;

    private static GpuTexture finalCopy, hudlessCopy, out, outHudless, outCropped;
    private static GpuTextureView outView;
    private static int texW, texH;

    private static VulkanGpuTextureView sceneView; // colortex0 as composite15 wrote it, this frame
    private static boolean hudlessCaptured;
    private static boolean loggedFirst;
    private static boolean sceneShown;   // the last compose had the pack's HDR picture

    private Hdr() {}

    /** hdr=true in the config at startup. */
    public static boolean requested() {
        return REQUESTED;
    }

    /** The swapchain is HDR10: every frame goes through {@link #compose}. */
    public static boolean active() {
        return swapchainHdr && !failed;
    }

    /** The pack should render for HDR (RTBRIDGE_HDR). */
    public static boolean packHdr() {
        return active();
    }

    /** Highlight headroom for the pack: peak / paper white. */
    public static float ratio() {
        DlssConfig c = DlssConfig.instance();
        return Math.max(1f, c.hdrPeak / (float) c.hdrPaperWhite);
    }

    /** Device creation: remember the device and whether the HDR extensions are on. */
    static void onDeviceCreated(VulkanDevice d) {
        vulkanDevice = d;
        colorspaceExtension = d.instance().getEnabledExtensions().contains(COLORSPACE_EXT);
        if (REQUESTED) RTBridge.LOGGER.info("[RTBridge] HDR requested: {} {}, {} {}", COLORSPACE_EXT,
                colorspaceExtension ? "enabled" : "NOT enabled", METADATA_EXT, metadataExtension ? "enabled" : "not enabled");
    }

    // ---- swapchain -----------------------------------------------------------------------------------------------

    /** pickSwapchainSurfaceFormat: an HDR10 format if asked for and offered, else null (Minecraft's own pick). */
    public static VkSurfaceFormatKHR pickHdrFormat(VkSurfaceFormatKHR.Buffer formats) {
        if (!REQUESTED) return null;
        if (!colorspaceExtension) {
            RTBridge.LOGGER.warn("[RTBridge] HDR: {} is not enabled on the Vulkan instance; staying SDR", COLORSPACE_EXT);
            return null;
        }
        for (int want : new int[]{VK_FORMAT_A2B10G10R10_UNORM_PACK32, VK_FORMAT_A2R10G10B10_UNORM_PACK32}) {
            for (VkSurfaceFormatKHR f : formats) {
                if (f.format() == want && f.colorSpace() == COLOR_SPACE_HDR10) {
                    swapchainHdr = true;
                    RTBridge.LOGGER.info("[RTBridge] HDR: swapchain format {} with the HDR10 (PQ) colour space (paper white {} nits, peak {} nits)",
                            want, DlssConfig.instance().hdrPaperWhite, DlssConfig.instance().hdrPeak);
                    return f;
                }
            }
        }
        RTBridge.LOGGER.warn("[RTBridge] HDR: the window surface offers no HDR10 format (is HDR enabled for this display in the system settings?); staying SDR");
        return null;
    }

    /** The colour space for vkCreateSwapchainKHR (Minecraft passes sRGB). */
    public static void adjustSwapchain(VkSwapchainCreateInfoKHR info) {
        if (swapchainHdr) info.imageColorSpace(COLOR_SPACE_HDR10);
    }

    /** After vkCreateSwapchainKHR: tell the display about the content's brightness. */
    public static void afterSwapchainCreated(VkDevice dev, long swapchain) {
        if (!swapchainHdr || !metadataExtension || swapchain == 0) return;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            DlssConfig c = DlssConfig.instance();
            VkHdrMetadataEXT.Buffer md = VkHdrMetadataEXT.calloc(1, stack);
            md.get(0).sType$Default()
                    .displayPrimaryRed(xy -> xy.set(0.708f, 0.292f)).displayPrimaryGreen(xy -> xy.set(0.170f, 0.797f))
                    .displayPrimaryBlue(xy -> xy.set(0.131f, 0.046f)).whitePoint(xy -> xy.set(0.3127f, 0.3290f))
                    .maxLuminance(c.hdrPeak).minLuminance(0.0001f)
                    .maxContentLightLevel(c.hdrPeak).maxFrameAverageLightLevel(c.hdrPaperWhite);
            EXTHdrMetadata.vkSetHdrMetadataEXT(dev, stack.longs(swapchain), md);
        } catch (Throwable t) {
            RTBridge.LOGGER.warn("[RTBridge] HDR: could not set the HDR metadata: {}", t.toString());
        }
    }

    // ---- per frame -----------------------------------------------------------------------------------------------

    /**
     * After each composite pass: the tone mapping has just written the HDR picture into colortex0 (composite15, or
     * composite16 with DLSS, where composite15 computes the bloom; without DLSS composite16 is FXAA, also colortex0).
     */
    static void afterCompositePass(RenderTargets targets, List<GpuTextureView> outputs, String programName) {
        if (!active() || outputs.isEmpty() || !("composite15".equals(programName) || "composite16".equals(programName))) return;
        if (DlssFrame.colortexIndexOf(targets, outputs.get(0)) != 0) return;
        if (outputs.get(0) instanceof VulkanGpuTextureView v) sceneView = v;
    }

    /** After Iris's final pass, before the HUD: keep a copy of the main image to find the HUD's pixels later. */
    static void afterFinalPass() {
        hudlessCaptured = false;
        if (!active() || sceneView == null) return;
        try {
            GpuTexture main = Minecraft.getInstance().gameRenderer.mainRenderTarget().getColorTexture();
            if (!(main instanceof VulkanGpuTexture mt)) return;
            VkCommandBuffer cb = commandBuffer();
            ensureTextures(mt.getWidth(0), mt.getHeight(0));
            fullBarrier(cb);
            copy(cb, mt, (VulkanGpuTexture) hudlessCopy);
            fullBarrier(cb);
            hudlessCaptured = true;
        } catch (Throwable t) {
            fail("HUD-less copy failed", t);
        }
    }

    /**
     * Instead of blitting {@code source} (Minecraft's main image) to the HDR10 swapchain: the PQ encoded picture to
     * blit. Returns {@code source} if something went wrong (SDR output, wrong colours, but a working game).
     */
    static GpuTextureView compose(CommandEncoder encoder, GpuTextureView source) {
        boolean haveScene = hudlessCaptured && sceneView != null && DlssConfig.instance().rayTracing < 2;
        VulkanGpuTextureView scene = sceneView;
        sceneView = null;
        hudlessCaptured = false;
        if (!active()) return source;
        try {
            if (!(source instanceof VulkanGpuTextureView sv) || !(sv.texture() instanceof VulkanGpuTexture st)) return source;
            int w = st.getWidth(0), h = st.getHeight(0);
            if (scene != null && (scene.texture().getWidth(0) != w || scene.texture().getHeight(0) != h)) haveScene = false;
            VkCommandBuffer cb = commandBuffer();
            ensurePipeline(cb.getDevice());
            ensureTextures(w, h);
            fullBarrier(cb);
            copy(cb, st, (VulkanGpuTexture) finalCopy);
            fullBarrier(cb);

            DlssConfig c = DlssConfig.instance();
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(6, stack);
                storage(writes.get(0), 0, view(finalCopy), stack);
                storage(writes.get(1), 1, view(hudlessCopy), stack);
                writes.get(2).sType$Default().dstBinding(2).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                        .pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(linearSampler)
                                .imageView(haveScene ? scene.vkImageView() : view(finalCopy)).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
                storage(writes.get(3), 3, view(out), stack);
                storage(writes.get(4), 4, view(outHudless), stack);
                storage(writes.get(5), 5, view(outCropped), stack);
                vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
                vkCmdPushDescriptorSetKHR(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0, writes);
                ByteBuffer pc = stack.malloc(PUSH_SIZE);
                pc.putFloat(0, c.hdrPaperWhite).putFloat(4, c.hdrPeak).putFloat(8, 0.5f * c.hdrSharpening)
                        .putFloat(12, c.hdrUiBrightness).putInt(16, w).putInt(20, h).putInt(24, haveScene ? 1 : 0).putFloat(28, FrameWarp.shown());
                vkCmdPushConstants(cb, pipelineLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
                vkCmdDispatch(cb, (w + 7) / 8, (h + 7) / 8, 1);
            }
            fullBarrier(cb);
            sceneShown = haveScene;
            if (!loggedFirst) {
                loggedFirst = true;
                RTBridge.LOGGER.info("[RTBridge] HDR: first frame composed ({}x{}, shader pack HDR picture: {})", w, h, haveScene ? "yes" : "no");
            }
            return outView;
        } catch (Throwable t) {
            fail("composing the HDR frame failed", t);
            return source;
        }
    }

    /** The PQ encoded frame without the HUD (Frame Generation's HUD-less image), valid after {@link #compose}. */
    static VulkanGpuTexture hudlessOutput() {
        return (VulkanGpuTexture) outHudless;
    }

    /** The same, cropped to what is shown (only written while Frame Warp's margin is on). */
    static VulkanGpuTexture croppedOutput() {
        return (VulkanGpuTexture) outCropped;
    }

    static boolean sceneShown() {
        return sceneShown;
    }

    // ---- helpers -------------------------------------------------------------------------------------------------

    static VkCommandBuffer commandBuffer() {
        return ((VulkanCommandEncoderAccessor) vulkanDevice.createCommandEncoder()).rtBridge$commandBuffer();
    }

    static void storage(VkWriteDescriptorSet w, int binding, long view, MemoryStack stack) {
        w.sType$Default().dstBinding(binding).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                .pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(view).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
    }

    private static long view(GpuTexture t) {
        return ((VulkanGpuTextureView) viewOf(t)).vkImageView();
    }

    private static final Map<GpuTexture, GpuTextureView> VIEWS = new IdentityHashMap<>();

    private static GpuTextureView viewOf(GpuTexture t) {
        return VIEWS.computeIfAbsent(t, k -> RenderSystem.getDevice().createTextureView(k));
    }

    private static void ensureTextures(int w, int h) {
        if (out != null && w == texW && h == texH) return;
        for (GpuTexture t : new GpuTexture[]{finalCopy, hudlessCopy, out, outHudless, outCropped}) {
            if (t == null) continue;
            GpuTextureView v = VIEWS.remove(t);
            if (v != null) v.close();
            t.close();
        }
        var gpu = RenderSystem.getDevice();
        int copyUsage = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING | RenderTarget.USAGE_STORAGE;
        int outUsage = GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_TEXTURE_BINDING | RenderTarget.USAGE_STORAGE;
        finalCopy = gpu.createTexture("RTBridge HDR final copy", copyUsage, GpuFormat.RGBA8_UNORM, w, h, 1, 1);
        hudlessCopy = gpu.createTexture("RTBridge HDR HUD-less copy", copyUsage, GpuFormat.RGBA8_UNORM, w, h, 1, 1);
        out = gpu.createTexture("RTBridge HDR output", outUsage, GpuFormat.RGBA16_FLOAT, w, h, 1, 1);
        outHudless = gpu.createTexture("RTBridge HDR HUD-less output", outUsage, GpuFormat.RGBA16_FLOAT, w, h, 1, 1);
        outCropped = gpu.createTexture("RTBridge HDR cropped output", outUsage, GpuFormat.RGBA16_FLOAT, w, h, 1, 1);
        outView = viewOf(out);
        texW = w;
        texH = h;
    }

    static void copy(VkCommandBuffer cb, VulkanGpuTexture src, VulkanGpuTexture dst) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageCopy.Buffer region = VkImageCopy.calloc(1, stack);
            region.get(0).srcSubresource(s -> s.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1))
                    .dstSubresource(s -> s.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1))
                    .extent(e -> e.set(Math.min(src.getWidth(0), dst.getWidth(0)), Math.min(src.getHeight(0), dst.getHeight(0)), 1));
            vkCmdCopyImage(cb, src.vkImage(), VK_IMAGE_LAYOUT_GENERAL, dst.vkImage(), VK_IMAGE_LAYOUT_GENERAL, region);
        }
    }

    /** Everything before -> everything after (a handful per frame; keeps the ordering with Minecraft's own work simple). */
    static void fullBarrier(VkCommandBuffer cb) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkMemoryBarrier.Buffer mb = VkMemoryBarrier.calloc(1, stack).sType$Default()
                    .srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT).dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, mb, null, null);
        }
    }

    private static void ensurePipeline(VkDevice dev) {
        if (pipeline != 0) return;
        device = dev;
        vk = dev.address();
        ByteBuffer spirv = GlslCompiler.compute(SHADER, "rtbridge_hdr.comp", "HDR shader");
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer o = stack.mallocLong(1);
            check(vkCreateShaderModule(dev, VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spirv), null, o), "vkCreateShaderModule");
            shaderModule = o.get(0);
            VkDescriptorSetLayoutBinding.Buffer b = VkDescriptorSetLayoutBinding.calloc(6, stack);
            for (int i = 0; i < 6; i++) {
                b.get(i).binding(i).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT)
                        .descriptorType(i == 2 ? VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER : VK_DESCRIPTOR_TYPE_STORAGE_IMAGE);
            }
            check(vkCreateDescriptorSetLayout(dev, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                    .flags(VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR).pBindings(b), null, o), "vkCreateDescriptorSetLayout");
            setLayout = o.get(0);
            VkPushConstantRange.Buffer push = VkPushConstantRange.calloc(1, stack).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).size(PUSH_SIZE);
            check(vkCreatePipelineLayout(dev, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                    .pSetLayouts(stack.longs(setLayout)).pPushConstantRanges(push), null, o), "vkCreatePipelineLayout");
            pipelineLayout = o.get(0);
            VkComputePipelineCreateInfo.Buffer pci = VkComputePipelineCreateInfo.calloc(1, stack);
            pci.get(0).sType$Default().layout(pipelineLayout).stage(s -> s.sType$Default()
                    .stage(VK_SHADER_STAGE_COMPUTE_BIT).module(shaderModule).pName(stack.UTF8("main")));
            check(vkCreateComputePipelines(dev, VK_NULL_HANDLE, pci, null, o), "vkCreateComputePipelines");
            pipeline = o.get(0);
            VkSamplerCreateInfo si = VkSamplerCreateInfo.calloc(stack).sType$Default()
                    .magFilter(VK_FILTER_LINEAR).minFilter(VK_FILTER_LINEAR).mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).maxLod(0f);
            check(vkCreateSampler(dev, si, null, o), "vkCreateSampler");
            linearSampler = o.get(0);
        } finally {
            MemoryUtil.memFree(spirv);
        }
    }

    static void check(int r, String what) {
        if (r != VK_SUCCESS) throw new IllegalStateException(what + " failed: " + r);
    }

    private static void fail(String what, Throwable t) {
        failed = true;
        RTBridge.LOGGER.error("[RTBridge] HDR: " + what + "; the picture stays SDR (colours will look off on the HDR swapchain until a restart with hdr=false)", t);
    }

    static void destroy() {
        if (device == null) return;
        vkDestroyPipeline(device, pipeline, null);
        vkDestroyPipelineLayout(device, pipelineLayout, null);
        vkDestroyDescriptorSetLayout(device, setLayout, null);
        vkDestroyShaderModule(device, shaderModule, null);
        vkDestroySampler(device, linearSampler, null);
        pipeline = 0;
        device = null;
    }
}
