package dev.rtbridge;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import net.irisshaders.iris.targets.RenderTarget;
import net.minecraft.client.Minecraft;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;

import static org.lwjgl.vulkan.KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR;
import static org.lwjgl.vulkan.KHRPushDescriptor.vkCmdPushDescriptorSetKHR;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Frame Warp's hidden margin: the world is rendered with a wider view than is shown ({@link FrameWarp#widen}), and right
 * after the shader pack's final pass, before the HUD is drawn, Minecraft's main image is cropped to what is shown. The
 * warp (and Frame Generation) keep the wide picture, so a turn brings in rendered content instead of an empty edge.
 */
final class Overscan {
    /** Catmull-Rom (nine bilinear taps); needs pc.size. A plain bilinear sample would soften the picture. */
    static final String SHARP = """
            vec3 sharp(sampler2D tex, vec2 uv) {
                vec2 size = vec2(pc.size), pos = uv * size, c = floor(pos - 0.5) + 0.5, f = pos - c;
                vec2 w0 = f * (-0.5 + f * (1.0 - 0.5 * f)), w1 = 1.0 + f * f * (-2.5 + 1.5 * f);
                vec2 w2 = f * (0.5 + f * (2.0 - 1.5 * f)), w3 = f * f * (-0.5 + 0.5 * f);
                vec2 w12 = w1 + w2;
                vec2 p0 = (c - 1.0) / size, p3 = (c + 2.0) / size, p12 = (c + w2 / w12) / size;
                vec3 r = textureLod(tex, vec2(p0.x, p0.y), 0.0).rgb * w0.x * w0.y
                       + textureLod(tex, vec2(p12.x, p0.y), 0.0).rgb * w12.x * w0.y
                       + textureLod(tex, vec2(p3.x, p0.y), 0.0).rgb * w3.x * w0.y
                       + textureLod(tex, vec2(p0.x, p12.y), 0.0).rgb * w0.x * w12.y
                       + textureLod(tex, vec2(p12.x, p12.y), 0.0).rgb * w12.x * w12.y
                       + textureLod(tex, vec2(p3.x, p12.y), 0.0).rgb * w3.x * w12.y
                       + textureLod(tex, vec2(p0.x, p3.y), 0.0).rgb * w0.x * w3.y
                       + textureLod(tex, vec2(p12.x, p3.y), 0.0).rgb * w12.x * w3.y
                       + textureLod(tex, vec2(p3.x, p3.y), 0.0).rgb * w3.x * w3.y;
                return max(r, vec3(0.0));
            }
            """;

    static final String SHADER = """
            #version 460
            layout(local_size_x = 8, local_size_y = 8) in;
            layout(set = 0, binding = 0) uniform sampler2D wideTex;
            layout(set = 0, binding = 1, rgba8) uniform writeonly image2D outImage;
            layout(push_constant) uniform Push {
                ivec2 size;
                float shown; // part of the picture that is shown (per axis)
                float pad;
            } pc;
            """ + SHARP + """
            void main() {
                ivec2 p = ivec2(gl_GlobalInvocationID.xy);
                if (any(greaterThanEqual(p, pc.size))) return;
                vec2 uv = ((vec2(p) + 0.5) / vec2(pc.size) - 0.5) * pc.shown + 0.5;
                imageStore(outImage, p, vec4(sharp(wideTex, uv), 1.0));
            }
            """;

    private static VkDevice device;
    private static long shaderModule, setLayout, pipelineLayout, pipeline, sampler;
    private static GpuTexture cropped;
    private static GpuTextureView croppedView;

    private Overscan() {}

    /** The main image as it was cropped this frame, without the HUD. */
    static VulkanGpuTexture cropped() {
        return (VulkanGpuTexture) cropped;
    }

    /** Crops Minecraft's main image to its middle `shown` (per axis), in place. */
    static void crop(VkCommandBuffer cb, float shown) {
        var target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        if (!(target.getColorTexture() instanceof VulkanGpuTexture main) || !(target.getColorTextureView() instanceof VulkanGpuTextureView mainView)
                || main.getFormat() != GpuFormat.RGBA8_UNORM) throw new IllegalStateException("unexpected main image");
        int w = main.getWidth(0), h = main.getHeight(0);
        ensurePipeline(cb.getDevice());
        if (cropped == null || cropped.getWidth(0) != w || cropped.getHeight(0) != h) {
            if (cropped != null) {
                croppedView.close();
                cropped.close();
            }
            var gpu = RenderSystem.getDevice();
            cropped = gpu.createTexture("RTBridge cropped picture",
                    GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_TEXTURE_BINDING | RenderTarget.USAGE_STORAGE, GpuFormat.RGBA8_UNORM, w, h, 1, 1);
            croppedView = gpu.createTextureView(cropped);
        }
        Hdr.fullBarrier(cb);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(2, stack);
            writes.get(0).sType$Default().dstBinding(0).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(sampler).imageView(mainView.vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
            Hdr.storage(writes.get(1), 1, ((VulkanGpuTextureView) croppedView).vkImageView(), stack);
            vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
            vkCmdPushDescriptorSetKHR(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0, writes);
            vkCmdPushConstants(cb, pipelineLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0,
                    stack.calloc(16).putInt(0, w).putInt(4, h).putFloat(8, shown));
            vkCmdDispatch(cb, (w + 7) / 8, (h + 7) / 8, 1);
        }
        Hdr.fullBarrier(cb);
        Hdr.copy(cb, cropped(), main);
        Hdr.fullBarrier(cb);
    }

    private static void ensurePipeline(VkDevice dev) {
        if (pipeline != 0) return;
        device = dev;
        ByteBuffer spirv = GlslCompiler.compute(SHADER, "rtbridge_crop.comp", "crop shader");
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer o = stack.mallocLong(1);
            Hdr.check(vkCreateShaderModule(dev, VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spirv), null, o), "vkCreateShaderModule");
            shaderModule = o.get(0);
            VkDescriptorSetLayoutBinding.Buffer b = VkDescriptorSetLayoutBinding.calloc(2, stack);
            for (int i = 0; i < 2; i++) {
                b.get(i).binding(i).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT)
                        .descriptorType(i == 0 ? VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER : VK_DESCRIPTOR_TYPE_STORAGE_IMAGE);
            }
            Hdr.check(vkCreateDescriptorSetLayout(dev, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                    .flags(VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR).pBindings(b), null, o), "vkCreateDescriptorSetLayout");
            setLayout = o.get(0);
            Hdr.check(vkCreatePipelineLayout(dev, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default().pSetLayouts(stack.longs(setLayout))
                    .pPushConstantRanges(VkPushConstantRange.calloc(1, stack).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).size(16)), null, o), "vkCreatePipelineLayout");
            pipelineLayout = o.get(0);
            VkSamplerCreateInfo si = VkSamplerCreateInfo.calloc(stack).sType$Default().magFilter(VK_FILTER_LINEAR).minFilter(VK_FILTER_LINEAR)
                    .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE);
            Hdr.check(vkCreateSampler(dev, si, null, o), "vkCreateSampler");
            sampler = o.get(0);
            VkComputePipelineCreateInfo.Buffer pci = VkComputePipelineCreateInfo.calloc(1, stack);
            pci.get(0).sType$Default().layout(pipelineLayout).stage(s -> s.sType$Default()
                    .stage(VK_SHADER_STAGE_COMPUTE_BIT).module(shaderModule).pName(stack.UTF8("main")));
            Hdr.check(vkCreateComputePipelines(dev, VK_NULL_HANDLE, pci, null, o), "vkCreateComputePipelines");
            pipeline = o.get(0);
        } finally {
            MemoryUtil.memFree(spirv);
        }
    }

    static void destroy() {
        if (device == null) return;
        vkDestroyPipeline(device, pipeline, null);
        vkDestroyPipelineLayout(device, pipelineLayout, null);
        vkDestroyDescriptorSetLayout(device, setLayout, null);
        vkDestroyShaderModule(device, shaderModule, null);
        vkDestroySampler(device, sampler, null);
        pipeline = 0;
        device = null;
    }
}
