package dev.rtbridge;

import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import net.irisshaders.iris.uniforms.CapturedRenderingState;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;

import static org.lwjgl.util.shaderc.Shaderc.*;
import static org.lwjgl.util.vma.Vma.*;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Debug view: one ray per pixel from the camera, traced on the RT cores against the terrain TLAS, shaded by surface
 * direction and faded with distance; the result replaces the picture (before the HUD is drawn).
 */
final class RtDebugView {
    private static final String SHADER = """
            #version 460
            #extension GL_EXT_ray_query : require
            #ifdef POSITION_FETCH
            #extension GL_EXT_ray_tracing_position_fetch : require
            #endif
            layout(local_size_x = 8, local_size_y = 8) in;
            layout(set = 0, binding = 0) uniform accelerationStructureEXT tlas;
            layout(set = 0, binding = 1, rgba8) uniform writeonly image2D outImage;
            layout(push_constant) uniform Params {
                mat4 viewToWorld;   // camera rotation only
                vec4 projection;    // 1/P00, 1/P11, mirrored (0 / 1), max distance
                vec4 origin;        // camera position relative to the TLAS origin block, w: mirror height (same frame)
                ivec4 size;         // width, height, has scene, first Distant Horizons instance
            } pc;

            void main() {
                ivec2 pixel = ivec2(gl_GlobalInvocationID.xy);
                if (pixel.x >= pc.size.x || pixel.y >= pc.size.y) return;
                vec2 ndc = (vec2(pixel) + 0.5) / vec2(pc.size.xy) * 2.0 - 1.0;
                vec3 viewDir = normalize(vec3(ndc.x * pc.projection.x, ndc.y * pc.projection.y, -1.0));
                vec3 dir = normalize(mat3(pc.viewToWorld) * viewDir);
                vec3 rayOrigin = pc.origin.xyz;
                // rtDebugMirrorY: what a reflection off a flat surface at that height sees (the view mirrored about it)
                // (the rays start where they cross that height, as reflection rays start on the water; above the
                // horizon nothing reflects: black)
                float tStart = 0.02;
                bool mirrorSky = false;
                if (pc.projection.z != 0.0) {
                    if (dir.y >= -1e-4) mirrorSky = true;
                    else {
                        tStart = (pc.origin.w - rayOrigin.y) / dir.y;
                        dir.y = -dir.y;
                        rayOrigin.y = 2.0 * pc.origin.w - rayOrigin.y;
                        tStart = max(tStart, 0.02);
                    }
                }

                vec3 sky = mix(vec3(0.62, 0.72, 0.85), vec3(0.25, 0.45, 0.85), clamp(dir.y * 1.5, 0.0, 1.0));
                vec3 color = sky;
                if (mirrorSky) color = vec3(0.0);
                else if (pc.size.z != 0) {
                    rayQueryEXT rq;
                    rayQueryInitializeEXT(rq, tlas, gl_RayFlagsOpaqueEXT, 0xFF & ~0x04, rayOrigin, tStart, dir, pc.projection.w); // (not entities: the player's own model is around the camera)
                    while (rayQueryProceedEXT(rq)) {}
                    if (rayQueryGetIntersectionTypeEXT(rq, true) == gl_RayQueryCommittedIntersectionTriangleEXT) {
                        float t = rayQueryGetIntersectionTEXT(rq, true);
                        vec3 n;
            #ifdef POSITION_FETCH
                        vec3 v[3];
                        rayQueryGetIntersectionTriangleVertexPositionsEXT(rq, true, v);
                        n = normalize(cross(v[1] - v[0], v[2] - v[0])); // instances only translate
                        bool backFace = dot(n, dir) > 0.0; // (the ray met the face from behind: from inside the terrain)
                        if (backFace) n = -n;
                        vec3 base = abs(n.y) > 0.5 ? vec3(0.45, 0.75, 0.35) : (abs(n.x) > 0.5 ? vec3(0.80, 0.55, 0.35) : vec3(0.55, 0.60, 0.80));
                        float light = 0.45 + 0.55 * max(dot(n, normalize(vec3(0.35, 1.0, 0.2))), 0.0);
            #else
                        vec3 base = vec3(0.7);
                        float light = 1.0;
            #endif
                        // block grid lines make the geometry readable
                        vec3 hit = rayOrigin + dir * t;
                        vec3 f = abs(fract(hit + 0.5) - 0.5);
                        float edge = smoothstep(0.0, 0.03 + t * 0.0015, min(min(max(f.x, f.y), max(f.y, f.z)), max(f.x, f.z)));
                        color = base * light * mix(0.6, 1.0, edge);
                        // Distant Horizons' terrain: tinted red
                        if (rayQueryGetIntersectionInstanceIdEXT(rq, true) >= pc.size.w) color = mix(color, vec3(0.9, 0.15, 0.1), 0.6);
            #ifdef POSITION_FETCH
                        if (backFace) color = vec3(1.0, 0.0, 1.0); // back faces: magenta
            #endif
                        color = mix(color, sky, clamp(t / pc.projection.w, 0.0, 1.0) * 0.4);
                    }
                }
                imageStore(outImage, pixel, vec4(color, 1.0));
            }
            """;

    private final RayTracing rt;
    private long shaderModule, descriptorSetLayout, pipelineLayout, pipeline, descriptorPool;

    private long image, imageAllocation, imageView;
    private int imageW, imageH;
    private boolean imageNeedsLayout;
    private boolean warnedNoCopyDst;
    private boolean loggedFirst;

    RtDebugView(RayTracing rt) {
        this.rt = rt;
        ByteBuffer spirv = compile(RayTracing.positionFetch);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer out = stack.mallocLong(1);
            RayTracing.check(vkCreateShaderModule(rt.vk, VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spirv), null, out), "vkCreateShaderModule");
            shaderModule = out.get(0);
            MemoryUtil.memFree(spirv);

            VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(2, stack);
            bindings.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            bindings.get(1).binding(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            RayTracing.check(vkCreateDescriptorSetLayout(rt.vk, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(bindings), null, out), "vkCreateDescriptorSetLayout");
            descriptorSetLayout = out.get(0);

            VkPushConstantRange.Buffer push = VkPushConstantRange.calloc(1, stack).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(112);
            RayTracing.check(vkCreatePipelineLayout(rt.vk, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                    .pSetLayouts(stack.longs(descriptorSetLayout)).pPushConstantRanges(push), null, out), "vkCreatePipelineLayout");
            pipelineLayout = out.get(0);

            VkComputePipelineCreateInfo.Buffer pci = VkComputePipelineCreateInfo.calloc(1, stack);
            pci.get(0).sType$Default().layout(pipelineLayout).stage(s -> s.sType$Default()
                    .stage(VK_SHADER_STAGE_COMPUTE_BIT).module(shaderModule).pName(stack.UTF8("main")));
            RayTracing.check(vkCreateComputePipelines(rt.vk, VK_NULL_HANDLE, pci, null, out), "vkCreateComputePipelines");
            pipeline = out.get(0);

            VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(2, stack);
            sizes.get(0).type(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(64);
            sizes.get(1).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(64);
            RayTracing.check(vkCreateDescriptorPool(rt.vk, VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
                    .flags(VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT).maxSets(64).pPoolSizes(sizes), null, out), "vkCreateDescriptorPool");
            descriptorPool = out.get(0);
        }
        RTBridge.LOGGER.info("[RTBridge] Ray tracing debug view ready{}", RayTracing.positionFetch ? "" : " (no triangle positions: flat shading)");
    }

    private static ByteBuffer compile(boolean positionFetch) {
        long compiler = shaderc_compiler_initialize();
        long options = shaderc_compile_options_initialize();
        try {
            shaderc_compile_options_set_target_env(options, shaderc_target_env_vulkan, shaderc_env_version_vulkan_1_2);
            shaderc_compile_options_set_target_spirv(options, shaderc_spirv_version_1_5);
            shaderc_compile_options_set_optimization_level(options, shaderc_optimization_level_performance);
            if (positionFetch) shaderc_compile_options_add_macro_definition(options, "POSITION_FETCH", "1");
            long result = shaderc_compile_into_spv(compiler, SHADER, shaderc_compute_shader, "rtbridge_rt_debug.comp", "main", options);
            try {
                if (shaderc_result_get_compilation_status(result) != shaderc_compilation_status_success) {
                    String error = shaderc_result_get_error_message(result);
                    if (positionFetch) {
                        RTBridge.LOGGER.warn("[RTBridge] Ray tracing debug shader without triangle positions ({})", error);
                        RayTracing.positionFetch = false;
                        return compile(false);
                    }
                    throw new IllegalStateException("ray tracing debug shader: " + error);
                }
                ByteBuffer bytes = shaderc_result_get_bytes(result);
                ByteBuffer copy = MemoryUtil.memAlloc(bytes.remaining());
                copy.put(bytes).flip();
                return copy;
            } finally {
                shaderc_result_release(result);
            }
        } finally {
            shaderc_compile_options_release(options);
            shaderc_compiler_release(compiler);
        }
    }

    void draw(VkCommandBuffer cb, RtScene scene) {
        GpuTexture target = Minecraft.getInstance().gameRenderer.mainRenderTarget().getColorTexture();
        if (!(target instanceof VulkanGpuTexture vt)) return;
        if ((vt.usage() & GpuTexture.USAGE_COPY_DST) == 0) {
            if (!warnedNoCopyDst) {
                warnedNoCopyDst = true;
                RTBridge.LOGGER.warn("[RTBridge] Ray tracing debug view: the main image cannot be written to (usage {})", vt.usage());
            }
            return;
        }
        if (!scene.hasTlas()) return; // nothing loaded yet: leave the normal picture
        int w = vt.getWidth(0), h = vt.getHeight(0);
        ensureImage(w, h);

        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (imageNeedsLayout) {
                VkImageMemoryBarrier.Buffer ib = VkImageMemoryBarrier.calloc(1, stack).sType$Default()
                        .srcAccessMask(0).dstAccessMask(VK_ACCESS_SHADER_WRITE_BIT)
                        .oldLayout(VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK_IMAGE_LAYOUT_GENERAL)
                        .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                        .image(image).subresourceRange(r -> r.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1));
                vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, null, ib);
                imageNeedsLayout = false;
            } else {
                // last frame's copy out of the image is done before it is written again
                RtScene.memoryBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);
            }

            // A fresh descriptor set per frame (sets in flight are never updated), freed once the frame is done.
            LongBuffer setOut = stack.mallocLong(1);
            RayTracing.check(vkAllocateDescriptorSets(rt.vk, VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
                    .descriptorPool(descriptorPool).pSetLayouts(stack.longs(descriptorSetLayout)), setOut), "vkAllocateDescriptorSets");
            long set = setOut.get(0);
            rt.retire(() -> {
                try (MemoryStack s = MemoryStack.stackPush()) {
                    vkFreeDescriptorSets(rt.vk, descriptorPool, s.longs(set));
                }
            });

            boolean hasScene = true;
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(2, stack);
            VkDescriptorImageInfo.Buffer imageInfo = VkDescriptorImageInfo.calloc(1, stack).imageView(imageView).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
            writes.get(0).sType$Default().dstSet(set).dstBinding(1).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(imageInfo);
            {
                VkWriteDescriptorSetAccelerationStructureKHR asWrite = VkWriteDescriptorSetAccelerationStructureKHR.calloc(stack).sType$Default()
                        .pAccelerationStructures(stack.longs(scene.tlas()));
                writes.get(1).sType$Default().pNext(asWrite.address()).dstSet(set).dstBinding(0).descriptorCount(1)
                        .descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR);
            }
            vkUpdateDescriptorSets(rt.vk, writes, null);

            // Camera: Iris's captured view (rotation) and projection; position relative to the TLAS origin block.
            Matrix4f viewToWorld = new Matrix4f(CapturedRenderingState.INSTANCE.getGbufferModelView()).setTranslation(0, 0, 0).invert();
            Matrix4f projection = new Matrix4f(CapturedRenderingState.INSTANCE.getGbufferProjection());
            Vec3 cam = Minecraft.getInstance().gameRenderer.mainCamera().position();
            ByteBuffer pc = stack.malloc(112);
            viewToWorld.get(0, pc);
            pc.putFloat(64, 1f / projection.m00()).putFloat(68, 1f / projection.m11()).putFloat(72, Double.isNaN(DlssConfig.instance().rtDebugMirrorY) ? 0f : 1f)
                    .putFloat(76, DlssConfig.instance().rtDistantHorizons ? Math.max(512f, DlssConfig.instance().rtDhDistance + 256f) : 512f);
            pc.putFloat(80, (float) (cam.x - scene.originX())).putFloat(84, (float) (cam.y - scene.originY()))
                    .putFloat(88, (float) (cam.z - scene.originZ()))
                    .putFloat(92, Double.isNaN(DlssConfig.instance().rtDebugMirrorY) ? 0f : (float) (DlssConfig.instance().rtDebugMirrorY - scene.originY()));
            pc.putInt(96, w).putInt(100, h).putInt(104, hasScene ? 1 : 0).putInt(108, hasScene ? scene.dhFirstInstance() : Integer.MAX_VALUE);

            vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
            vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0, stack.longs(set), null);
            vkCmdPushConstants(cb, pipelineLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
            vkCmdDispatch(cb, (w + 7) / 8, (h + 7) / 8, 1);

            // compute write -> blit read; earlier rendering into the main image -> blit write
            VkMemoryBarrier.Buffer mb = VkMemoryBarrier.calloc(1, stack).sType$Default()
                    .srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
                    | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, mb, null, null);

            VkImageBlit.Buffer blit = VkImageBlit.calloc(1, stack);
            blit.get(0).srcSubresource(s -> s.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1))
                    .dstSubresource(s -> s.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1));
            blit.get(0).srcOffsets(1).set(w, h, 1);
            blit.get(0).dstOffsets(1).set(w, h, 1);
            vkCmdBlitImage(cb, image, VK_IMAGE_LAYOUT_GENERAL, vt.vkImage(), VK_IMAGE_LAYOUT_GENERAL, blit, VK_FILTER_NEAREST);

            // blit write -> whatever draws or reads the main image next (HUD, swapchain blit, frame generation)
            VkMemoryBarrier.Buffer after = VkMemoryBarrier.calloc(1, stack).sType$Default()
                    .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
                            | VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
                    | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT, 0, after, null, null);
        }
        if (!loggedFirst) {
            loggedFirst = true;
            RTBridge.LOGGER.info("[RTBridge] Ray tracing debug view drawn ({}x{})", w, h);
        }
    }

    private void ensureImage(int w, int h) {
        if (image != 0 && w == imageW && h == imageH) return;
        if (image != 0) {
            long oldImage = image, oldAllocation = imageAllocation, oldView = imageView;
            rt.retire(() -> {
                vkDestroyImageView(rt.vk, oldView, null);
                vmaDestroyImage(rt.vma, oldImage, oldAllocation);
            });
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageCreateInfo ci = VkImageCreateInfo.calloc(stack).sType$Default().imageType(VK_IMAGE_TYPE_2D)
                    .format(VK_FORMAT_R8G8B8A8_UNORM).extent(e -> e.set(w, h, 1)).mipLevels(1).arrayLayers(1)
                    .samples(VK_SAMPLE_COUNT_1_BIT).tiling(VK_IMAGE_TILING_OPTIMAL)
                    .usage(VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT)
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE).initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
            VmaAllocationCreateInfo ai = VmaAllocationCreateInfo.calloc(stack).usage(VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE);
            LongBuffer pImage = stack.mallocLong(1);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            RayTracing.check(vmaCreateImage(rt.vma, ci, ai, pImage, pAlloc, null), "vmaCreateImage");
            image = pImage.get(0);
            imageAllocation = pAlloc.get(0);
            VkImageViewCreateInfo vi = VkImageViewCreateInfo.calloc(stack).sType$Default().image(image)
                    .viewType(VK_IMAGE_VIEW_TYPE_2D).format(VK_FORMAT_R8G8B8A8_UNORM)
                    .subresourceRange(r -> r.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1));
            LongBuffer pView = stack.mallocLong(1);
            RayTracing.check(vkCreateImageView(rt.vk, vi, null, pView), "vkCreateImageView");
            imageView = pView.get(0);
        }
        imageW = w;
        imageH = h;
        imageNeedsLayout = true;
    }

    void destroy() {
        if (image != 0) {
            vkDestroyImageView(rt.vk, imageView, null);
            vmaDestroyImage(rt.vma, image, imageAllocation);
            image = 0;
        }
        vkDestroyDescriptorPool(rt.vk, descriptorPool, null);
        vkDestroyPipeline(rt.vk, pipeline, null);
        vkDestroyPipelineLayout(rt.vk, pipelineLayout, null);
        vkDestroyDescriptorSetLayout(rt.vk, descriptorSetLayout, null);
        vkDestroyShaderModule(rt.vk, shaderModule, null);
    }
}
