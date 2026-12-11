package dev.rtbridge;

import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import net.irisshaders.iris.targets.RenderTarget;
import net.irisshaders.iris.uniforms.CapturedRenderingState;
import net.irisshaders.iris.uniforms.SystemTimeUniforms;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;

import static org.lwjgl.util.shaderc.Shaderc.*;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR;
import static org.lwjgl.vulkan.VK10.*;

/**
 * GPU rain and snow (replaces Particle Rain / vanilla weather while the pack's RT_RAIN is on). Runs right after the
 * patched composite4 (and the god ray pass) while the pack's RT_RAIN option is on (read from Iris, with RAIN_DENSITY).
 * For every render-resolution pixel the view ray walks a world-anchored grid of 1x1 block columns (sheared by the
 * wind); each column holds a few drops that repeat every 6-12 blocks and fall with time. A drop the ray passes close
 * to adds coverage (thin drops far away fade with the pixel size), unless an upward ray towards where it came from hits
 * any block (roofs, glass, leaves). Coverage in front of the first surface goes to colortex12.y, coverage between a
 * translucent surface (glass) and the solid geometry behind it to .z; .w = marker no other colortex12 writer uses
 * (composite5 shades only pixels carrying it): 7.5 + 0.45 x side for rain, where side (-1..1) is where the pixel's
 * ray passes the strongest drop across its width (composite5 refracts through it), 9.5 for snow. Nothing is written
 * when it is not raining.
 */
final class RtRainPass {
    static final int[] PASS_OUTPUTS = RtShadowPass.GODRAY_PASS_OUTPUTS;
    private static final int PUSH_SIZE = 256;
    /** Size of a RainParams block (std140 / push layout: 6 x 16 bytes). */
    static final int PARAMS_BYTES = 96;
    private static final float MAX_DISTANCE = 36f;
    private static final double START_NANOS = System.nanoTime();

    /**
     * The rain field, shared with the reflection rays (RtGiPass). Needs {@code tlas} and {@code MASK_TRIANGLES}.
     * RainParams: cameraOffset (camera - TLAS origin; w = max rain distance), origin (TLAS origin block; w = streak
     * length as float bits), rain (strength, fall offset mod 120, sway phase, thunder), wind (shear x, z, pixel angle
     * (world size of a render pixel per block of distance), flakes per column and period (flakeCount)), flags (x: 1 active, y: 1 snow, z: second sway
     * phase (radians, float bits), w: SNOW_SIZE (float bits)), drift (xy: column offset that keeps the columns at the
     * camera's height in place when the wind's slant changes).
     */
    static final String FIELD_GLSL = """
            struct RainParams { vec4 cameraOffset; ivec4 origin; vec4 rain; vec4 wind; ivec4 flags; vec4 drift; };

            uint rainHash(uint x) {
                x ^= x >> 16; x *= 0x7feb352du; x ^= x >> 15; x *= 0x846ca68bu; x ^= x >> 16;
                return x;
            }
            float rainRnd(uint h) { return float(h & 0xFFFFFFu) / 16777216.0; }
            float rainDbgT; // distance along the ray of the strongest flake in front (rtRainDebug; snow: the flake's light)

            // Open sky above the drop, along the direction it fell from (any block in the way stops the rain)
            bool rainFromSky(vec3 pos, vec3 up) {
                rayQueryEXT rq;
                rayQueryInitializeEXT(rq, tlas, gl_RayFlagsTerminateOnFirstHitEXT, MASK_TRIANGLES, pos, 0.02, up, 400.0);
                while (rayQueryProceedEXT(rq)) {
                    if (rayQueryGetIntersectionTypeEXT(rq, false) == gl_RayQueryCandidateIntersectionTriangleEXT)
                        rayQueryConfirmIntersectionEXT(rq);
                }
                return rayQueryGetIntersectionTypeEXT(rq, true) == gl_RayQueryCommittedIntersectionNoneEXT;
            }

            // Rain coverage along o + dir * t (TLAS space), t in [tStart, tEnd]: drops before tSplit add to .x, the
            // rest to .y. dist0 = how far the light already travelled to o (reflections: camera -> surface): pixel
            // footprint and distance fades use dist0 + t. bestSide: where the strongest drop is crossed across its
            // width (-1..1). Each 1x1 column (in wind-sheared space) holds on average rp.wind.w drops (up to 10 slots), repeating
            // every 6-12 blocks.
            vec2 rainAlong(RainParams rp, vec3 o, vec3 dir, float tStart, float tEnd, float tSplit, float dist0,
                           int maxSkyRays, out float bestSide) {
                bestSide = 0.0;
                rainDbgT = -1.0;
                bool snow = rp.flags.y != 0;
                vec2 s = rp.wind.xy;
                // Sheared space: a drop keeps its q = xz + s * y + drift while it falls, so its column is vertical
                // there. When the wind changes the slant, the columns shift by the change x (y - 64); drift cancels that
                // at the camera's height (without it, high up every gust slid all the flakes sideways, many blocks a
                // second: snow streaming out of hills, unchecked by the sky rays that follow the slant)
                float oyAbs = o.y + float(rp.origin.y) - 64.0;
                vec2 oq = o.xz + s * oyAbs + rp.drift.xy, dq = dir.xz + s * dir.y;
                float len2 = dot(dq, dq);
                if (len2 <= 1e-6 || tEnd <= tStart) return vec2(0.0);
                vec3 up = normalize(vec3(-s.x, 1.0, -s.y));
                float strength = rp.rain.x;
                int slots = clamp(int(ceil(rp.wind.w / 0.8)), 1, 10);
                float slotChance = clamp(rp.wind.w / float(slots), 0.0, 1.0);
                float snowSize = intBitsToFloat(rp.flags.w);
                float width = snow ? 0.03 * snowSize : 0.009, streak = snow ? 0.06 * snowSize : intBitsToFloat(rp.origin.w);
                float maxDist = rp.cameraOffset.w;
                vec2 perp = vec2(-dq.y, dq.x) / sqrt(len2);
                float front = 0.0, behind = 0.0, bestCov = 0.0;
                int skyRays = 0;
                vec2 q = oq + dq * tStart;
                ivec2 cell = ivec2(floor(q));
                ivec2 stepI = ivec2(dq.x >= 0.0 ? 1 : -1, dq.y >= 0.0 ? 1 : -1);
                vec2 inv = vec2(abs(dq.x) > 1e-7 ? 1.0 / dq.x : 1e30, abs(dq.y) > 1e-7 ? 1.0 / dq.y : 1e30);
                vec2 tMax = tStart + (vec2(cell) + max(vec2(stepI), vec2(0.0)) - q) * inv;
                vec2 tDelta = abs(inv);
                for (int i = 0; i < 160; i++) {
                    ivec2 abs2 = cell + rp.origin.xz;
                    uint ch = rainHash(uint(abs2.x) * 73856093u ^ rainHash(uint(abs2.y) * 19349663u));
                    for (int k = 0; k < slots; k++) {
                        uint h = rainHash(ch + uint(k) * 0x9E3779B9u);
                        if (rainRnd(h) > slotChance) continue;
                        uint h2 = rainHash(h), h3 = rainHash(h2);
                        vec2 r = vec2(cell) + 0.05 + 0.9 * vec2(rainRnd(h2), rainRnd(h2 >> 8 ^ h3));
                        if (snow) {
                            // two sway phases, each wrapping at 2 pi on the CPU (one shared phase times 0.83 jumped
                            // whenever it wrapped: every flake moved at once every ~5 s)
                            float off = 6.2831853 * rainRnd(h3);
                            r += 0.22 * vec2(sin(rp.rain.z + off), cos(intBitsToFloat(rp.flags.z) + off * 0.83));
                        }
                        float t = dot(r - oq, dq) / len2;
                        if (t < tStart || t > tEnd) continue;
                        float L = dist0 + t;
                        vec2 e = oq + dq * t - r;
                        float f = max(L * rp.wind.z, width);
                        float cov = (width / f) * clamp(1.0 - length(e) / f, 0.0, 1.0);
                        if (cov <= 0.0) continue;
                        // height within the column's repeat: the drop sits at the bottom (u = 0) of its streak
                        float period = 6.0 + 2.0 * float((h3 >> 4) & 3u);
                        float y = oyAbs + dir.y * t;
                        float u = mod(y + rp.rain.y + period * rainRnd(h3 >> 9), period);
                        float soft = min(f, streak * 0.5);
                        cov *= smoothstep(0.0, soft, u) * (1.0 - smoothstep(streak - soft, streak, u));
                        if (cov <= 0.002) continue;
                        if (!snow) cov *= 1.0 - 0.55 * u / streak;
                        // far drops shrink below a pixel and turn into blocky noise after upscaling: fade them out (the
                        // pack's rain fog is the haze further away); sub-pixel drops weaker than their width alone
                        cov *= smoothstep(0.3, 1.2, L) * (1.0 - smoothstep(10.0, maxDist, L)) * (0.55 + 0.45 * strength);
                        cov *= sqrt(width / f);
                        if (skyRays >= maxSkyRays) continue;
                        skyRays++;
                        if (!rainFromSky(o + dir * t, up)) continue;
                        if (cov > bestCov) {
                            bestCov = cov;
                            if (t < tSplit) rainDbgT = t;
                            bestSide = clamp(dot(e, perp) / f, -1.0, 1.0);
                        }
                        if (t < tSplit) front += (1.0 - front) * cov;
                        else behind += (1.0 - behind) * cov;
                    }
                    float tNext = min(tMax.x, tMax.y);
                    if (tNext > tEnd || front > 0.97) break;
                    if (tMax.x < tMax.y) { tMax.x += tDelta.x; cell.x += stepI.x; }
                    else { tMax.y += tDelta.y; cell.y += stepI.y; }
                }
                return vec2(front, behind);
            }
            """;

    private static final String SHADER = """
            #version 460
            #extension GL_EXT_ray_query : require
            layout(local_size_x = 8, local_size_y = 8) in;
            layout(set = 0, binding = 0) uniform accelerationStructureEXT tlas;
            layout(set = 0, binding = 1) uniform sampler2D depthTex;          // with translucents (glass, water)
            layout(set = 0, binding = 2) uniform sampler2D solidDepthTex;     // before translucents
            layout(set = 0, binding = 3, rgba16f) uniform image2D outImage;   // colortex12
            const uint MASK_TRIANGLES = 0x01u;
            """ + FIELD_GLSL + """
            layout(push_constant) uniform Params {
                mat4 projectionInverse; // pack's gbufferProjectionInverse
                mat4 viewInverse;       // pack's gbufferModelViewInverse
                RainParams rp;
                vec4 screen;            // JitterSampleOffset.xy, 1/width, 1/height (full framebuffer)
                ivec4 region;           // render width, render height, frame, flags (2: GL-style matrix)
            } pc;

            vec3 worldPosAt(ivec2 p, float depth) {
                float ndcZ = (pc.region.w & 2) != 0 ? 1.0 - 2.0 * depth : depth;
                vec2 coord = (vec2(p) + 0.5) * pc.screen.zw - pc.screen.xy * 0.5;
                vec4 v = pc.projectionInverse * vec4(coord * 4.0 - 1.0, ndcZ, 1.0);
                return (pc.viewInverse * vec4(v.xyz / v.w, 1.0)).xyz;
            }

            void main() {
                ivec2 p = ivec2(gl_GlobalInvocationID.xy);
                if (p.x >= pc.region.x || p.y >= pc.region.y) return;
                vec4 prev = imageLoad(outImage, p); // x: god rays, kept
                float depth = texelFetch(depthTex, p, 0).r, solidDepth = texelFetch(solidDepthTex, p, 0).r;
                // (the direction from two points of the pixel's ray: view bobbing moves the eye a few centimetres)
                vec3 nearPoint = worldPosAt(p, 0.5), farPoint = worldPosAt(p, 0.02);
                vec3 dir = normalize(farPoint - nearPoint);
                float tFront = depth > 0.0 ? length(worldPosAt(p, depth)) : 1e9;
                float tSolid = solidDepth > 0.0 ? length(worldPosAt(p, solidDepth)) : 1e9;
                tSolid = max(tSolid, tFront);
                float side;
                vec2 cov = rainAlong(pc.rp, pc.rp.cameraOffset.xyz, dir, 0.3, min(tSolid, pc.rp.cameraOffset.w), tFront, 0.0, 8, side);
                // snow: 9.02 + 0.96 sqrt(distance of the strongest flake in front / 64) (the lit haze pass lights the
                // flake there with the lanterns around; composite5 reads > 9 as snow either way)
                float marker = pc.rp.flags.y != 0 ? 9.02 + 0.96 * sqrt(clamp(max(rainDbgT, 0.0) / 64.0, 0.0, 1.0)) : 7.5 + 0.45 * side;
                if ((pc.region.w & 4) != 0 && cov.x > 0.0 && rainDbgT >= 0.0) {
                    // rtRainDebug: 10.5 red = flake < 1 block in front of the surface behind it, 11.5 yellow 1-3,
                    // 12.5 green > 3, 13.5 blue = no surface within the rain distance (sky)
                    float gap = tSolid - rainDbgT;
                    marker = tSolid >= pc.rp.cameraOffset.w ? 13.5 : gap < 1.0 ? 10.5 : gap < 3.0 ? 11.5 : 12.5;
                }
                imageStore(outImage, p, vec4(prev.x, cov.x, cov.y, marker));
            }
            """;

    /**
     * This frame's rain parameters (RainParams layout) at {@code offset}; false (nothing written) when there is no
     * rain or snow to draw: RT_RAIN off, no rain, a dimension without sky, a biome without precipitation.
     */
    private static double slantX, slantZ;
    /** Column offset that cancels slant changes at the camera's height (reset while there is no rain). */
    private static double driftX, driftZ;
    private static long lastSlantNanos, lastDebugLogNanos;

    static boolean writeParams(ByteBuffer bb, int offset, RtScene scene, Matrix4f projection, int renderH) {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || !level.dimensionType().hasSkyLight() || !packRainOn()) return false;
        float strength = level.getRainLevel(1f);
        if (strength < 0.01f) {
            driftX = driftZ = 0.0; // no rain on screen: the columns may jump
            return false;
        }
        Vec3 cam = mc.gameRenderer.mainCamera().position();
        BlockPos camPos = BlockPos.containing(cam);
        Biome.Precipitation precipitation = level.getBiome(camPos).value().getPrecipitationAt(camPos, level.getSeaLevel());
        if (precipitation == Biome.Precipitation.NONE) return false;
        boolean snow = precipitation == Biome.Precipitation.SNOW;
        float thunder = level.getThunderLevel(1f);
        // world size of one render pixel per block of distance (the quadrant is renderH pixels tall)
        float pixelAngle = 2f / (Math.abs(projection.m11()) * renderH);
        double seconds = (System.nanoTime() - START_NANOS) / 1e9;
        double speed = snow ? 1.4 : 13.0; // blocks per second
        float fall = (float) ((seconds * speed) % 120.0); // 120 = a multiple of every column period (6..12)
        // (per-flake phases are added in the shader; both wrap at 2 pi, where sin / cos repeat)
        float sway = (float) ((seconds * 1.3) % (2 * Math.PI));
        float sway2 = (float) ((seconds * 1.3 * 0.83) % (2 * Math.PI));
        // the shared wind (Wind, the pack's WIND_* options): horizontal blocks per block of fall, eased over about one
        // second (a change of the slant shifts the drop columns sideways in proportion to their height)
        double[] w = Wind.combined(packBool("WIND_WEATHER"), packFloat("WIND_STORM", 2.5f));
        double slant = packFloat("WIND_STRENGTH", 1f) * (snow ? 0.32 : 0.14);
        long nowNanos = System.nanoTime();
        double ease = lastSlantNanos == 0L ? 1.0 : 1.0 - Math.exp(-Math.min((nowNanos - lastSlantNanos) / 1e9, 1.0) / 1.0); // ~1 s: gusts show (drift keeps the columns near the camera still)
        lastSlantNanos = nowNanos;
        double oldX = slantX, oldZ = slantZ;
        slantX += (w[0] * slant - slantX) * ease;
        slantZ += (w[1] * slant - slantZ) * ease;
        // keep the columns at the camera's height still (see rainAlong)
        driftX -= (slantX - oldX) * (cam.y - 64.0);
        driftZ -= (slantZ - oldZ) * (cam.y - 64.0);
        float windX = (float) slantX, windZ = (float) slantZ;
        if (DlssConfig.instance().rtRainDebug && nowNanos - lastDebugLogNanos > 3_000_000_000L) {
            lastDebugLogNanos = nowNanos;
            double mag = Math.hypot(slantX, slantZ);
            RTBridge.LOGGER.info("[RTBridge] Rain debug: {} slant ({}, {}) = {} blocks sideways per block of fall, moving towards {} deg; wind source {}; camera y {}",
                    snow ? "snow" : "rain", String.format("%.3f", slantX), String.format("%.3f", slantZ), String.format("%.3f", mag),
                    Math.round(Math.toDegrees(Math.atan2(slantX, slantZ))), java.util.Arrays.toString(w), String.format("%.1f", cam.y));
        }
        bb.putFloat(offset, (float) (cam.x - scene.originX())).putFloat(offset + 4, (float) (cam.y - scene.originY()))
                .putFloat(offset + 8, (float) (cam.z - scene.originZ())).putFloat(offset + 12, MAX_DISTANCE);
        bb.putInt(offset + 16, scene.originX()).putInt(offset + 20, scene.originY()).putInt(offset + 24, scene.originZ())
                .putFloat(offset + 28, Math.max(0.05f, packFloat("RAIN_STREAK_LENGTH", 0.35f)));
        bb.putFloat(offset + 32, strength).putFloat(offset + 36, fall).putFloat(offset + 40, sway).putFloat(offset + 44, thunder);
        bb.putFloat(offset + 48, windX).putFloat(offset + 52, windZ).putFloat(offset + 56, pixelAngle)
                .putFloat(offset + 60, flakeCount(snow, strength, thunder));
        bb.putInt(offset + 64, 1).putInt(offset + 68, snow ? 1 : 0).putFloat(offset + 72, sway2)
                .putFloat(offset + 76, Math.max(0.1f, packFloat("SNOW_SIZE", 1f)));
        bb.putFloat(offset + 80, (float) driftX).putFloat(offset + 84, (float) driftZ).putFloat(offset + 88, 0f).putFloat(offset + 92, 0f);
        return true;
    }

    /**
     * Flakes / drops per column and period (the shader's wind.w): RAIN_DENSITY x 1.2 x how thick the air is compared with
     * normal snowfall (rain: normal rain) at the default visibilities. Visibility falls as the number of flakes in the air
     * rises (extinction = number x cross-section), so the flakes follow the pack's snow & rain fog (lib/PrecipFog.inc,
     * the same extinction from its SNOW_ / SNOW_STORM_ / RAIN_ / RAIN_STORM_VISIBILITY and PRECIP_FOG_START): a blizzard
     * brings ~4x the flakes of normal snowfall, a light start few.
     */
    private static float flakeCount(boolean snow, float strength, float thunder) {
        float start = packFloat("PRECIP_FOG_START", 24f);
        float visibility = snow
                ? lerp(packFloat("SNOW_VISIBILITY", 400f), packFloat("SNOW_STORM_VISIBILITY", 120f), thunder)
                : lerp(packFloat("RAIN_VISIBILITY", 3000f), packFloat("RAIN_STORM_VISIBILITY", 800f), thunder);
        double sigma = 3.0 / Math.max(fogPath(visibility, start), 1.0);
        double reference = 3.0 / Math.max(fogPath(snow ? 400f : 3000f, 24f), 1.0);
        double thickness = Math.min(sigma / reference, 6.0) * strength;
        return (float) (packFloat("RAIN_DENSITY", 1f) * 1.2 * thickness);
    }

    /** The pack's PrecipFogPath: d - s (1 - exp(-d / s)). */
    private static double fogPath(double d, double s) {
        s = Math.max(s, 0.001);
        return d - s * (1.0 - Math.exp(-d / s));
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private final RayTracing rt;
    private long shaderModule, descriptorSetLayout, pipelineLayout, pipeline, descriptorPool, nearestSampler;
    private boolean warnedStorage, loggedFirst;

    RtRainPass(RayTracing rt) {
        this.rt = rt;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer spirv = compile();
            LongBuffer out = stack.mallocLong(1);
            RayTracing.check(vkCreateShaderModule(rt.vk, VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spirv), null, out), "vkCreateShaderModule");
            shaderModule = out.get(0);
            MemoryUtil.memFree(spirv);

            VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(4, stack);
            bindings.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            bindings.get(1).binding(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            bindings.get(2).binding(2).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            bindings.get(3).binding(3).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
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
            sizes.get(0).type(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(16);
            sizes.get(1).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(32);
            sizes.get(2).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(16);
            RayTracing.check(vkCreateDescriptorPool(rt.vk, VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
                    .flags(VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT).maxSets(16).pPoolSizes(sizes), null, out), "vkCreateDescriptorPool");
            descriptorPool = out.get(0);

            VkSamplerCreateInfo si = VkSamplerCreateInfo.calloc(stack).sType$Default()
                    .magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_NEAREST).mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).maxLod(VK_LOD_CLAMP_NONE);
            RayTracing.check(vkCreateSampler(rt.vk, si, null, out), "vkCreateSampler");
            nearestSampler = out.get(0);
        }
        RTBridge.LOGGER.info("[RTBridge] Ray traced rain ready");
    }

    static ByteBuffer compile() {
        long compiler = shaderc_compiler_initialize();
        long options = shaderc_compile_options_initialize();
        try {
            shaderc_compile_options_set_target_env(options, shaderc_target_env_vulkan, shaderc_env_version_vulkan_1_2);
            shaderc_compile_options_set_target_spirv(options, shaderc_spirv_version_1_5);
            shaderc_compile_options_set_optimization_level(options, shaderc_optimization_level_performance);
            long result = shaderc_compile_into_spv(compiler, SHADER, shaderc_compute_shader, "rtbridge_rt_rain.comp", "main", options);
            try {
                if (shaderc_result_get_compilation_status(result) != shaderc_compilation_status_success)
                    throw new IllegalStateException("rain shader: " + shaderc_result_get_error_message(result));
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
     * @param output     colortex12 as written by composite4 (and the god ray pass)
     * @param depth      main depth (with water and glass)
     * @param solidDepth Iris's copy from before the translucents
     */
    void run(VkCommandBuffer cb, RtScene scene, GpuTextureView output, GpuTexture depth, GpuTexture solidDepth, boolean dlssJitter) {
        if (!scene.hasTlas() || output == null || solidDepth == null) return;
        VulkanGpuTextureView outView = (VulkanGpuTextureView) output;
        VulkanGpuTexture out = (VulkanGpuTexture) outView.texture();
        if ((out.usage() & RenderTarget.USAGE_STORAGE) == 0) {
            if (!warnedStorage) {
                warnedStorage = true;
                RTBridge.LOGGER.warn("[RTBridge] Ray traced rain: colortex12 has no storage usage; no rain");
            }
            return;
        }
        int fullW = out.getWidth(0), fullH = out.getHeight(0);
        int renderW = fullW / 2, renderH = fullH / 2; // SEUS HRR renders into one quadrant
        int frame = SystemTimeUniforms.COUNTER.getAsInt();
        Matrix4f projection = new Matrix4f(CapturedRenderingState.INSTANCE.getGbufferProjection());
        boolean snow;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer params = stack.malloc(PARAMS_BYTES);
            if (!writeParams(params, 0, scene, projection, renderH)) return; // composite5: no rain data
            snow = params.getInt(68) != 0;
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            // composite4's colortex12 write + the god ray pass + depth -> this pass
            RtScene.memoryBarrier(cb, VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
                            | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT,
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

            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(4, stack);
            VkWriteDescriptorSetAccelerationStructureKHR asWrite = VkWriteDescriptorSetAccelerationStructureKHR.calloc(stack).sType$Default()
                    .pAccelerationStructures(stack.longs(scene.tlas()));
            writes.get(0).sType$Default().pNext(asWrite.address()).dstSet(set).dstBinding(0).descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR);
            writes.get(1).sType$Default().dstSet(set).dstBinding(1).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(nearestSampler).imageView(rt.depthView(depth)).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
            writes.get(2).sType$Default().dstSet(set).dstBinding(2).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(nearestSampler).imageView(rt.depthView(solidDepth)).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
            writes.get(3).sType$Default().dstSet(set).dstBinding(3).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(outView.vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
            vkUpdateDescriptorSets(rt.vk, writes, null);

            Matrix4f viewInverse = new Matrix4f(CapturedRenderingState.INSTANCE.getGbufferModelView()).invert();
            Matrix4f projectionInverse = new Matrix4f(projection).invert();
            boolean glStyle = RtShadowPass.isGlStyle(projection);
            float[] jitter = RtShadowPass.jitter(frame, dlssJitter);

            ByteBuffer pc = stack.malloc(PUSH_SIZE);
            projectionInverse.get(0, pc);
            viewInverse.get(64, pc);
            if (!writeParams(pc, 128, scene, projection, renderH)) return;
            pc.putFloat(224, (jitter[0] * 2f - 1f) / fullW).putFloat(228, (jitter[1] * 2f - 1f) / fullH)
                    .putFloat(232, 1f / fullW).putFloat(236, 1f / fullH);
            pc.putInt(240, renderW).putInt(244, renderH).putInt(248, frame)
                    .putInt(252, (glStyle ? 2 : 0) | (DlssConfig.instance().rtRainDebug ? 4 : 0));

            vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
            vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0, stack.longs(set), null);
            vkCmdPushConstants(cb, pipelineLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
            vkCmdDispatch(cb, (renderW + 7) / 8, (renderH + 7) / 8, 1);

            // rain write -> composite5 samples it
            RtScene.memoryBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                    VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
        }
        if (!loggedFirst) {
            loggedFirst = true;
            RTBridge.LOGGER.info("[RTBridge] Ray traced rain: first frame ({}x{}, {})", renderW, renderH, snow ? "snow" : "rain");
        }
    }

    /** The pack's RT_RAIN toggle (Iris option values; off when unreadable). */
    private static boolean packRainOn() {
        return packBool("RT_RAIN");
    }

    /** The pack's RAIN_REFLECTIONS toggle: rain along the reflection rays too (off by default). */
    static boolean reflectionsOn() {
        return packBool("RT_RAIN") && packBool("RAIN_REFLECTIONS");
    }

    static boolean packBool(String name) {
        try {
            return net.irisshaders.iris.Iris.getCurrentPack()
                    .map(pack -> {
                        var values = pack.getShaderPackOptions().getOptionValues();
                        // (an option Iris does not know: off; getBooleanValueOrDefault would say true, with a warning
                        // in the log every call)
                        return values.getOptionSet().isBooleanOption(name) && values.getBooleanValueOrDefault(name);
                    }).orElse(false);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static float packFloat(String name, float fallback) {
        try {
            return net.irisshaders.iris.Iris.getCurrentPack()
                    .map(pack -> Float.parseFloat(pack.getShaderPackOptions().getOptionValues().getStringValueOrDefault(name).trim()))
                    .orElse(fallback);
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    void destroy() {
        vkDestroySampler(rt.vk, nearestSampler, null);
        vkDestroyDescriptorPool(rt.vk, descriptorPool, null);
        vkDestroyPipeline(rt.vk, pipeline, null);
        vkDestroyPipelineLayout(rt.vk, pipelineLayout, null);
        vkDestroyDescriptorSetLayout(rt.vk, descriptorSetLayout, null);
        vkDestroyShaderModule(rt.vk, shaderModule, null);
    }
}
