package dev.rtbridge;

import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import net.irisshaders.iris.shadows.ShadowRenderer;
import net.irisshaders.iris.targets.RenderTarget;
import net.irisshaders.iris.uniforms.CapturedRenderingState;
import net.irisshaders.iris.uniforms.SystemTimeUniforms;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;

import static org.lwjgl.util.shaderc.Shaderc.*;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.util.vma.Vma.*;

/**
 * Stage 2: ray-traced sun/moon shadows. Runs right after the patched pack's deferred3 pass (which clears colortex12 to
 * -1): for every pixel of the render-resolution quadrant it rebuilds the world position from depth exactly like the
 * pack (GetViewPosition: quadrant coordinate * 4 - 1, temporal jitter, gbufferProjectionInverse), shoots one ray
 * towards a random point of the sun's disc, alpha-tests cutout geometry against the block atlas, and writes the
 * visibility (0..1) into colortex12.r. deferred12 uses it instead of its shadow map. Sky / DH pixels keep -1.
 */
final class RtShadowPass {
    /** Patched deferred3 writes colortex5, 7 and 12. */
    static final int[] PASS_OUTPUTS = {5, 7, 12};
    private static final int OUTPUT_VISIBILITY = 2;
    private static final int PUSH_SIZE = 208;
    private static final float MAX_DISTANCE = 512f;

    private static final String SHADER = """
            #version 460
            #extension GL_EXT_ray_query : require
            #extension GL_EXT_buffer_reference : require
            #extension GL_EXT_buffer_reference_uvec2 : require
            #extension GL_EXT_nonuniform_qualifier : require
            #define RT_ENTITY_TEXTURES
            """ + "#define MAX_ENTITY_TEXTURES " + EntityCapture.MAX_TEXTURES + "\n" + """
            layout(local_size_x = 8, local_size_y = 8) in;
            layout(set = 0, binding = 0) uniform accelerationStructureEXT tlas;
            layout(set = 0, binding = 1) uniform sampler2D depthTex;
            layout(set = 0, binding = 2, rgba16f) uniform image2D outImage; // in: deferred3's normal + flags; out: visibility
            layout(set = 0, binding = 3) uniform sampler2D blockAtlas;
            layout(set = 0, binding = 4, rgba8) uniform writeonly image2D debugImage; // rayTracing=shadows
            layout(set = 0, binding = 5) uniform sampler2D entityTextures[MAX_ENTITY_TEXTURES]; // unused slots: block atlas
            layout(set = 0, binding = 6) uniform sampler2D noHandDepth; // Iris's copy from before the hand was drawn
            layout(push_constant) uniform Params {
                mat4 projectionInverse; // pack's gbufferProjectionInverse
                mat4 viewInverse;       // pack's gbufferModelViewInverse
                vec4 cameraOffset;      // camera position - TLAS origin block; w = max ray length
                vec4 light;             // world direction to the sun/moon; w = tan(angular radius)
                vec4 screen;            // JitterSampleOffset.xy, 1/width, 1/height (full framebuffer)
                ivec4 region;           // render width, render height, frame, flags (1: alpha test, 2: GL-style matrix, 4: debug image, 8: god rays, 16: DH-only shadow map)
                uvec2 sectionTable;
            } pc;

            """ + RtGlsl.SCENE + """

            // The depth buffer is reverse-Z (1 = near, 0 = sky). The pack sees 1 - depth and an "undone" projection;
            // with Minecraft's own projection the raw value is already the clip-space z.
            vec3 worldPos(ivec2 p) {
                p = clamp(p, ivec2(0), pc.region.xy - 1);
                float depth = texelFetch(depthTex, p, 0).r;
                float ndcZ = (pc.region.w & 2) != 0 ? 1.0 - 2.0 * depth : depth;
                vec2 coord = (vec2(p) + 0.5) * pc.screen.zw - pc.screen.xy * 0.5;
                vec4 v = pc.projectionInverse * vec4(coord * 4.0 - 1.0, ndcZ, 1.0);
                return (pc.viewInverse * vec4(v.xyz / v.w, 1.0)).xyz;
            }

            uint hash(uint x) {
                x ^= x >> 16; x *= 0x7feb352du; x ^= x >> 15; x *= 0x846ca68bu; x ^= x >> 16;
                return x;
            }


            #define OUTPUT(v) imageStore(outImage, p, v)

            vec3 worldPosAt(ivec2 p, float depth) {
                float ndcZ = (pc.region.w & 2) != 0 ? 1.0 - 2.0 * depth : depth;
                vec2 coord = (vec2(p) + 0.5) * pc.screen.zw - pc.screen.xy * 0.5;
                vec4 v = pc.projectionInverse * vec4(coord * 4.0 - 1.0, ndcZ, 1.0);
                return (pc.viewInverse * vec4(v.xyz / v.w, 1.0)).xyz;
            }

            // Sun visibility from a point in the air (mask: triangles; glass and water let sunlight through).
            float sunVisible(vec3 from, vec3 L, uint seed, uint mask) {
                float r1 = float(hash(seed)) / 4294967296.0, r2 = float(hash(seed + 1u)) / 4294967296.0;
                vec3 t = normalize(cross(abs(L.y) < 0.99 ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0), L));
                vec3 b = cross(L, t);
                float radius = sqrt(r1) * pc.light.w, angle = 6.2831853 * r2;
                vec3 dir = normalize(L + (t * cos(angle) + b * sin(angle)) * radius);
                rayQueryEXT rq;
                rayQueryInitializeEXT(rq, tlas, gl_RayFlagsTerminateOnFirstHitEXT, mask, from, 0.0, dir, 512.0);
                while (rayQueryProceedEXT(rq)) {
                    if (candidateCounts(rayQueryGetIntersectionInstanceCustomIndexEXT(rq, false), rayQueryGetIntersectionGeometryIndexEXT(rq, false),
                            rayQueryGetIntersectionPrimitiveIndexEXT(rq, false), rayQueryGetIntersectionBarycentricsEXT(rq, false), false))
                        rayQueryConfirmIntersectionEXT(rq);
                }
                return rayQueryGetIntersectionTypeEXT(rq, true) == gl_RayQueryCommittedIntersectionNoneEXT ? 1.0 : 0.0;
            }

            // God rays (composite5): the pack sums 32 shadow-map samples along the view ray (up to 100 blocks or
            // the surface). Here: 4 jittered sun rays along it, scaled to the same "lit samples out of 32" count.
            const int GODRAY_SAMPLES = 4;
            void godrays(ivec2 p) {
                vec4 prev = imageLoad(outImage, p); // y, z, w: composite4's rain slot (RtRainPass), kept
                if (prev.x < -2.5) return; // composite4 wrote -3: god rays off (the slot is there for the rain)
                float depth = texelFetch(depthTex, p, 0).r;
                // The view direction from two points of the pixel's ray (a single point near the camera is thrown far
                // off by view bobbing, which moves the eye a few centimetres).
                vec3 nearPoint = worldPosAt(p, 0.5), farPoint = worldPosAt(p, 0.02);
                vec3 dir = normalize(farPoint - nearPoint);
                float span = min(depth > 0.0 ? length(worldPosAt(p, depth)) : 1e9, 100.0);
                vec3 L = normalize(pc.light.xyz);
                uint seed = hash(uint(p.x) * 7919u + hash(uint(p.y) * 104729u + uint(pc.region.z) * 2654435761u));
                float jitter = float(hash(seed + 7u)) / 4294967296.0;
                float lit = 0.0;
                for (int i = 0; i < GODRAY_SAMPLES; i++) {
                    float d = span * (float(i) + jitter) / float(GODRAY_SAMPLES);
                    // (entities only past the first block: in first person the camera sits inside the player's head)
                    lit += sunVisible(pc.cameraOffset.xyz + dir * d, L, seed + uint(i) * 16u, d > 1.0 ? MASK_TRIANGLES | MASK_ENTITY : MASK_TRIANGLES);
                }
                OUTPUT(vec4(lit / float(GODRAY_SAMPLES) * span * 0.32, prev.yzw)); // 0.32 = 32 samples / 100 blocks
            }

            void main() {
                ivec2 p = ivec2(gl_GlobalInvocationID.xy);
                if (p.x >= pc.region.x || p.y >= pc.region.y) return;
                if ((pc.region.w & 8) != 0) { godrays(p); return; }
                float depth = texelFetch(depthTex, p, 0).r;
                if (depth <= 0.0) { // sky (and DH terrain): -2 = "traced this frame, no data here" (deferred3 leaves -1)
                    OUTPUT(vec4(-2.0));
                    if ((pc.region.w & 4) != 0) imageStore(debugImage, p, vec4(0.25, 0.4, 0.7, 1.0));
                    return;
                }

                // Surfaces facing away from the sun are in its shadow: no ray needed. Grass and leaves are lit from
                // both sides in the pack, so they always trace. (deferred3 wrote the pack's encoded view-space
                // geometric normal into g/b and the two-sided flag into a; an older pack leaves all -1 there.)
                vec3 L = normalize(pc.light.xyz);
                vec4 surface = imageLoad(outImage, p);
                // a = kind (0 = solid, 1 = grass/plants, 2 = leaves; 1 and 2 are two-sided) + parallax depth offset
                // * 0.5 (an older pack: -1, no information; a pack before leaves were told apart: 0/1 only)
                bool packInfo = surface.a >= 0.0;
                bool twoSided = surface.a > 0.75;
                bool leaves = surface.a > 1.75;
                float parallax = packInfo ? (surface.a - (leaves ? 2.0 : twoSided ? 1.0 : 0.0)) * 2.0 : 0.0;
                vec3 geoNormal = vec3(0.0);
                if (packInfo) {
                    vec2 fenc = surface.gb * 4.0 - 2.0;
                    float f = dot(fenc, fenc);
                    geoNormal = normalize(mat3(pc.viewInverse) * vec3(fenc * sqrt(max(1.0 - f / 4.0, 0.0)), 1.0 - f / 2.0));
                    // Block faces are axis-aligned: snap. The view-space encoding rounds the normal by ~1e-4, an
                    // error that changes as the camera turns; with the sun in a face's plane that alone flipped the
                    // facing test (and a leaf's side to start from) every frame: whole faces flickered lit/black.
                    vec3 an = abs(geoNormal);
                    if (max(an.x, max(an.y, an.z)) > 0.999)
                        geoNormal = an.x > an.y && an.x > an.z ? vec3(sign(geoNormal.x), 0.0, 0.0)
                                : an.y > an.z ? vec3(0.0, sign(geoNormal.y), 0.0) : vec3(0.0, 0.0, sign(geoNormal.z));
                    if (!twoSided && dot(geoNormal, L) < 0.0) {
                        OUTPUT(vec4(0.0, float((pc.region.w & 16) != 0), 0.0, 0.0));
                        if ((pc.region.w & 4) != 0) imageStore(debugImage, p, vec4(0.0, 0.0, 0.0, 1.0));
                        return;
                    }
                }

                vec3 w = worldPos(p);
                vec3 toCamera = pc.viewInverse[3].xyz - w;
                vec3 n;
                if (packInfo) {
                    n = dot(geoNormal, toCamera) < 0.0 ? -geoNormal : geoNormal;
                    // Parallax (POM) wrote a depth up to 0.2 blocks inside the block, along the view ray (the inverse of
                    // gbuffers_terrain's offset): a ray from there would hit the block itself, so start on its surface.
                    if (parallax > 0.0) {
                        vec3 viewDir = -normalize(toCamera);
                        w -= viewDir * (parallax * 0.2 / (clamp(dot(viewDir, -n), 0.0, 1.0) + 0.00001));
                        toCamera = pc.viewInverse[3].xyz - w;
                    }
                } else {
                    // Geometric normal from the neighbours (the nearer one on each axis keeps edges clean).
                    vec3 dx0 = w - worldPos(p - ivec2(1, 0)), dx1 = worldPos(p + ivec2(1, 0)) - w;
                    vec3 dy0 = w - worldPos(p - ivec2(0, 1)), dy1 = worldPos(p + ivec2(0, 1)) - w;
                    // (at the quadrant edge one neighbour is the pixel itself: use the other)
                    vec3 dx = (dot(dx0, dx0) < dot(dx1, dx1) && dot(dx0, dx0) > 1e-12) || dot(dx1, dx1) <= 1e-12 ? dx0 : dx1;
                    vec3 dy = (dot(dy0, dy0) < dot(dy1, dy1) && dot(dy0, dy0) > 1e-12) || dot(dy1, dy1) <= 1e-12 ? dy0 : dy1;
                    vec3 c = cross(dx, dy);
                    n = dot(c, c) > 1e-20 ? normalize(c) : normalize(toCamera);
                    if (dot(n, toCamera) < 0.0) n = -n;
                }

                float dist = length(toCamera);
                // Foliage seen from its shadowed side (sun behind the leaf): the sunlight that reaches it comes through
                // the leaf. A ray from the camera side would cross the leaf's own opaque texel and always be blocked,
                // so start on the sun side instead (deferred12 shades this as transmitted light). A leaf block's
                // own leaves don't block it either: the ray starts where it leaves that block, so leaves at the
                // edge of a canopy get light and the ones deeper inside stay shadowed by the blocks in front.
                bool through = packInfo && twoSided && dot(n, L) < 0.0;
                vec3 origin = w + pc.cameraOffset.xyz + (through ? -n : n) * (0.01 + dist * 0.0006);

                uint seed = hash(uint(p.x) * 1973u + hash(uint(p.y) * 9277u + uint(pc.region.z) * 26699u));
                float r1 = float(hash(seed)) / 4294967296.0, r2 = float(hash(seed + 1u)) / 4294967296.0;
                vec3 t = normalize(cross(abs(L.y) < 0.99 ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0), L));
                vec3 b = cross(L, t);
                float radius = sqrt(r1) * pc.light.w, angle = 6.2831853 * r2;
                vec3 dir = normalize(L + (t * cos(angle) + b * sin(angle)) * radius);

                float tMin = 0.0;
                if (through && leaves) {
                    // (origin is just behind the face, inside the leaf block; TLAS space has the block grid on integers)
                    vec3 cell = floor(origin);
                    vec3 safeDir = vec3(abs(dir.x) > 1e-6 ? dir.x : 1e-6, abs(dir.y) > 1e-6 ? dir.y : 1e-6,
                            abs(dir.z) > 1e-6 ? dir.z : 1e-6);
                    vec3 tExit = (cell + step(0.0, safeDir) - origin) / safeDir;
                    tMin = min(max(min(tExit.x, min(tExit.y, tExit.z)), 0.0) + 0.002, pc.cameraOffset.w * 0.5);
                }

                rayQueryEXT rq;
                // (no entities for the first-person hand, which sits inside the player's own body: its pixels are
                // the ones whose depth differs from Iris's copy taken before the hand was drawn)
                bool hand = depth != texelFetch(noHandDepth, p, 0).r;
                rayQueryInitializeEXT(rq, tlas, gl_RayFlagsTerminateOnFirstHitEXT, hand ? MASK_TRIANGLES : MASK_TRIANGLES | MASK_ENTITY,
                        origin, tMin, dir, pc.cameraOffset.w);
                // Stained glass the sunlight passes on its way (the colour only matters when nothing blocks it, so
                // the order the candidates come in does not)
                vec3 sunTint = vec3(1.0);
                while (rayQueryProceedEXT(rq)) {
                    if (rayQueryGetIntersectionTypeEXT(rq, false) != gl_RayQueryCandidateIntersectionTriangleEXT) continue;
                    // Alpha quads (leaves, grass, flowers, small light sources): solid only where the block texture is.
                    if ((pc.region.w & 1) == 0) { rayQueryConfirmIntersectionEXT(rq); continue; }
                    vec3 tint;
                    int kind = candidateKind(rayQueryGetIntersectionInstanceCustomIndexEXT(rq, false),
                            rayQueryGetIntersectionGeometryIndexEXT(rq, false), rayQueryGetIntersectionPrimitiveIndexEXT(rq, false),
                            rayQueryGetIntersectionBarycentricsEXT(rq, false), RAY_SUN, tint);
                    if (kind == CANDIDATE_HIT) rayQueryConfirmIntersectionEXT(rq);
                    else if (kind == CANDIDATE_TINT) sunTint *= tint;
                }
                float visibility = rayQueryGetIntersectionTypeEXT(rq, true) == gl_RayQueryCommittedIntersectionNoneEXT ? 1.0 : 0.0;
                // r, b, a = sunlight colour reaching the surface (visibility x stained glass tint); g = 1: the shadow
                // map holds only Distant Horizons terrain (deferred12 adds its shadows: DH terrain isn't in the RT scene)
                vec3 sun = visibility * sunTint;
                OUTPUT(vec4(sun.r, float((pc.region.w & 16) != 0), sun.g, sun.b));
                if ((pc.region.w & 4) != 0) imageStore(debugImage, p, vec4(vec3(0.08 + 0.92 * visibility), 1.0));
            }
            """;

    private final RayTracing rt;
    private long shaderModule, descriptorSetLayout, pipelineLayout, pipeline, descriptorPool, nearestSampler;

    private long depthImage, depthView;

    private VulkanGpuTexture depthTexture;
    // rayTracing=shadows: the raw traced visibility, shown full screen after the final pass
    private long debugImage, debugAllocation, debugView;
    private int debugW, debugH, debugDrawW, debugDrawH;
    private boolean debugNeedsLayout, debugWritten;
    /** Iris frame counter of the last traced frame (the shadow map's shadowtex1 copy is skipped while this is recent). */
    int lastRunFrame = Integer.MIN_VALUE / 2;
    private boolean warnedStorage, loggedFirst;

    /** Patched composite4 (RT_GODRAYS) writes colortex7 and 12: the god ray pass fills colortex12 for composite5. */
    static final int[] GODRAY_PASS_OUTPUTS = {7, 12};
    private final boolean godrays;
    /** Angular radius (degrees) of the sun disc the god ray samples aim at. */
    private static final float GODRAY_SUN_RADIUS = 2.5f;

    RtShadowPass(RayTracing rt, boolean godrays) {
        this.rt = rt;
        this.godrays = godrays;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(rt.vk.getPhysicalDevice(), props);
            if (props.limits().maxPushConstantsSize() < PUSH_SIZE)
                throw new IllegalStateException("push constant limit " + props.limits().maxPushConstantsSize() + " < " + PUSH_SIZE);

            ByteBuffer spirv = compile();
            LongBuffer out = stack.mallocLong(1);
            RayTracing.check(vkCreateShaderModule(rt.vk, VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spirv), null, out), "vkCreateShaderModule");
            shaderModule = out.get(0);
            MemoryUtil.memFree(spirv);

            VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(7, stack);
            bindings.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            bindings.get(1).binding(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            bindings.get(2).binding(2).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            bindings.get(3).binding(3).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            bindings.get(4).binding(4).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            bindings.get(5).binding(5).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(EntityCapture.MAX_TEXTURES).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            bindings.get(6).binding(6).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            RayTracing.check(vkCreateDescriptorSetLayout(rt.vk, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(bindings), null, out), "vkCreateDescriptorSetLayout");
            descriptorSetLayout = out.get(0);

            VkPushConstantRange.Buffer push = VkPushConstantRange.calloc(1, stack).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(PUSH_SIZE);
            RayTracing.check(vkCreatePipelineLayout(rt.vk, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                    .pSetLayouts(stack.longs(descriptorSetLayout)).pPushConstantRanges(push), null, out), "vkCreatePipelineLayout");
            pipelineLayout = out.get(0);

            VkComputePipelineCreateInfo.Buffer pci = VkComputePipelineCreateInfo.calloc(1, stack);
            pci.get(0).sType$Default().layout(pipelineLayout).stage(s -> s.sType$Default()
                    .stage(VK_SHADER_STAGE_COMPUTE_BIT).module(shaderModule).pName(stack.UTF8("main")));
            RayTracing.check(vkCreateComputePipelines(rt.vk, VK_NULL_HANDLE, pci, null, out), "vkCreateComputePipelines");
            pipeline = out.get(0);

            VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(3, stack);
            sizes.get(0).type(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(64);
            sizes.get(1).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(64 * (3 + EntityCapture.MAX_TEXTURES));
            sizes.get(2).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(128);
            RayTracing.check(vkCreateDescriptorPool(rt.vk, VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
                    .flags(VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT).maxSets(64).pPoolSizes(sizes), null, out), "vkCreateDescriptorPool");
            descriptorPool = out.get(0);

            VkSamplerCreateInfo si = VkSamplerCreateInfo.calloc(stack).sType$Default()
                    .magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_NEAREST).mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).maxLod(VK_LOD_CLAMP_NONE);
            RayTracing.check(vkCreateSampler(rt.vk, si, null, out), "vkCreateSampler");
            nearestSampler = out.get(0);
        }
        RTBridge.LOGGER.info(godrays ? "[RTBridge] Ray traced god rays ready (4 sun rays per pixel)"
                : "[RTBridge] Ray traced shadows ready (sun angular radius {} deg, rtSunRadius in the config)", DlssConfig.instance().rtSunRadius);
    }

    private static ByteBuffer compile(String... defines) {
        long compiler = shaderc_compiler_initialize();
        long options = shaderc_compile_options_initialize();
        try {
            shaderc_compile_options_set_target_env(options, shaderc_target_env_vulkan, shaderc_env_version_vulkan_1_2);
            shaderc_compile_options_set_target_spirv(options, shaderc_spirv_version_1_5);
            shaderc_compile_options_set_optimization_level(options, shaderc_optimization_level_performance);
            for (int i = 0; i + 1 < defines.length; i += 2) shaderc_compile_options_add_macro_definition(options, defines[i], defines[i + 1]);
            long result = shaderc_compile_into_spv(compiler, SHADER, shaderc_compute_shader, "rtbridge_rt_shadows.comp", "main", options);
            try {
                if (shaderc_result_get_compilation_status(result) != shaderc_compilation_status_success)
                    throw new IllegalStateException("ray traced shadow shader: " + shaderc_result_get_error_message(result));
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

    /**
     * @param output   colortex12 as just written by deferred3 (the texture deferred12 will read)
     * @param depth    the main depth texture (opaque geometry only at this point)
     * @param dlssJitter true when the pack uses the DLSS jitter sequence (DLSS_ENABLED)
     */
    void run(VkCommandBuffer cb, RtScene scene, GpuTextureView output, GpuTexture depth, GpuTexture noHandDepth, boolean dlssJitter) {
        if (!scene.hasTlas()) return; // pack falls back to its shadow map (colortex12 stays -1)
        VulkanGpuTextureView outView = (VulkanGpuTextureView) output;
        VulkanGpuTexture out = (VulkanGpuTexture) outView.texture();
        if ((out.usage() & RenderTarget.USAGE_STORAGE) == 0) {
            if (!warnedStorage) {
                warnedStorage = true;
                RTBridge.LOGGER.warn("[RTBridge] Ray traced shadows: colortex12 has no storage usage (DLSS not initialised?); using the shadow map");
            }
            return;
        }
        VulkanGpuTexture depthTex = (VulkanGpuTexture) depth;
        ensureDepthView(depthTex);
        GpuTextureView atlasView = Minecraft.getInstance().getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS).getTextureView();

        int fullW = out.getWidth(0), fullH = out.getHeight(0);
        int renderW = fullW / 2, renderH = fullH / 2; // SEUS HRR renders into one quadrant
        int frame = SystemTimeUniforms.COUNTER.getAsInt();
        boolean debug = !godrays && DlssConfig.instance().rayTracing == 3;
        ensureDebugImage(renderW, renderH);

        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (debugNeedsLayout) {
                VkImageMemoryBarrier.Buffer ib = VkImageMemoryBarrier.calloc(1, stack).sType$Default()
                        .srcAccessMask(0).dstAccessMask(VK_ACCESS_SHADER_WRITE_BIT)
                        .oldLayout(VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK_IMAGE_LAYOUT_GENERAL)
                        .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                        .image(debugImage).subresourceRange(r -> r.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1));
                vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, null, ib);
                debugNeedsLayout = false;
            }
            // depth writes + deferred3's colortex12 write + last frame's blit out of the debug image -> this pass
            RtScene.memoryBarrier(cb, VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_TRANSFER_READ_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);

            LongBuffer setOut = stack.mallocLong(1);
            RayTracing.check(vkAllocateDescriptorSets(rt.vk, VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
                    .descriptorPool(descriptorPool).pSetLayouts(stack.longs(descriptorSetLayout)), setOut), "vkAllocateDescriptorSets");
            long set = setOut.get(0);
            rt.retire(() -> {
                try (MemoryStack s = MemoryStack.stackPush()) {
                    vkFreeDescriptorSets(rt.vk, descriptorPool, s.longs(set));
                }
            });

            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(7, stack);
            VkWriteDescriptorSetAccelerationStructureKHR asWrite = VkWriteDescriptorSetAccelerationStructureKHR.calloc(stack).sType$Default()
                    .pAccelerationStructures(stack.longs(scene.tlas()));
            writes.get(0).sType$Default().pNext(asWrite.address()).dstSet(set).dstBinding(0).descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR);
            writes.get(1).sType$Default().dstSet(set).dstBinding(1).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(nearestSampler).imageView(depthView).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
            writes.get(2).sType$Default().dstSet(set).dstBinding(2).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(outView.vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
            writes.get(3).sType$Default().dstSet(set).dstBinding(3).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(nearestSampler)
                            .imageView(((VulkanGpuTextureView) atlasView).vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
            writes.get(4).sType$Default().dstSet(set).dstBinding(4).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(debugView).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
            long[] entityViews = scene.entityTextureViews();
            VkDescriptorImageInfo.Buffer entityInfos = VkDescriptorImageInfo.calloc(EntityCapture.MAX_TEXTURES, stack);
            long atlasHandle = ((VulkanGpuTextureView) atlasView).vkImageView();
            for (int i = 0; i < EntityCapture.MAX_TEXTURES; i++)
                entityInfos.get(i).sampler(nearestSampler).imageView(i < entityViews.length && entityViews[i] != 0 ? entityViews[i] : atlasHandle).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
            writes.get(5).sType$Default().dstSet(set).dstBinding(5).descriptorCount(EntityCapture.MAX_TEXTURES)
                    .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(entityInfos);
            writes.get(6).sType$Default().dstSet(set).dstBinding(6).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(nearestSampler)
                            .imageView(noHandDepth != null ? rt.depthView(noHandDepth) : depthView).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
            vkUpdateDescriptorSets(rt.vk, writes, null);

            // The pack's matrices and light direction (worldLightVector = normalize(shadowModelViewInverse[2].xyz)).
            Matrix4f viewInverse = new Matrix4f(CapturedRenderingState.INSTANCE.getGbufferModelView()).invert();
            Matrix4f projection = new Matrix4f(CapturedRenderingState.INSTANCE.getGbufferProjection());
            Matrix4f projectionInverse = new Matrix4f(projection).invert();
            boolean glStyle = isGlStyle(projection);
            Matrix4f shadowInverse = new Matrix4f(ShadowRenderer.MODELVIEW).invert();
            Vector3f light = new Vector3f(shadowInverse.m20(), shadowInverse.m21(), shadowInverse.m22()).normalize();
            Vec3 cam = Minecraft.getInstance().gameRenderer.mainCamera().position();
            float[] jitter = jitter(frame, dlssJitter);

            ByteBuffer pc = stack.malloc(PUSH_SIZE);
            projectionInverse.get(0, pc);
            viewInverse.get(64, pc);
            pc.putFloat(128, (float) (cam.x - scene.originX())).putFloat(132, (float) (cam.y - scene.originY()))
                    .putFloat(136, (float) (cam.z - scene.originZ())).putFloat(140, MAX_DISTANCE);
            pc.putFloat(144, light.x).putFloat(148, light.y).putFloat(152, light.z).putFloat(156, (float) Math.tan(Math.toRadians(
                    // god rays: a wider sun so shadow edges in the air are soft (a camera bob across a ridge's shadow
                    // edge otherwise flips the haze of the whole screen at once)
                    godrays ? Math.max(DlssConfig.instance().rtSunRadius, GODRAY_SUN_RADIUS) : DlssConfig.instance().rtSunRadius)));
            pc.putFloat(160, (jitter[0] * 2f - 1f) / fullW).putFloat(164, (jitter[1] * 2f - 1f) / fullH)
                    .putFloat(168, 1f / fullW).putFloat(172, 1f / fullH);
            pc.putInt(176, renderW).putInt(180, renderH).putInt(184, frame).putInt(188, 1 | (glStyle ? 2 : 0) | (debug ? 4 : 0) | (godrays ? 8 : 0)
                    | (!godrays && RayTracing.replacesShadowPass() ? 16 : 0));
            if (!loggedFirst && !godrays) RTBridge.LOGGER.info("[RTBridge] Ray traced shadows: projection is {} (light {})",
                    glStyle ? "OpenGL-style" : "reverse-Z", light);
            pc.putLong(192, scene.sectionTableAddress()).putLong(200, 0L);

            vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
            vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0, stack.longs(set), null);
            vkCmdPushConstants(cb, pipelineLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
            vkCmdDispatch(cb, (renderW + 7) / 8, (renderH + 7) / 8, 1);

            // visibility write -> deferred12 samples it
            RtScene.memoryBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                    VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
        }
        debugWritten = debug;
        lastRunFrame = frame;
        debugDrawW = renderW;
        debugDrawH = renderH;
        if (!loggedFirst) {
            loggedFirst = true;
            RTBridge.LOGGER.info("[RTBridge] Ray traced {}: first frame ({}x{} of {}x{}, depth fmt {}, {} jitter)",
                    godrays ? "god rays" : "shadows", renderW, renderH, fullW, fullH, VulkanConst.toVk(depth.getFormat()), dlssJitter ? "DLSS" : "pack");
        }
    }

    /** True if depth grows with distance (OpenGL -1..1), false for reverse-Z (1 at the near plane, falling). */
    static boolean isGlStyle(Matrix4f projection) {
        org.joml.Vector4f near = projection.transform(new org.joml.Vector4f(0, 0, -1, 1));
        org.joml.Vector4f far = projection.transform(new org.joml.Vector4f(0, 0, -100, 1));
        return far.z / far.w > near.z / near.w;
    }

    /** Same sequences as the patched pack's shaders.properties (jitterX/jitterY). */
    static float[] jitter(int frameCounter, boolean dlss) {
        if (dlss) {
            int n = Math.floorMod(frameCounter, 32) + 1;
            return new float[]{halton(n, 2), halton(n, 3)};
        }
        int frames = Math.floorMod(frameCounter, 16);
        double x = frames * 12664745.0 / 16777216.0, y = frames * 9560333.0 / 16777216.0;
        return new float[]{(float) (x - Math.floor(x)), (float) (y - Math.floor(y))};
    }

    private static float halton(int index, int base) {
        double f = 1, r = 0;
        for (int i = index; i > 0; i /= base) {
            f /= base;
            r += f * (i % base);
        }
        return (float) r;
    }

    private void ensureDepthView(VulkanGpuTexture depth) {
        // (the texture object, not the VkImage handle: a recreated texture can reuse the handle value)
        if (depthView != 0 && depthTexture == depth && !depth.isClosed()) return;
        if (depthView != 0) {
            long old = depthView;
            rt.retire(() -> vkDestroyImageView(rt.vk, old, null));
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageViewCreateInfo vi = VkImageViewCreateInfo.calloc(stack).sType$Default().image(depth.vkImage())
                    .viewType(VK_IMAGE_VIEW_TYPE_2D).format(VulkanConst.toVk(depth.getFormat()))
                    .subresourceRange(r -> r.aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT).levelCount(1).layerCount(1));
            LongBuffer out = stack.mallocLong(1);
            RayTracing.check(vkCreateImageView(rt.vk, vi, null, out), "vkCreateImageView(depth)");
            depthView = out.get(0);
            depthImage = depth.vkImage();
            depthTexture = depth;
        }
    }

    private void ensureDebugImage(int w, int h) {
        if (debugImage != 0 && w <= debugW && h <= debugH) return;
        if (debugImage != 0) {
            long oldImage = debugImage, oldAllocation = debugAllocation, oldView = debugView;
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
            RayTracing.check(vmaCreateImage(rt.vma, ci, ai, pImage, pAlloc, null), "vmaCreateImage(shadow debug)");
            debugImage = pImage.get(0);
            debugAllocation = pAlloc.get(0);
            VkImageViewCreateInfo vi = VkImageViewCreateInfo.calloc(stack).sType$Default().image(debugImage)
                    .viewType(VK_IMAGE_VIEW_TYPE_2D).format(VK_FORMAT_R8G8B8A8_UNORM)
                    .subresourceRange(r -> r.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1));
            LongBuffer pView = stack.mallocLong(1);
            RayTracing.check(vkCreateImageView(rt.vk, vi, null, pView), "vkCreateImageView(shadow debug)");
            debugView = pView.get(0);
        }
        debugW = w;
        debugH = h;
        debugNeedsLayout = true;
    }

    /** rayTracing=shadows: replace the picture with this frame's raw traced visibility (no denoising, no upscaling). */
    void drawDebug(VkCommandBuffer cb) {
        if (!debugWritten) return;
        debugWritten = false;
        GpuTexture target = Minecraft.getInstance().gameRenderer.mainRenderTarget().getColorTexture();
        if (!(target instanceof VulkanGpuTexture vt) || (vt.usage() & GpuTexture.USAGE_COPY_DST) == 0) return;
        int w = vt.getWidth(0), h = vt.getHeight(0);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkMemoryBarrier.Buffer mb = VkMemoryBarrier.calloc(1, stack).sType$Default()
                    .srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
                    | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, mb, null, null);
            VkImageBlit.Buffer blit = VkImageBlit.calloc(1, stack);
            blit.get(0).srcSubresource(s -> s.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1))
                    .dstSubresource(s -> s.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1));
            blit.get(0).srcOffsets(1).set(debugDrawW, debugDrawH, 1);
            blit.get(0).dstOffsets(1).set(w, h, 1);
            vkCmdBlitImage(cb, debugImage, VK_IMAGE_LAYOUT_GENERAL, vt.vkImage(), VK_IMAGE_LAYOUT_GENERAL, blit, VK_FILTER_NEAREST);
            VkMemoryBarrier.Buffer after = VkMemoryBarrier.calloc(1, stack).sType$Default()
                    .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
                            | VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
                    | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT, 0, after, null, null);
        }
    }

    void destroy() {
        if (debugImage != 0) {
            vkDestroyImageView(rt.vk, debugView, null);
            vmaDestroyImage(rt.vma, debugImage, debugAllocation);
        }
        if (depthView != 0) vkDestroyImageView(rt.vk, depthView, null);
        vkDestroySampler(rt.vk, nearestSampler, null);
        vkDestroyDescriptorPool(rt.vk, descriptorPool, null);
        vkDestroyPipeline(rt.vk, pipeline, null);
        vkDestroyPipelineLayout(rt.vk, pipelineLayout, null);
        vkDestroyDescriptorSetLayout(rt.vk, descriptorSetLayout, null);
        vkDestroyShaderModule(rt.vk, shaderModule, null);
    }
}
