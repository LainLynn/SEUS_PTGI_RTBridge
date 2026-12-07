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
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.List;

import static org.lwjgl.util.shaderc.Shaderc.*;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Stage 3a: the pack's diffuse path tracing ray on the RT cores. The patched pack's "deferred" pass (RT_GI) no longer
 * walks its voxel grid; for every GI pixel (the top-left quadrant of the HRR layout) it writes the ray direction into
 * colortex12 (w = 1) and the ray start offset from the surface into colortex13. This pass traces that ray against the
 * terrain, picks up the glow of the small light sources it passes (torches, lanterns: light boxes) and traces a sun
 * shadow ray from the hit. It writes the hit back for the pack's "deferred1" pass, which lights it like a voxel hit:
 *
 *   colortex12 = (hit distance or -1 for sky, sun at the hit (0: shadowed, else 1 + its stained glass colour, see the pack's RtSunColor), voxel material code, normal.x + 4)   [w > 2: "RT data"]
 *   colortex13 = (floor(u * 64), fract(u * 64), floor(v * 64), fract(v * 64))   block atlas coordinate, full precision
 *   colortex14 = (albedo multiplier: pack tint x glass crossed; for sky: glass crossed, normal.y)
 *   colortex15 = (summed light-source glow rgb, normal.z)
 */
final class RtGiPass {
    /** Patched deferred (RT_GI prepass) writes colortex1, 7, 12, 13, 14, 15. */
    static final int[] PASS_OUTPUTS = {1, 7, 12, 13, 14, 15};
    /** Patched composite (RT_REFLECTIONS prepass) writes colortex7, 12, 13, 14, 15. */
    static final int[] REFLECTION_PASS_OUTPUTS = {7, 12, 13, 14, 15};
    /** Patched deferred1 (GI shading + RT_LIGHT_CACHE requests) writes colortex7, 1, 12, 13, 14, 15. */
    static final int[] CACHE_PASS_OUTPUTS = {7, 1, 12, 13, 14, 15};
    static final int MODE_GI = 0, MODE_REFLECTIONS = 1, MODE_LIGHT_CACHE = 2;
    private static final String[] MODE_NAMES = {"GI", "reflections", "light cache"};
    private static final int PUSH_SIZE = 256;
    /** Longest GI ray (the pack's voxel walk is 120 steps) / reflection ray. */
    private static final float MAX_DISTANCE = 128f, MAX_REFLECTION_DISTANCE = 256f;
    /** The pack's default TORCHLIGHT_COLOR_TEMPERATURE (torch / lantern light box colour). */
    private static final int TORCH_KELVIN = 3000;

    // (in pieces: one Java string constant holds at most 64 KiB)
    private static final String SHADER = String.join("", """
            #version 460
            #extension GL_EXT_ray_query : require
            #extension GL_EXT_buffer_reference : require
            #extension GL_EXT_buffer_reference_uvec2 : require
            #extension GL_EXT_nonuniform_qualifier : require
            #define RT_ENTITY_TEXTURES
            """ + "#define MAX_ENTITY_TEXTURES " + EntityCapture.MAX_TEXTURES + "\n" + """
            #ifdef POSITION_FETCH
            #extension GL_EXT_ray_tracing_position_fetch : require
            #endif
            layout(local_size_x = 8, local_size_y = 8) in;
            layout(set = 0, binding = 0) uniform accelerationStructureEXT tlas;
            layout(set = 0, binding = 1) uniform sampler2D depthTex;
            layout(set = 0, binding = 2, rgba16f) uniform image2D img12; // in: direction, request; out: hit
            layout(set = 0, binding = 3, rgba16f) uniform image2D img13; // in: start offset; out: atlas coordinate
            layout(set = 0, binding = 4, rgba16f) uniform image2D img14; // GI in: geometric normal (w = 1); out: tint
            layout(set = 0, binding = 5, rgba16f) uniform image2D img15; // GI in: POM hit atlas coordinate (split); out: glow
            layout(set = 0, binding = 6) uniform sampler2D blockAtlas;
            layout(set = 0, binding = 7) uniform sampler2D entityTextures[MAX_ENTITY_TEXTURES]; // unused slots: block atlas
            // The first-person hand: pixels where the depth with the hand differs from Iris's copy taken before it
            layout(set = 0, binding = 8) uniform sampler2D handDepth;
            layout(set = 0, binding = 9) uniform sampler2D noHandDepth;
            // The resource pack's normal / height atlas (Iris PBR, height in alpha; flag 256: there is one)
            layout(set = 0, binding = 10) uniform sampler2D normalAtlas;
            layout(push_constant) uniform Params {
                mat4 projectionInverse; // pack's gbufferProjectionInverse
                mat4 viewInverse;       // pack's gbufferModelViewInverse
                vec4 cameraOffset;      // camera position - TLAS origin block; w = max ray length
                vec4 light;             // world direction to the sun/moon; w = tan(angular radius)
                vec4 screen;            // JitterSampleOffset.xy, 1/width, 1/height (full framebuffer)
                ivec4 region;           // traced width, height, frame, flags (2: GL-style matrix, 4: reflections, 8: light cache)
                uvec2 sectionTable;
                uvec2 sectionGrid;      // int per section around the TLAS origin: section table slot or -1
                ivec2 gridRadius;       // sections: horizontal, vertical
                float torchScale;       // direct light from light boxes (GI, flag 16): brightness factor
                float torchBounce;      // light cache rays (flag 16): factor on the light box glow they pick up; reflections: glow scale of the direct light at hits
                float emitterScale;     // direct light from light-emitting blocks (GI, flag 32), in light box glow units
                float emitterBounce;    // light cache rays (flag 32): factor on a light-emitting block's light, glow units
                uvec2 heldLights;       // HeldLights records (GI, flag 64)
                uint heldCount;
                float heldScale;        // brightness factor on them
                float pomDepth;         // the pack's PARALLAX_DEPTH * 0.2 (POM self-shadowing of the direct light)
                float lavaScale;        // rtLavaLight: extra factor on lava's direct light (pack block ids 10, 11)
            } pc;

            """ + RtGlsl.SCENE + RtRainPass.FIELD_GLSL + """
            // reflections: this frame's rain (RtRainPass.writeParams; flags.x = 0: none), drawn along the reflected rays
            layout(set = 0, binding = 11, std140) uniform RainBlock { RainParams rainP; };
            layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer SectionGrid { int slots[]; };
            // per held light 16 uints: position (floats), kind | material << 8, block id, texture min, max, middle,
            // holder box min, max (floats), 2 unused
            layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer HeldData { uint data[]; };

            // Does this light cache cell (TLAS-space block) touch any face? Only those cells are ever looked up.
            bool nearSurface(ivec3 b) {
                ivec3 g = (b >> 4) + ivec3(pc.gridRadius.x, pc.gridRadius.y, pc.gridRadius.x);
                int dim = 2 * pc.gridRadius.x + 1;
                if (any(lessThan(g, ivec3(0))) || g.x >= dim || g.z >= dim || g.y > 2 * pc.gridRadius.y) return false;
                int slot = SectionGrid(pc.sectionGrid).slots[(g.y * dim + g.z) * dim + g.x];
                if (slot < 0) return false;
                ivec3 l = b & 15;
                uint bit = uint(l.x + l.z * 16 + l.y * 256);
                return ((Occupancy(sectionEntry(uint(slot)).occupancy).bits[bit >> 5] >> (bit & 31u)) & 1u) != 0u;
            }

            vec3 worldPosAt(ivec2 p, float depth) {
                float ndcZ = (pc.region.w & 2) != 0 ? 1.0 - 2.0 * depth : depth;
                vec2 coord = (vec2(p) + 0.5) * pc.screen.zw - pc.screen.xy * 0.5;
                vec4 v = pc.projectionInverse * vec4(coord * 4.0 - 1.0, ndcZ, 1.0);
                return (pc.viewInverse * vec4(v.xyz / v.w, 1.0)).xyz;
            }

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

            vec3 kelvinToRGB(float k) {
                const vec3 c = vec3(0.02, 0.48, 0.99);
                float x = k - 6500.0;
                float xc = pow(abs(x), 1.1) * sign(x);
                return exp(xc * (0.00045 * c - 0.00017)) * 0.5;
            }

            // The pack's voxel colour of a small light source (shadow.fsh), from its block id.
            vec3 glowColor(int id, vec2 midTexcoord, vec3 tint) {
                vec3 f = textureLod(blockAtlas, midTexcoord, 0.0).rgb * tint;
                f *= sqrt(3.0) / max(length(tint), 1e-3);
                f = pow(max(f, vec3(0.0)), vec3(2.2));
                float m = float(id);
                if (abs(m - 50.0) < 0.1) f = kelvinToRGB(TORCH_KELVIN) * 0.5;
                else if (abs(m - 51.0) < 0.1) f = vec3(1.0, 0.35, 0.025);
                else if (abs(m - 52.5) < 1.0) f = vec3(0.1, 0.9, 1.0) * (0.2 + (m - 52.0) * 0.8);
                else if (abs(m - 74.0) < 0.1) f = vec3(1.0, 0.02, 0.01) * 0.3;
                else if (abs(m - 76.0) < 0.1) f = vec3(1.0, 0.02, 0.01) * 0.2;
                else if (abs(m - 92.0) < 0.1) f = vec3(0.4, 0.0, 1.0);
                else if (abs(m - 93.0) < 0.1) f = vec3(0.5, 0.9, 0.5) * 0.5;
                else if (abs(m - 117.0) < 0.1) f = vec3(1.0, 0.3, 0.0) * 0.1;
                else if (abs(m - 138.0) < 0.1) f = vec3(0.4, 1.0, 1.0) * 0.3;
                else if (abs(m - 148.5) < 2.0) f = vec3(0.5, 0.3, 0.7) * 0.2 * (m - 146.0);
                else if (abs(m - 182.5) < 2.0) { float i = (m - 181.0) / 10.0; f = vec3(0.4 + i, i, 1.0) * 0.3 * pow(2.0, i * 10.0); }
                else if (abs(m - 186.5) < 2.0) f = kelvinToRGB(TORCH_KELVIN) * ((m - 184.5) / 3.0) * 0.4;
                else if (abs(m - 190.5) < 2.0) f = vec3(0.8, 1.0, 0.8) * 0.14 * (m - 188.5);
                else if (abs(m - 197.0) < 0.1) f = vec3(0.007, 0.0044, 0.0012);
                else if (abs(m - 198.0) < 0.1) f = vec3(0.2);
                else if (abs(m - 199.0) < 0.1) f = vec3(0.3, 0.09, 0.003) * 0.5;
                else if (abs(m - 213.0) < 0.1) f = vec3(1.0, 0.2, 0.0) * 0.2;
                return normalize(f + 1e-5) * min(length(f), 0.95);
            }

            // Entry distance of an object-space ray into a light box (-1: missed).
            float boxEntry(vec3 o, vec3 d, vec3 lo, vec3 hi) {
                vec3 inv = 1.0 / d;
                vec3 t0 = (lo - o) * inv, t1 = (hi - o) * inv;
                vec3 tmin = min(t0, t1), tmax = max(t0, t1);
                float enter = max(max(tmin.x, tmin.y), tmin.z), exit = min(min(tmax.x, tmax.y), tmax.z);
                return exit >= max(enter, 0.0) ? max(enter, 0.0) : -1.0;
            }

            const int MAX_GLOW = 4, MAX_TINT = 6;


            // Direct light from the small light sources (torches, lanterns, candles: the light boxes). The pack only
            // gets their light when a GI ray happens to hit one (rare: noisy, and shadows come out as soft blobs);
            // here every GI pixel picks one light box nearby (chance by its unshadowed contribution) and traces a
            // shadow ray to it. Light boxes handled here no longer count when the GI ray hits them.
            // At rtTorchLight=1 the same brightness as the pack's GI rays hitting a box (uniform over the hemisphere:
            // glow * solid angle / 2pi on average). The pack's torch light is mostly light-cache light (the boxes'
            // glow reaching the neighbouring blocks, bounced): with this on, rtTorchLight makes the direct light the
            // main part and rtTorchBounce turns the glow the light cache rays pick up down to match.
            const float TORCH_RANGE = 24.0;          // blocks, within the 3x3x3 sections around the surface
            const float HELD_RANGE = 32.0;           // held lights: nothing takes over past it

            // Smooth end of a light's range ((1 - (d / range)^4)^2): no hard edge where the direct light stops. The
            // part faded out goes back to the GI rays hitting the light (torchFade / the emitter hits), so the sum
            // stays the same; only held lights fade to nothing.
            float rangeFade(float dist2, float range) {
                float x = dist2 / (range * range);
                float w = clamp(1.0 - x * x, 0.0, 1.0);
                return w * w;
            }
            const uint TORCH_MAX_PER_SECTION = 48u;
            const uint TORCH_CANDIDATES = 8u;        // light boxes looked at per section, per pick

            bool sectionSlot(ivec3 s, out int slot) {
                ivec3 g = s + ivec3(pc.gridRadius.x, pc.gridRadius.y, pc.gridRadius.x);
                int dim = 2 * pc.gridRadius.x + 1;
                slot = -1;
                if (any(lessThan(g, ivec3(0))) || g.x >= dim || g.z >= dim || g.y > 2 * pc.gridRadius.y) return false;
                slot = SectionGrid(pc.sectionGrid).slots[(g.y * dim + g.z) * dim + g.x];
                return slot >= 0;
            }

            // A light box's unshadowed share of a surface point's GI (glow colour aside).
            float torchWeight(vec3 d, float dist2, vec3 n) {
                float dist = sqrt(dist2);
                float above = clamp(0.5 + dot(n, d), 0.0, 1.0); // the box straddles the horizon within ~1 block
                if (above <= 0.0) return 0.0;
                float projected = (abs(d.x) + abs(d.y) + abs(d.z)) / max(dist, 1e-3); // unit cube: three faces
                float omega = min(projected / max(dist2, 0.25), 6.2831853);
                return omega / 6.2831853 * above;
            }

            // A lightning bolt segment (Lightning, held record kind 2): a line light a -> b (TLAS space; b in 8..10), colour in
            // 4..6, strength per block in 7. Irradiance from a line: strength x the angle it spans (2 atan(L / 2d)) / d,
            // with the cosine at its nearest point (a little past the horizon: a long segment is not all at that point).
            float boltWeight(HeldData hd, uint b, vec3 o, vec3 n) {
                vec3 a = uintBitsToFloat(uvec3(hd.data[b], hd.data[b + 1u], hd.data[b + 2u]));
                vec3 ab = uintBitsToFloat(uvec3(hd.data[b + 8u], hd.data[b + 9u], hd.data[b + 10u])) - a;
                float len2 = max(dot(ab, ab), 1e-6);
                vec3 d = a + ab * clamp(dot(o - a, ab) / len2, 0.0, 1.0) - o;
                float dist = max(length(d), 0.5);
                float cosT = clamp((dot(n, d) / dist + 0.1) / 1.1, 0.0, 1.0);
                return uintBitsToFloat(hd.data[b + 7u]) * 2.0 * atan(sqrt(len2) / (2.0 * dist)) / dist * cosT;
            }

            // How much of a light box (TLAS-space centre, index in its section) the direct light handles for this
            // origin (0: none, the GI rays hitting it carry all of it).
            float torchFade(vec3 origin, vec3 centre, int index) {
                ivec3 ds = (ivec3(floor(centre)) >> 4) - (ivec3(floor(origin)) >> 4);
                vec3 d = centre - origin;
                return all(lessThanEqual(abs(ds), ivec3(1))) && uint(index) < TORCH_MAX_PER_SECTION
                        ? rangeFade(dot(d, d), TORCH_RANGE) : 0.0;
            }

            // Light-emitting blocks (RtEmitters): the faces of their box the light leaves through. The pack's light for
            // a GI ray hitting one (deferred_gi): 0.1 x albedo x GI_LIGHT_BLOCK_INTENSITY (31), only the red parts x
            // (2, 0.35, 0.025) (36: lit redstone ore), 0.1 x (2, 0.35, 0.025) from the front (32..35: lit furnaces).
            // Here without the 0.1 x intensity (in pc.emitterScale), averaged over the block's texture.
            const uint EMITTER_MAX_PER_SECTION = 64u;
            const int EMITTER_BUDGET = 48;
            const float EMITTER_RANGE = 24.0; // blocks from the surface to the nearest point of the block / cluster

            vec3 emitterColourOf(uint material, vec2 a, vec2 b, vec3 tint) {
                if (material >= 32u && material <= 35u) return vec3(2.0, 0.35, 0.025);
                float tinted = step(1e-3, abs(tint.r - tint.g) + abs(tint.r - tint.b) + abs(tint.g - tint.b));
                tint = mix(vec3(1.0), pow(tint * (sqrt(3.0) / max(length(tint), 1e-3)), vec3(2.2)), tinted);
                vec3 sum = vec3(0.0);
                for (int j = 0; j < 4; j++) for (int i = 0; i < 4; i++) {
                    vec3 c = pow(max(textureLod(blockAtlas, mix(a, b, (vec2(i, j) + 0.5) * 0.25), 0.0).rgb, vec3(0.0)), vec3(2.2)) * tint;
                    if (material == 36u) c *= vec3(2.0, 0.35, 0.025) * step(1e-5, clamp(c.x - (c.y + c.z) * 0.5 - 0.3, 0.0, 1.0));
                    sum += c;
                }
                return sum / 16.0;
            }

            vec3 emitterColour(EmitterData m, uint base) {
                return emitterColourOf((m.data[base] >> 16) & 0xFFu, unpackTexcoord(m.data[base + 1u]), unpackTexcoord(m.data[base + 2u]),
                        unpackUnorm4x8(m.data[base + 3u]).rgb);
            }

            // Box of an emitter record, TLAS space.
            void emitterBox(EmitterData m, uint base, ivec3 section, out vec3 lo, out vec3 hi) {
                uint b = m.data[base + 4u];
                lo = vec3(section * 16 + ivec3(b & 31u, (b >> 5) & 31u, (b >> 10) & 31u));
                hi = vec3(section * 16 + ivec3((b >> 15) & 31u, (b >> 20) & 31u, (b >> 25) & 31u));
            }

            // One face's unshadowed share of a surface point's GI (radiance aside): solid angle (of a disc of the same
            // area: stays below 2pi up close) / 2pi, times the part above the surface's horizon. 0 for the face the
            // point lies on (a light-emitting block's own surface).
            float faceWeight(vec3 o, vec3 n, vec3 lo, vec3 hi, int face) {
                vec3 an = face < 2 ? vec3(1.0, 0.0, 0.0) : face < 4 ? vec3(0.0, 1.0, 0.0) : vec3(0.0, 0.0, 1.0);
                bool positive = (face & 1) != 0;
                vec3 c = mix((lo + hi) * 0.5, positive ? hi : lo, an);
                float h = dot(o - c, an) * (positive ? 1.0 : -1.0); // o's height in front of the face
                if (h <= 0.0) return 0.0;
                // the face the point lies on: just in front of it, within it, and facing the same way (without the last
                // test, a wall / floor flush with the block's edge lost the face's light in a 0.25 block band next to it)
                vec3 inside = max(step(lo - 0.01, o) * step(o, hi + 0.01), an);
                if (h < 0.25 && inside.x * inside.y * inside.z > 0.5 && abs(dot(n, an)) > 0.7) return 0.0;
                vec3 across = mix(hi - lo, vec3(1.0), an);
                float area = max(across.x * across.y * across.z, 1e-3);
                vec3 d = c - o;
                float dist2 = max(dot(d, d), 1e-4);
                float x = area * (h * inversesqrt(dist2)) / (3.14159265 * dist2);
                float share = 1.0 - inversesqrt(1.0 + x);
                return share * clamp(0.5 + dot(n, d) * inversesqrt(area), 0.0, 1.0);
            }

            // POM self-shadowing (the pack's ParallaxSunShadow, gbuffers_terrain) towards the direct light's sample:
            // from the parallax hit, 12 steps up the height map; raised areas in the way shade the pixel, softly.
            // code: 2 + log2(texture resolution) + 16 * tangent axis + 128 * bitangent axis (0..5: +x -x +y -y +z -z).
            vec3 axisVector(int a) {
                vec3 v = a < 2 ? vec3(1.0, 0.0, 0.0) : a < 4 ? vec3(0.0, 1.0, 0.0) : vec3(0.0, 0.0, 1.0);
                return (a & 1) != 0 ? -v : v;
            }

            // The pack's BilinearHeightSample: four texels around the point, wrapped inside the texture's tile.
            float pomHeight(vec2 tile, vec2 local, vec2 tiles, float texel, vec2 atlasSize) {
                vec2 cb = tile + fract(local);
                vec2 fpc = fract(cb / tiles * atlasSize + 0.5);
                #define POM_TAP(o) textureLod(normalAtlas, (floor(cb) + fract(cb + (o))) / tiles, 0.0).a
                vec4 sh = vec4(POM_TAP(vec2(-texel, texel)), POM_TAP(vec2(texel, texel)), POM_TAP(vec2(texel, -texel)), POM_TAP(vec2(-texel, -texel)));
                #undef POM_TAP
                return mix(mix(sh.w, sh.z, fpc.x), mix(sh.x, sh.y, fpc.x), fpc.y);
            }

            float pomShadow(vec2 uv, float height, int code, vec3 L, vec3 n) {
                int c = code - 2;
                float res = exp2(float(c & 15));
                vec3 lightT = vec3(dot(L, axisVector((c >> 4) & 7)), dot(L, axisVector((c >> 7) & 7)), dot(L, n));
                vec2 atlasSize = vec2(textureSize(normalAtlas, 0));
                lightT.xy *= res / atlasSize;
                lightT = normalize(lightT);
                if (lightT.z < 0.02) return 1.0;
                vec2 tiles = atlasSize / res;
                vec2 basic = uv * tiles;
                vec2 tile = floor(basic), local = basic - tile;
                float dz = (1.0 - height) / 12.0;
                vec2 dxy = lightT.xy / lightT.z * pc.pomDepth * dz * tiles;
                float p = height, lit = 1.0, texel = 0.5 / res;
                for (int i = 0; i < 12; i++) {
                    local += dxy;
                    p += dz;
                    lit = min(lit, 1.0 - clamp((pomHeight(tile, local, tiles, texel, atlasSize) - p - 0.01) * 25.0, 0.0, 1.0));
                }
                return lit;
            }

            // Direct light from the light boxes (torches, lanterns, candles: flag 16) and the light-emitting blocks
            // (flag 32) in the 3x3x3 sections around the surface, and the held lights (flag 64): one of them is picked
            // (chance by its unshadowed contribution x brightness factor: its weight). wSum = the sum of the weights;
            // selTarget = the picked light's weight without the subset scale (its ReSTIR target, see lightTarget).
            // A light is (kind, section, index): 0 light box (index in the section's glow records), 1 light-emitting
            // block (emitter records), 2 held light (index in this frame's held records; section unused).
            void pickLight(vec3 o, vec3 n, inout uint rng, bool torches, bool emitters, bool held,
                           out int selKind, out ivec3 selSection, out uint selIndex, out float wSum, out float selTarget) {
                ivec3 s0 = ivec3(floor(o)) >> 4;
                wSum = 0.0;
                selTarget = 0.0;
                selSection = ivec3(0);
                selIndex = 0u;
                selKind = 0;
                int budget = EMITTER_BUDGET;
                // held light sources (HeldLights): like a light box / block of their kind at the hand
                uint heldCount = held ? min(pc.heldCount, 16u) : 0u;
                for (uint i = 0u; i < heldCount; i++) {
                    HeldData hd = HeldData(pc.heldLights);
                    uint b = i * 16u;
                    vec3 centre = uintBitsToFloat(uvec3(hd.data[b], hd.data[b + 1u], hd.data[b + 2u]));
                    vec3 d = centre - o;
                    float dist2 = dot(d, d);
                    bool bolt = (hd.data[b + 3u] & 0xFFu) == 2u; // a lightning bolt segment: its own range and strength
                    if (!bolt && dist2 > HELD_RANGE * HELD_RANGE) continue;
                    float w = bolt ? boltWeight(hd, b, o, n)
                            : torchWeight(d, dist2, n) * ((hd.data[b + 3u] & 0xFFu) == 1u ? pc.emitterScale : pc.torchScale) * pc.heldScale
                            * rangeFade(dist2, HELD_RANGE);
                    if (!bolt && (hd.data[b + 4u] == 10u || hd.data[b + 4u] == 11u)) w *= pc.lavaScale; // a lava bucket
                    if (w <= 0.0) continue;
                    wSum += w;
                    rng = hash(rng + 0x9e3779b9u);
                    if (float(rng >> 8) * (1.0 / 16777216.0) * wSum < w) {
                        selIndex = i;
                        selKind = 2;
                        selTarget = w;
                    }
                } // emitter records looked at (bounds the cost in the middle of many)
                for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) {
                    ivec3 s = s0 + ivec3(dx, dy, dz);
                    int slot;
                    if (!sectionSlot(s, slot)) continue;
                    SectionEntry e = sectionEntry(uint(slot));
                    // Many light boxes in a section (an amethyst geode: every bud is one): a random subset of
                    // TORCH_CANDIDATES, each weighted up by total / subset. Every box is in the subset with chance
                    // subset / total, so the sum stays right on average (a little more noise, far less work).
                    uint total = torches ? min(e.glowCount, TORCH_MAX_PER_SECTION) : 0u;
                    uint count = min(total, TORCH_CANDIDATES);
                    uint start = 0u, stride = 1u;
                    float subsetScale = 1.0;
                    if (total > count) {
                        rng = hash(rng + 0x7f4a7c15u);
                        start = rng % total;
                        stride = total / count;
                        subsetScale = float(total) / float(count);
                    }
                    GlowData g = GlowData(e.glow);
                    for (uint k = 0u; k < count; k++) {
                        uint i = (start + k * stride) % total;
                        uint corner = g.data[i * 4u + 3u];
                        vec3 centre = vec3(s * 16 + ivec3(corner & 63u, (corner >> 6) & 63u, (corner >> 12) & 63u) - 16) + 0.5;
                        vec3 d = centre - o;
                        float dist2 = dot(d, d);
                        if (dist2 > TORCH_RANGE * TORCH_RANGE) continue;
                        float w = torchWeight(d, dist2, n) * pc.torchScale * rangeFade(dist2, TORCH_RANGE) * subsetScale;
                        if (w <= 0.0) continue;
                        wSum += w;
                        rng = hash(rng + 0x9e3779b9u);
                        if (float(rng >> 8) * (1.0 / 16777216.0) * wSum < w) { // [0, 1): the first one is always taken
                            selSection = s;
                            selIndex = i;
                            selKind = 0;
                            selTarget = w / subsetScale;
                        }
                    }
                    count = emitters && budget > 0 ? min(e.emitterCount, EMITTER_MAX_PER_SECTION) : 0u;
                    EmitterData m = EmitterData(e.emitters);
                    for (uint i = 0u; i < count; i++) {
                        uint base = i * 6u;
                        uint faces = m.data[base] >> 24;
                        vec3 lo, hi;
                        emitterBox(m, base, s, lo, hi);
                        vec3 near = clamp(o, lo, hi) - o;
                        if (dot(near, near) > EMITTER_RANGE * EMITTER_RANGE) continue;
                        if (--budget < 0) break;
                        float w = 0.0;
                        for (int f = 0; f < 6; f++) if ((faces & (1u << f)) != 0u) w += faceWeight(o, n, lo, hi, f);
                        w *= pc.emitterScale * rangeFade(dot(near, near), EMITTER_RANGE);
                        uint eid = m.data[base] & 0xFFFFu;
                        if (eid == 10u || eid == 11u) w *= pc.lavaScale; // lava (the estimate is colour x wSum)
                        if (w <= 0.0) continue;
                        wSum += w;
                        rng = hash(rng + 0x9e3779b9u);
                        if (float(rng >> 8) * (1.0 / 16777216.0) * wSum < w) { // [0, 1): the first one is always taken
                            selSection = s;
                            selIndex = i;
                            selKind = 1;
                            selTarget = w;
                        }
                    }
                }
            }

            // A light's colour x what of it reaches o (one shadow ray to a random point on it: blockers, stained glass,
            // POM self-shadowing), without its weight. blocked: nothing of it arrives.
            vec3 shadeLight(int selKind, ivec3 selSection, uint selIndex, vec3 o, vec3 n, uint rng, uint entityMask, vec3 pom, int pomCode,
                            out bool blocked) {
                blocked = true;
                uvec2 selData = uvec2(0u);
                vec3 selCentre = vec3(0.0);
                if (selKind == 2) {
                    selData = pc.heldLights;
                    HeldData hd = HeldData(selData);
                    uint b = selIndex * 16u;
                    selCentre = uintBitsToFloat(uvec3(hd.data[b], hd.data[b + 1u], hd.data[b + 2u]));
                } else {
                    int slot;
                    if (!sectionSlot(selSection, slot)) return vec3(0.0);
                    SectionEntry e = sectionEntry(uint(slot));
                    if (selKind == 0) {
                        selData = e.glow;
                        uint corner = GlowData(e.glow).data[selIndex * 4u + 3u];
                        selCentre = vec3(selSection * 16 + ivec3(corner & 63u, (corner >> 6) & 63u, (corner >> 12) & 63u) - 16) + 0.5;
                    } else {
                        selData = e.emitters;
                    }
                }
                vec3 colour, target;
                float tEnd;
                vec3 passLo = vec3(1e30), passHi = vec3(-1e30); // shadow rays pass hits in here (a held light's holder)
                vec3 r3 = vec3(float(hash(rng + 1u)), float(hash(rng + 2u)), float(hash(rng + 3u))) / 4294967296.0;
                if (selKind == 2) {
                    HeldData hd = HeldData(selData);
                    uint b = selIndex * 16u;
                    uint kind = hd.data[b + 3u] & 0xFFu;
                    if (kind == 2u) { // a lightning bolt segment: towards a point along it, nothing to pass
                        vec3 e = uintBitsToFloat(uvec3(hd.data[b + 8u], hd.data[b + 9u], hd.data[b + 10u]));
                        colour = uintBitsToFloat(uvec3(hd.data[b + 4u], hd.data[b + 5u], hd.data[b + 6u]));
                        target = mix(selCentre, e, r3.x);
                        tEnd = length(target - o) - 0.05;
                    } else {
                    colour = kind == 1u
                            ? emitterColourOf((hd.data[b + 3u] >> 8) & 0xFFu, unpackTexcoord(hd.data[b + 5u]), unpackTexcoord(hd.data[b + 6u]), vec3(1.0))
                            : glowColor(int(hd.data[b + 4u]), unpackTexcoord(hd.data[b + 7u]), vec3(1.0));
                    target = selCentre + (r3 - 0.5) * 0.15;
                    tEnd = length(target - o) - 0.05;
                    passLo = uintBitsToFloat(uvec3(hd.data[b + 8u], hd.data[b + 9u], hd.data[b + 10u]));
                    passHi = uintBitsToFloat(uvec3(hd.data[b + 11u], hd.data[b + 12u], hd.data[b + 13u]));
                    }
                } else if (selKind == 1) {
                    EmitterData m = EmitterData(selData);
                    uint base = selIndex * 6u;
                    uint faces = m.data[base] >> 24;
                    vec3 lo, hi;
                    emitterBox(m, base, selSection, lo, hi);
                    // a face (chance by its share), then a point on it
                    float fSum = 0.0;
                    for (int f = 0; f < 6; f++) if ((faces & (1u << f)) != 0u) fSum += faceWeight(o, n, lo, hi, f);
                    if (fSum <= 0.0) return vec3(0.0);
                    float pick = r3.z * fSum;
                    int face = -1;
                    for (int f = 0; f < 6; f++) {
                        if ((faces & (1u << f)) == 0u) continue;
                        float fw = faceWeight(o, n, lo, hi, f);
                        if (fw <= 0.0) continue;
                        face = f;
                        if (pick < fw) break;
                        pick -= fw;
                    }
                    if (face < 0) return vec3(0.0);
                    vec3 an = face < 2 ? vec3(1.0, 0.0, 0.0) : face < 4 ? vec3(0.0, 1.0, 0.0) : vec3(0.0, 0.0, 1.0);
                    vec3 across = face < 2 ? vec3(0.0, r3.x, r3.y) : face < 4 ? vec3(r3.x, 0.0, r3.y) : vec3(r3.x, r3.y, 0.0);
                    target = mix(mix(lo, hi, 0.02 + 0.96 * across), (face & 1) != 0 ? hi : lo, an);
                    colour = emitterColour(m, base);
                    tEnd = length(target - o) - 0.02; // up to just in front of the face
                } else {
                    GlowData g = GlowData(selData);
                    uint base = selIndex * 4u;
                    colour = glowColor(int(g.data[base]), unpackTexcoord(g.data[base + 1u]), unpackUnorm4x8(g.data[base + 2u]).rgb);
                    // towards the flame: a small spot around the box centre (soft, but not block-sized, shadow edges)
                    target = selCentre + (r3 - 0.5) * 0.25;
                    vec3 L0 = normalize(target - o);
                    tEnd = boxEntry(o, L0, selCentre - 0.5, selCentre + 0.5);
                    if (tEnd < 0.0) tEnd = length(target - o);
                }
                vec3 toLight = target - o;
                vec3 L = toLight / max(length(toLight), 1e-4);
                // parallax-mapped surface: its own raised areas towards the light
                float pomLit = pomCode >= 2 ? pomShadow(pom.xy, pom.z, pomCode, L, n) : 1.0;
                if (pomLit <= 0.0) return vec3(0.0);
                colour *= pomLit;
                if (tEnd <= 1e-3) { blocked = false; return colour; } // inside the light's own block
                vec3 through = vec3(1.0);
                rayQueryEXT sq;
                rayQueryInitializeEXT(sq, tlas, gl_RayFlagsTerminateOnFirstHitEXT, MASK_TRIANGLES | entityMask, o, 0.0, L, tEnd);
                while (rayQueryProceedEXT(sq)) {
                    if (rayQueryGetIntersectionTypeEXT(sq, false) != gl_RayQueryCandidateIntersectionTriangleEXT) continue;
                    vec3 hp = o + L * rayQueryGetIntersectionTEXT(sq, false);
                    if (all(greaterThanEqual(hp, passLo)) && all(lessThanEqual(hp, passHi))) continue;
                    vec3 tint;
                    int kind = candidateKind(rayQueryGetIntersectionInstanceCustomIndexEXT(sq, false), rayQueryGetIntersectionGeometryIndexEXT(sq, false),
                            rayQueryGetIntersectionPrimitiveIndexEXT(sq, false), rayQueryGetIntersectionBarycentricsEXT(sq, false), RAY_GI, tint);
                    if (kind == CANDIDATE_HIT) rayQueryConfirmIntersectionEXT(sq);
                    else if (kind == CANDIDATE_TINT) through *= tint;
                }
                if (rayQueryGetIntersectionTypeEXT(sq, true) != gl_RayQueryCommittedIntersectionNoneEXT) return vec3(0.0);
                blocked = false;
                return colour * through;
            }

            // One sample for all the lights: the picked light's colour x the sum of the weights (the weights carry the
            // brightness factors and the geometry, the pick chance cancels them). Result in light box glow units.
            vec3 directLight(vec3 o, vec3 n, uint seed, uint entityMask, bool torches, bool emitters, bool held, vec3 pom, int pomCode) {
                uint rng = seed;
                int kind;
                ivec3 section;
                uint index;
                float wSum, target;
                pickLight(o, n, rng, torches, emitters, held, kind, section, index, wSum, target);
                if (wSum <= 0.0 || target <= 0.0) return vec3(0.0);
                bool blocked;
                return shadeLight(kind, section, index, o, n, rng, entityMask, pom, pomCode, blocked) * wSum;
            }
            """, """
            // ---- ReSTIR DI (primary GI pixels; on when ru.buffers.zw is set) -----------------------------------------
            // Every pixel keeps the light it picked (a reservoir: the light, its contribution weight W, how many
            // samples M it stands for). Next frame the pixel's fresh pick and its own reservoir (found by
            // reprojection, same surface) compete: each gets a shadow ray, and its target is its unshadowed
            // contribution x (1 if the ray got through, VIS_FLOOR if not) - so a pixel in one light's shadow
            // learns to pick the lights that reach it. The winner lights the pixel with its ray and is kept.
            // Both candidates sit on the same surface, so the balance heuristic is just M_i / sum M: no bias.
            // (Tested offline against 3 neighbours + target-only weights - 19% too dark in shadows and blotchy - and
            // neighbours with visibility rays - white blow-outs; VIS_FLOOR 0.1 keeps soft shadow edges unbiased.)
            // A light is re-read from the live section records every time, so a removed torch drops out at once.
            layout(set = 0, binding = 12, std140) uniform ReuseBlock {
                mat4 prevViewProj;  // last frame's pack projection x modelview (camera-relative position -> clip)
                vec4 camDelta;      // camera position now - last frame (xyz)
                vec4 prevJitter;    // last frame's screen.xy (jitter offset)
                ivec4 originShift;  // last frame's TLAS origin - this frame's (blocks; multiples of 16); w: M cap
                uvec4 buffers;      // reservoirs: last frame's (xy), this frame's (zw); zw = 0: no reuse
                ivec4 cfg;          // x: last frame's reservoirs usable, y: neighbours looked at, z: their radius (pixels)
            } ru;
            struct Reservoir { ivec3 section; uint info; vec3 surface; float W; uint normal; float M; uint pad0; uint pad1; };
            layout(buffer_reference, std430, buffer_reference_align = 16) buffer Reservoirs { Reservoir r[]; };
            const uint RES_VALID = 0x80000000u; // info: valid | index << 8 | kind

            vec2 octEncode(vec3 n) {
                vec3 a = n / (abs(n.x) + abs(n.y) + abs(n.z));
                return a.z >= 0.0 ? a.xy : (1.0 - abs(a.yx)) * vec2(a.x >= 0.0 ? 1.0 : -1.0, a.y >= 0.0 ? 1.0 : -1.0);
            }

            vec3 octDecode(vec2 e) {
                vec3 v = vec3(e, 1.0 - abs(e.x) - abs(e.y));
                if (v.z < 0.0) v.xy = (1.0 - abs(v.yx)) * vec2(v.x >= 0.0 ? 1.0 : -1.0, v.y >= 0.0 ? 1.0 : -1.0);
                return normalize(v);
            }

            // A light's target at a surface: the weight pickLight gives it there (without the subset scale), 0 if the
            // light is gone or out of reach (outside the 3x3x3 sections, past its range, its kind switched off).
            float lightTarget(int kind, ivec3 section, uint index, vec3 o, vec3 n, bool torches, bool emitters, bool held) {
                if (kind == 2) {
                    if (!held || index >= min(pc.heldCount, 16u)) return 0.0;
                    HeldData hd = HeldData(pc.heldLights);
                    uint b = index * 16u;
                    if ((hd.data[b + 3u] & 0xFFu) == 2u) return max(boltWeight(hd, b, o, n), 0.0);
                    vec3 d = uintBitsToFloat(uvec3(hd.data[b], hd.data[b + 1u], hd.data[b + 2u])) - o;
                    float dist2 = dot(d, d);
                    if (dist2 > HELD_RANGE * HELD_RANGE) return 0.0;
                    float w = torchWeight(d, dist2, n) * ((hd.data[b + 3u] & 0xFFu) == 1u ? pc.emitterScale : pc.torchScale) * pc.heldScale
                            * rangeFade(dist2, HELD_RANGE);
                    if (hd.data[b + 4u] == 10u || hd.data[b + 4u] == 11u) w *= pc.lavaScale;
                    return max(w, 0.0);
                }
                if (any(greaterThan(abs(section - (ivec3(floor(o)) >> 4)), ivec3(1)))) return 0.0;
                int slot;
                if (!sectionSlot(section, slot)) return 0.0;
                SectionEntry e = sectionEntry(uint(slot));
                if (kind == 0) {
                    if (!torches || index >= min(e.glowCount, TORCH_MAX_PER_SECTION)) return 0.0;
                    uint corner = GlowData(e.glow).data[index * 4u + 3u];
                    vec3 centre = vec3(section * 16 + ivec3(corner & 63u, (corner >> 6) & 63u, (corner >> 12) & 63u) - 16) + 0.5;
                    vec3 d = centre - o;
                    float dist2 = dot(d, d);
                    if (dist2 > TORCH_RANGE * TORCH_RANGE) return 0.0;
                    return max(torchWeight(d, dist2, n) * pc.torchScale * rangeFade(dist2, TORCH_RANGE), 0.0);
                }
                if (!emitters || index >= min(e.emitterCount, EMITTER_MAX_PER_SECTION)) return 0.0;
                EmitterData m = EmitterData(e.emitters);
                uint base = index * 6u;
                uint faces = m.data[base] >> 24;
                vec3 lo, hi;
                emitterBox(m, base, section, lo, hi);
                vec3 near = clamp(o, lo, hi) - o;
                if (dot(near, near) > EMITTER_RANGE * EMITTER_RANGE) return 0.0;
                float w = 0.0;
                for (int f = 0; f < 6; f++) if ((faces & (1u << f)) != 0u) w += faceWeight(o, n, lo, hi, f);
                w *= pc.emitterScale * rangeFade(dot(near, near), EMITTER_RANGE);
                uint eid = m.data[base] & 0xFFFFu;
                if (eid == 10u || eid == 11u) w *= pc.lavaScale;
                return max(w, 0.0);
            }

            bool reuseOn() {
                return ru.buffers.zw != uvec2(0u);
            }

            void clearReservoir(uint idx) {
                if (reuseOn()) Reservoirs(ru.buffers.zw).r[idx].info = 0u;
            }

            const float VIS_FLOOR = 0.1;

            // The direct light of a primary GI pixel with reuse (idx: its reservoir; w: its camera-relative surface
            // position, for the reprojection).
            vec3 directLightReuse(uint idx, vec3 w, vec3 o, vec3 n, uint seed, uint entityMask, bool torches, bool emitters, bool held,
                                  vec3 pom, int pomCode) {
                uint rng = seed;
                // candidate 0: the pixel's own fresh pick (M = 1, W = wSum / its unshadowed weight)
                int k0;
                ivec3 s0;
                uint i0;
                float wSum0, p0;
                pickLight(o, n, rng, torches, emitters, held, k0, s0, i0, wSum0, p0);
                bool has0 = wSum0 > 0.0 && p0 > 0.0;
                float W0 = has0 ? wSum0 / p0 : 0.0;
                // candidate 1: last frame's reservoir of this surface
                bool has1 = false;
                int k1 = 0;
                ivec3 s1 = ivec3(0);
                uint i1 = 0u;
                float W1 = 0.0, M1 = 0.0, p1 = 0.0, mCap = float(ru.originShift.w);
                if (ru.cfg.x != 0) {
                    vec4 clip = ru.prevViewProj * vec4(w + ru.camDelta.xyz, 1.0);
                    if (clip.w > 1e-4) {
                        // last frame's pixel (the inverse of worldPosAt with last frame's jitter; integers = pixel centres)
                        vec2 coord = (clip.xy / clip.w + 1.0) * 0.25;
                        ivec2 pp = ivec2(floor((coord + ru.prevJitter.xy * 0.5) / pc.screen.zw - 0.5 + 0.5));
                        if (all(greaterThanEqual(pp, ivec2(0))) && all(lessThan(pp, pc.region.xy))) {
                            Reservoir r = Reservoirs(ru.buffers.xy).r[uint(pp.y) * uint(pc.region.x) + uint(pp.x)];
                            if ((r.info & RES_VALID) != 0u && r.M > 0.0 && r.W > 0.0 && !isinf(r.W)) {
                                vec3 dp = r.surface + vec3(ru.originShift.xyz) - o;
                                vec3 sn = octDecode(unpackSnorm2x16(r.normal));
                                float dist = length(w), reach = 0.25 + dist * 0.02;
                                // the same surface: facing the same way, on the same plane, close by
                                if (dot(sn, n) > 0.9 && abs(dot(dp, n)) < 0.03 + dist * 0.003 && dot(dp, dp) < reach * reach) {
                                    k1 = int(r.info & 3u);
                                    i1 = (r.info >> 8) & 0xFFu;
                                    s1 = r.section + ru.originShift.xyz / 16;
                                    p1 = lightTarget(k1, s1, i1, o, n, torches, emitters, held);
                                    has1 = p1 > 0.0;
                                    W1 = r.W;
                                    M1 = min(r.M, mCap);
                                }
                            }
                        }
                    }
                }
                if (!has0 && !has1) {
                    clearReservoir(idx);
                    return vec3(0.0);
                }
                float mTot = 1.0 + (has1 ? M1 : 0.0);
                // a shadow ray each; target = unshadowed weight x visibility (VIS_FLOOR when blocked)
                bool b0 = true, b1 = true;
                vec3 c0 = vec3(0.0), c1 = vec3(0.0);
                float g0 = 0.0, g1 = 0.0, t0 = 0.0, t1 = 0.0;
                if (has0) {
                    c0 = shadeLight(k0, s0, i0, o, n, rng, entityMask, pom, pomCode, b0);
                    t0 = p0 * (b0 ? VIS_FLOOR : 1.0);
                    g0 = (1.0 / mTot) * t0 * W0;
                }
                if (has1) {
                    c1 = shadeLight(k1, s1, i1, o, n, hash(rng + 0x5bd1e995u), entityMask, pom, pomCode, b1);
                    t1 = p1 * (b1 ? VIS_FLOOR : 1.0);
                    g1 = (M1 / mTot) * t1 * W1;
                }
                float gSum = g0 + g1;
                if (!(gSum > 0.0) || isinf(gSum)) {
                    clearReservoir(idx);
                    return vec3(0.0);
                }
                rng = hash(rng + 0x9e3779b9u);
                bool take1 = float(rng >> 8) * (1.0 / 16777216.0) * gSum < g1;
                int kind = take1 ? k1 : k0;
                ivec3 section = take1 ? s1 : s0;
                uint index = take1 ? i1 : i0;
                float tSel = take1 ? t1 : t0, pSel = take1 ? p1 : p0;
                bool blocked = take1 ? b1 : b0;
                vec3 c = take1 ? c1 : c0;
                float W = gSum / tSel;
                Reservoirs(ru.buffers.zw).r[idx] = Reservoir(section, RES_VALID | (index << 8) | uint(kind), o, W,
                        packSnorm2x16(octEncode(n)), min(mTot, mCap), 0u, 0u);
                // f = colour x unshadowed weight x what arrives (the winner's own ray)
                return blocked ? vec3(0.0) : c * pSel * W;
            }
            """, """
            void main() {
                ivec2 p = ivec2(gl_GlobalInvocationID.xy);
                if (p.x >= pc.region.x || p.y >= pc.region.y) return;
                int mode = (pc.region.w >> 2) & 3; // 0: GI, 1: reflections, 2: light cache
                bool reflection = mode == 1, cache = mode == 2;
                ivec2 q;
                vec3 dir, origin;
                bool hand = false;
                // direct light from the light boxes (GI rays only): the surface's normal (pointing off the surface)
                bool torches = false, emitters = false, held = false;
                vec3 pomHit = vec3(0.0); // POM hit atlas coordinate, height (GI)
                int pomCode = 0;
                vec3 torchNormal = vec3(0.0);
                vec3 surfaceW = vec3(0.0); // camera-relative surface position (GI: the reuse's reprojection)
                uint resIdx = uint(p.y) * uint(pc.region.x) + uint(p.x);
                if (cache) {
                    // The pack's light cache: one cell per pixel over the whole screen (deferred1's request:
                    // w = 1 trace, w = 0.5 not this frame; colortex13 = cell centre, camera-relative).
                    q = p;
                    vec4 request = imageLoad(img12, q);
                    if (abs(request.w - 0.5) < 0.25) { imageStore(img12, q, vec4(-3.0, 0.0, 0.0, 4.0)); return; }
                    if (abs(request.w - 1.0) > 0.25) return;
                    dir = normalize(request.xyz);
                    origin = imageLoad(img13, q).xyz + pc.cameraOffset.xyz; // (camera-relative, from the pack)
                    // -4: inside a block or away from surfaces (the pack fades the cell to 0); -3 above: not this frame
                    if (!nearSurface(ivec3(floor(origin)))) { imageStore(img12, q, vec4(-4.0, 0.0, 0.0, 4.0)); return; }
                } else {
                    // Top-left quarter of the HRR layout (GI and reflections). The pack's quarters start at
                    // floor(size/2)+1 (HalfScreen), so the request for G-buffer pixel p sits one row further up.
                    q = p + ivec2(0, pc.region.y + 1);
                    vec4 request = imageLoad(img12, q);
                    if (request.w < 0.5 || request.w > 1.5) { // no ray asked for: the pack uses its voxel walk
                        if (mode == 0) clearReservoir(resIdx);
                        return;
                    }
                    hand = texelFetch(handDepth, p, 0).r != texelFetch(noHandDepth, p, 0).r;
                    // Distant Horizons' water (reflections): not in the depth buffer; the pack hands over its position
                    // (camera-relative, w = 1) instead of the start offset
                    vec4 start = imageLoad(img13, q);
                    bool absolute = reflection && start.w > 0.5;
                    if (!absolute && texelFetch(depthTex, p, 0).r <= 0.0) {
                        if (mode == 0) clearReservoir(resIdx);
                        return;
                    }

                    dir = normalize(request.xyz);
                    // Start off the surface: the position rebuilt from depth is not exact, and unlike the pack's voxel
                    // walk (which always leaves its first block) a hardware ray can hit the surface it starts on.
                    vec3 w = absolute ? start.xyz : worldPos(p);
                    surfaceW = w;
                    vec3 dx0 = w - worldPos(p - ivec2(1, 0)), dx1 = worldPos(p + ivec2(1, 0)) - w;
                    vec3 dy0 = w - worldPos(p - ivec2(0, 1)), dy1 = worldPos(p + ivec2(0, 1)) - w;
                    vec3 dx = (dot(dx0, dx0) < dot(dx1, dx1) && dot(dx0, dx0) > 1e-12) || dot(dx1, dx1) <= 1e-12 ? dx0 : dx1;
                    vec3 dy = (dot(dy0, dy0) < dot(dy1, dy1) && dot(dy0, dy0) > 1e-12) || dot(dy1, dy1) <= 1e-12 ? dy0 : dy1;
                    vec3 c = cross(dx, dy);
                    vec3 surfaceNormal = dot(c, c) > 1e-20 ? normalize(c) : dir;
                    // GI: the pack hands over the face's geometric normal (the depth-based one follows parallax
                    // mapping's depth steps: lines along the height contours in the direct light)
                    bool faceNormal = false;
                    {
                        vec4 geo = imageLoad(img14, q);
                        if (geo.w > 0.5 && dot(geo.xyz, geo.xyz) > 0.25) {
                            surfaceNormal = normalize(geo.xyz);
                            faceNormal = true;
                        }
                        if (mode == 0 && geo.w > 1.5 && (pc.region.w & 256) != 0) {
                            vec4 split = imageLoad(img15, q);
                            pomHit = vec3(split.x + split.y / 2048.0, split.z + split.w / 2048.0, imageLoad(img13, q).w);
                            pomCode = int(geo.w + 0.5);
                        }
                    }
                    // the side the ray leaves from. The face normal: the side the camera sees - not the ray's side: the
                    // pack aims GI rays around the normal-mapped normal, which can dip below the face, and flipping
                    // towards those put the start (and the direct light's shadow rays) inside the block: light from
                    // behind the wall got through.
                    // The first-person hand: its depth-rebuilt position (squashed depth through the world's view-bobbed
                    // projection) is a point just in front of the eye that the bob moves around - "the side the camera
                    // sees" from it flipped the normal on part of the held item every step, and with it the direct light
                    // (lights behind the flipped normal count for nothing): a shadow across the item. The pixel's view
                    // ray instead, from two points on it (the bob's offset cancels).
                    vec3 toSurface = w;
                    if (hand && !absolute) {
                        vec3 a = worldPosAt(p, 0.9), b = worldPosAt(p, 0.1);
                        toSurface = dot(b, b) > dot(a, a) ? b - a : a - b;
                    }
                    if (faceNormal ? dot(surfaceNormal, toSurface) > 0.0 : dot(surfaceNormal, dir) < 0.0) surfaceNormal = -surfaceNormal;
                    origin = w + (absolute ? vec3(0.0) : start.xyz) + surfaceNormal * (0.01 + length(w) * 0.0006) + pc.cameraOffset.xyz;
                    torches = !reflection && (pc.region.w & 16) != 0;
                    emitters = !reflection && (pc.region.w & 32) != 0;
                    held = !reflection && (pc.region.w & 64) != 0 && pc.heldCount > 0u;
                    torchNormal = surfaceNormal;
                }

                float glowT[MAX_GLOW];
                vec3 glowC[MAX_GLOW];
                int glowN = 0;
                float tintT[MAX_TINT];
                vec3 tintC[MAX_TINT];
                int tintN = 0;
                rayQueryEXT rq;
                // Entities: in GI and reflection rays, not in the light cache (it blends over many frames: moving
                // mobs would leave trails), and not from first-person hand pixels (the hand sits inside the
                // player's own body).
                // rtGiDebug (diagnostics, flag word bits 12+): 1 no entities, 2 no sky at misses, 4 no sun at hits,
                // 8 GI ray hits black, 16 light cache rays find nothing, 32 light cache rays: no sky, 64 light cache
                // rays: hits black, 128 hand pixels magenta
                int dbg = pc.region.w >> 12;
                bool cacheOff = cache && (dbg & 16) != 0;
                if (cache && (dbg & 32) != 0) dbg |= 2;
                uint entityMask = !cache && !hand && (dbg & 1) == 0 ? MASK_ENTITY : 0u;
                // rtGiDebug 256: light cache rays end after 3 blocks (leak hunting: a ray that escapes a sealed room
                // through a seam travels on; one that stays inside a small room hits within a few blocks)
                float rayEnd = cache && (dbg & 256) != 0 ? 3.0 : pc.cameraOffset.w;
                rayQueryInitializeEXT(rq, tlas, gl_RayFlagsNoneEXT, (reflection ? MASK_TRIANGLES : MASK_TRIANGLES | MASK_GLOW) | entityMask,
                        origin, 0.0, dir, rayEnd);
                while (rayQueryProceedEXT(rq)) {
                    uint custom = rayQueryGetIntersectionInstanceCustomIndexEXT(rq, false);
                    if (rayQueryGetIntersectionTypeEXT(rq, false) == gl_RayQueryCandidateIntersectionTriangleEXT) {
                        vec3 tint;
                        int kind = candidateKind(custom, rayQueryGetIntersectionGeometryIndexEXT(rq, false),
                                rayQueryGetIntersectionPrimitiveIndexEXT(rq, false), rayQueryGetIntersectionBarycentricsEXT(rq, false),
                                reflection ? RAY_REFLECTION : RAY_GI, tint);
                        if (kind == CANDIDATE_HIT) rayQueryConfirmIntersectionEXT(rq);
                        else if (kind == CANDIDATE_TINT && tintN < MAX_TINT) {
                            tintT[tintN] = rayQueryGetIntersectionTEXT(rq, false);
                            tintC[tintN] = tint;
                            tintN++;
                        }
                    } else if (!reflection && glowN < MAX_GLOW) { // reflections see the light sources' real geometry instead
                        SectionEntry e = sectionEntry(custom);
                        GlowData g = GlowData(e.glow);
                        uint base = uint(rayQueryGetIntersectionPrimitiveIndexEXT(rq, false)) * 4u;
                        uint corner = g.data[base + 3u];
                        vec3 lo = vec3(ivec3(corner & 63u, (corner >> 6) & 63u, (corner >> 12) & 63u) - 16);
                        vec3 objectOrigin = rayQueryGetIntersectionObjectRayOriginEXT(rq, false);
                        float t = boxEntry(objectOrigin, rayQueryGetIntersectionObjectRayDirectionEXT(rq, false), lo, lo + 1.0);
                        // Like the pack's voxel walk: the first block a ray steps into counts half. A light cache ray
                        // starts in the middle of its cell, which the walk skips; GI / reflection rays start on a
                        // surface, so the light source's block next to it is their first step.
                        bool startsInside = all(greaterThanEqual(objectOrigin, lo)) && all(lessThanEqual(objectOrigin, lo + 1.0));
                        // (light boxes the direct light handles: not again here)
                        float direct = torches ? torchFade(origin, rayQueryGetIntersectionObjectToWorldEXT(rq, false) * vec4(lo + 0.5, 1.0),
                                rayQueryGetIntersectionPrimitiveIndexEXT(rq, false)) : 0.0;
                        if (t >= 0.0 && !(cache && startsInside) && direct < 0.999) {
                            vec3 c = glowColor(int(g.data[base]), unpackTexcoord(g.data[base + 1u]), unpackUnorm4x8(g.data[base + 2u]).rgb) * (1.0 - direct);
                            if (t < 1.0) c *= 0.5;
                            glowT[glowN] = t;
                            glowC[glowN] = c;
                            glowN++;
                        }
                    }
                }

                bool hit = rayQueryGetIntersectionTypeEXT(rq, true) == gl_RayQueryCommittedIntersectionTriangleEXT;
                float hitT = hit ? rayQueryGetIntersectionTEXT(rq, true) : 1e30;
                // glass the ray crossed before a distance
                #define TRANSMITTANCE(dist, out_) { out_ = vec3(1.0); for (int k = 0; k < tintN; k++) if (tintT[k] < (dist)) out_ *= tintC[k]; }
                vec3 glow = vec3(0.0);
                for (int i = 0; i < glowN; i++) if (glowT[i] < hitT) {
                    vec3 through;
                    TRANSMITTANCE(glowT[i], through);
                    glow += glowC[i] * through;
                }
                if (cache && (pc.region.w & 16) != 0) glow *= pc.torchBounce;
                bool reuse = mode == 0 && !hand && reuseOn();
                if (torches || emitters || held) {
                    uint torchSeed = hash(uint(p.x) * 2654435761u + hash(uint(p.y) * 40503u + uint(pc.region.z) * 9176u));
                    if (reuse) glow += directLightReuse(resIdx, surfaceW, origin, torchNormal, torchSeed, entityMask, torches, emitters, held, pomHit, pomCode);
                    else glow += directLight(origin, torchNormal, torchSeed, entityMask, torches, emitters, held, pomHit, pomCode);
                }
                if (mode == 0 && (!reuse || !(torches || emitters || held))) clearReservoir(resIdx);
                // rtGiDebug 128: the pixels taken for the first-person hand (their GI turns magenta)
                if ((dbg & 128) != 0 && hand && !cache && !reflection) glow += vec3(30.0, 0.0, 30.0);
                vec3 transmittance;
                TRANSMITTANCE(hitT, transmittance);
                // Reflections: rain between the surface and what it reflects (up to the rain distance, counted from the
                // camera). w of colortex12 = 4 + coverage * 0.49 (rain) or 4.5 + coverage * 0.49 (snow); the hit's
                // normal then moves to 14.w / 15.w (octahedral), see composite_refl.
                float rainW = 4.0;
                if (reflection && rainP.flags.x != 0) {
                    float dist0 = length(origin - rainP.cameraOffset.xyz), side;
                    float tEnd = min(hit ? hitT : 1e9, rainP.cameraOffset.w - dist0);
                    float cov = rainAlong(rainP, origin, dir, 0.02, tEnd, 1e9, dist0, 4, side).x;
                    rainW = (rainP.flags.y != 0 ? 4.5 : 4.0) + 0.49 * clamp(cov, 0.0, 1.0);
                }
                if (!hit) {
                    if ((dbg & 2) != 0 || cacheOff) transmittance = vec3(0.0); // (the pack's sky term is times this)
                    imageStore(img12, q, vec4(-1.0, 0.0, 0.0, reflection ? rainW : 4.0));
                    imageStore(img13, q, vec4(0.0));
                    imageStore(img14, q, vec4(transmittance, 0.0)); // the pack's stainedColor for the sky
                    imageStore(img15, q, vec4(glow, 0.0));
                    return;
                }

                uint custom = rayQueryGetIntersectionInstanceCustomIndexEXT(rq, true);
                int geometry = rayQueryGetIntersectionGeometryIndexEXT(rq, true);
                int primitive = rayQueryGetIntersectionPrimitiveIndexEXT(rq, true);
                vec2 bc = rayQueryGetIntersectionBarycentricsEXT(rq, true);
                SectionEntry e = sectionEntry(custom);
                QuadData qd = QuadData(e.quads);
                uint base = quadBase(e, geometry, primitive);
                uvec3 corners = triangleCorners(primitive);
                vec2 uv = quadTexcoord(qd, base, corners, bc);
                // The pack's tint for voxel colours (normalised, linear) times the glass crossed on the way.
                vec3 tint = quadTint(qd, base, corners, bc);
                float tinted = step(1e-3, abs(tint.r - tint.g) + abs(tint.r - tint.b) + abs(tint.g - tint.b));
                tint = mix(vec3(1.0), pow(tint * (sqrt(3.0) / max(length(tint), 1e-3)), vec3(2.2)), tinted) * transmittance;
                uint materialCode = quadMaterial(qd, base);
                // A reflected torch / lantern / candle: shade it as a light-emitting block (the pack's emissive map
                // where the resource pack has one, block light otherwise) instead of the voxel tracer's glow disc.
                if (reflection && materialCode == MATERIAL_GLOW_SOURCE) materialCode = 31u;
                // An entity: its colour comes from its own texture, handed to the pack directly (colortex13.x = -1
                // tells it to skip the block atlas); the pack shades it as an ordinary block.
                // Distant Horizons' terrain: its vertex colour (no texture), handed over like an entity's
                bool distant = materialCode == 253u;
                bool entity = materialCode == MATERIAL_ENTITY || distant;
                if (entity) {
                    if (distant) {
                        tint = pow(max(quadTint(qd, base, corners, bc), vec3(0.0)), vec3(2.2)) * transmittance;
                    } else {
                        uint tex = (qd.data[base + 8u] >> 8) & 0xFFu;
                        vec3 albedo = tex < uint(MAX_ENTITY_TEXTURES) ? textureLod(entityTextures[nonuniformEXT(tex)], uv, 0.0).rgb : vec3(0.5);
                        tint = pow(max(albedo, vec3(0.0)), vec3(2.2)) * quadTint(qd, base, corners, bc) * transmittance;
                    }
                    materialCode = 30u;
                }
                float material = float(materialCode);

            #ifdef POSITION_FETCH
                vec3 v[3];
                rayQueryGetIntersectionTriangleVertexPositionsEXT(rq, true, v);
                // object space: Physics Mod objects are rotated by their instance transform
                vec3 n = normalize(mat3(rayQueryGetIntersectionObjectToWorldEXT(rq, true)) * cross(v[1] - v[0], v[2] - v[0]));
            #else
                vec3 n = -dir;
            #endif
                if (dot(n, dir) > 0.0) n = -n;

                // A light-emitting block (flag 32). GI rays: within the direct light's 3x3x3 sections its light is
                // already there; 29 tells the pack to shade the hit as an ordinary block (no emissive term, PBR
                // emissive maps included). Light cache rays: its light (the pack's own term) times rtEmissiveBounce
                // goes into the glow, and the pack sees an ordinary block.
                if (!reflection && (pc.region.w & 32) != 0 && materialCode >= 31u && materialCode <= 36u) {
                    if (cache) {
                        vec3 G = pow(max(textureLod(blockAtlas, uv, 0.0).rgb, vec3(0.0)), vec3(2.2)) * tint;
                        vec3 e = 0.1 * G;
                        if (materialCode >= 32u && materialCode <= 35u) {
                            float facing = materialCode == 32u ? -n.z : materialCode == 33u ? n.x : materialCode == 34u ? n.z : -n.x;
                            e = 0.04 * max(facing, 0.0) * vec3(2.0, 0.35, 0.025);
                        }
                        glow += e * pc.emitterBounce;
                        material = 30.0;
                    } else {
                        ivec3 ds = (ivec3(floor(origin + dir * hitT - n * 0.25)) >> 4) - (ivec3(floor(origin)) >> 4);
                        // (the direct light's share fades out towards its range: past it, the hit's own light by chance)
                        float handled = all(lessThanEqual(abs(ds), ivec3(1))) ? rangeFade(hitT * hitT, EMITTER_RANGE) : 0.0;
                        if (float(hash(uint(p.x) * 48271u + hash(uint(p.y) * 69621u + uint(pc.region.z) * 2147u))) / 4294967296.0 < handled)
                            material = 29.0;
                    }
                }

                // Sun / moon visibility at the hit (the pack used its shadow map here).
                float sun = 0.0;
                vec3 L = normalize(pc.light.xyz);
                if ((pc.region.w & 128) == 0 && dot(n, L) > 0.0 && (dbg & 4) == 0) { // (128: no sky in this dimension)
                    uint seed = hash(uint(p.x) * 7919u + hash(uint(p.y) * 104729u + uint(pc.region.z) * 31337u));
                    float r1 = float(hash(seed)) / 4294967296.0, r2 = float(hash(seed + 1u)) / 4294967296.0;
                    vec3 t = normalize(cross(abs(L.y) < 0.99 ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0), L));
                    vec3 b = cross(L, t);
                    float radius = sqrt(r1) * pc.light.w, angle = 6.2831853 * r2;
                    vec3 sunDir = normalize(L + (t * cos(angle) + b * sin(angle)) * radius);
                    rayQueryEXT sq;
                    rayQueryInitializeEXT(sq, tlas, gl_RayFlagsTerminateOnFirstHitEXT, MASK_TRIANGLES | entityMask,
                            origin + dir * hitT + n * 0.01, 0.0, sunDir, 512.0);
                    vec3 sunTint = vec3(1.0); // stained glass the sunlight crossed on its way to the hit
                    while (rayQueryProceedEXT(sq)) {
                        vec3 glass;
                        int kind = candidateKind(rayQueryGetIntersectionInstanceCustomIndexEXT(sq, false), rayQueryGetIntersectionGeometryIndexEXT(sq, false),
                                rayQueryGetIntersectionPrimitiveIndexEXT(sq, false), rayQueryGetIntersectionBarycentricsEXT(sq, false), RAY_SUN, glass);
                        if (kind == CANDIDATE_HIT) rayQueryConfirmIntersectionEXT(sq);
                        else if (kind == CANDIDATE_TINT) sunTint *= glass;
                    }
                    // 0: shadowed; else 1 + the sunlight's colour (sqrt, 4/4/3 bits: exact in the 16-bit float)
                    if (rayQueryGetIntersectionTypeEXT(sq, true) == gl_RayQueryCommittedIntersectionNoneEXT) {
                        vec3 e = round(sqrt(clamp(sunTint, 0.0, 1.0)) * vec3(15.0, 15.0, 7.0));
                        sun = 1.0 + e.r * 128.0 + e.g * 8.0 + e.b;
                    }
                }

                // GI rays: the first bounce of the torch / light-emitting block / held light: their direct light at the
                // hit (one more shadow ray), times the hit's colour - in the units of the direct light on screen, so a
                // lit floor bounces as brightly as it looks. The light cache keeps only rtTorchBounce / rtEmissiveBounce
                // of those lights (the further bounces); held lights never reach it.
                if (!reflection && !cache && (torches || emitters || held)) {
                    vec3 hitAlbedo = entity ? tint : pow(max(textureLod(blockAtlas, uv, 0.0).rgb, vec3(0.0)), vec3(2.2)) * tint;
                    uint bounceSeed = hash(uint(p.x) * 2246822519u + hash(uint(p.y) * 3266489917u + uint(pc.region.z) * 668265263u + 131u));
                    glow += hitAlbedo * directLight(origin + dir * hitT + n * 0.02, n, bounceSeed, entityMask,
                            torches, emitters, held, vec3(0.0), 0);
                }

                // Reflections: the direct light from torches / light-emitting blocks / held lights at the hit as well
                // (the pack lights reflected surfaces with the light cache, which only keeps rtTorchBounce of it:
                // a lit room was nearly black in a window at night). Times the hit's colour, in the reflection's
                // units (pc.torchBounce = the pack's 0.125 x GI_LIGHT_TORCH_INTENSITY for glow).
                if (reflection && (pc.region.w & (16 | 32 | 64)) != 0) {
                    vec3 hitAlbedo = entity ? tint : pow(max(textureLod(blockAtlas, uv, 0.0).rgb, vec3(0.0)), vec3(2.2)) * tint;
                    uint hitSeed = hash(uint(p.x) * 2654435761u + hash(uint(p.y) * 40503u + uint(pc.region.z) * 9176u + 77u));
                    // (512 / 1024: torches / light-emitting blocks already reach the light cache in full, rtTorchBounce /
                    // rtEmissiveBounce = 1: the pack's own lighting of the hit has them; held lights never do)
                    bool rTorches = (pc.region.w & 16) != 0 && (pc.region.w & 512) == 0;
                    bool rEmitters = (pc.region.w & 32) != 0 && (pc.region.w & 1024) == 0;
                    bool rHeld = (pc.region.w & 64) != 0 && pc.heldCount > 0u;
                    if (rTorches || rEmitters || rHeld)
                        glow += hitAlbedo * pc.torchBounce * directLight(origin + dir * hitT + n * 0.02, n, hitSeed, entityMask,
                                rTorches, rEmitters, rHeld, vec3(0.0), 0);
                }

                if (((dbg & 8) != 0 && !cache && !reflection) || cacheOff || (cache && (dbg & 64) != 0)) { tint = vec3(0.0); glow = vec3(0.0); }
                vec2 u64 = uv * 64.0;
                vec3 nOut = n;
                if (reflection) { // octahedral normal in 14.w / 15.w, the rain in 12.w
                    vec3 a = n / (abs(n.x) + abs(n.y) + abs(n.z));
                    vec2 oct = a.z >= 0.0 ? a.xy : (1.0 - abs(a.yx)) * vec2(a.x >= 0.0 ? 1.0 : -1.0, a.y >= 0.0 ? 1.0 : -1.0);
                    nOut = vec3(rainW - 4.0, oct);
                }
                imageStore(img12, q, vec4(hitT, sun, material, nOut.x + 4.0));
                // Reflections: the block's colour from the atlas the game renders with, in the tint (the pack's own
                // atlas binding in the composite passes read far too dark: reflected terrain went near black while
                // Distant Horizons' terrain, coloured here, was fine). colortex13.y + 2 tells the pack (still the
                // atlas coordinate, for the emissive map).
                bool ownAlbedo = reflection && !entity;
                if (ownAlbedo) tint *= pow(max(textureLod(blockAtlas, uv, 0.0).rgb, vec3(0.0)), vec3(2.2));
                imageStore(img13, q, entity ? vec4(-1.0, 0.0, 0.0, 0.0)
                        : vec4(floor(u64.x), fract(u64.x) + (ownAlbedo ? 2.0 : 0.0), floor(u64.y), fract(u64.y)));
                imageStore(img14, q, vec4(tint, nOut.y)); // albedo multiplier (tint x glass)
                imageStore(img15, q, vec4(glow, nOut.z));
            }
            """);

    private final RayTracing rt;
    private final boolean reflection;
    private final int mode;
    private long shaderModule, descriptorSetLayout, pipelineLayout, pipeline, descriptorPool, nearestSampler;
    private long depthImage, depthView;
    private VulkanGpuTexture depthTexture;
    private boolean warnedStorage, loggedFirst;
    int lastRunFrame = Integer.MIN_VALUE / 2;

    RtGiPass(RayTracing rt, int mode) {
        this.rt = rt;
        this.mode = mode;
        this.reflection = mode == MODE_REFLECTIONS;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer spirv = compile(RayTracing.positionFetch);
            LongBuffer out = stack.mallocLong(1);
            RayTracing.check(vkCreateShaderModule(rt.vk, VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spirv), null, out), "vkCreateShaderModule");
            shaderModule = out.get(0);
            MemoryUtil.memFree(spirv);

            int[] types = {VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                    VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                    VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                    VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                    VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER};
            VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(types.length, stack);
            for (int i = 0; i < types.length; i++)
                bindings.get(i).binding(i).descriptorType(types[i]).descriptorCount(i == 7 ? EntityCapture.MAX_TEXTURES : 1)
                        .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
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

            VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(4, stack);
            sizes.get(0).type(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(64);
            sizes.get(1).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(64 * (5 + EntityCapture.MAX_TEXTURES));
            sizes.get(2).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(256);
            sizes.get(3).type(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(128);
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
        RTBridge.LOGGER.info("[RTBridge] Ray traced {} ready (pack's rays on the RT cores, up to {} blocks)", MODE_NAMES[mode],
                (int) (reflection ? MAX_REFLECTION_DISTANCE : MAX_DISTANCE));
    }

    static ByteBuffer compile(boolean positionFetch) {
        long compiler = shaderc_compiler_initialize();
        long options = shaderc_compile_options_initialize();
        try {
            shaderc_compile_options_set_target_env(options, shaderc_target_env_vulkan, shaderc_env_version_vulkan_1_2);
            shaderc_compile_options_set_target_spirv(options, shaderc_spirv_version_1_5);
            shaderc_compile_options_set_optimization_level(options, shaderc_optimization_level_performance);
            shaderc_compile_options_add_macro_definition(options, "TORCH_KELVIN", TORCH_KELVIN + ".0");
            if (positionFetch) shaderc_compile_options_add_macro_definition(options, "POSITION_FETCH", "1");
            // (source from the heap: the String overload copies it onto LWJGL's 64 KiB thread stack, too small for it)
            ByteBuffer source = MemoryUtil.memUTF8(SHADER, false), name = MemoryUtil.memUTF8("rtbridge_rt_gi.comp"), entry = MemoryUtil.memUTF8("main");
            long result;
            try {
                result = shaderc_compile_into_spv(compiler, source, shaderc_compute_shader, name, entry, options);
            } finally {
                MemoryUtil.memFree(source);
                MemoryUtil.memFree(name);
                MemoryUtil.memFree(entry);
            }
            try {
                if (shaderc_result_get_compilation_status(result) != shaderc_compilation_status_success)
                    throw new IllegalStateException("ray traced GI shader: " + shaderc_result_get_error_message(result));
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

    /** @param outputs the prepass's outputs (as written; the shading pass reads them): colortex12-15 are the last four */
    void run(VkCommandBuffer cb, RtScene scene, List<GpuTextureView> outputs, GpuTexture depth, GpuTexture handDepth,
             GpuTexture noHandDepth, boolean dlssJitter) {
        if (!scene.hasTlas()) return; // deferred1 falls back to the pack's voxel walk
        VulkanGpuTextureView[] views = new VulkanGpuTextureView[4];
        int first = outputs.size() - 4;
        for (int i = 0; i < 4; i++) {
            views[i] = (VulkanGpuTextureView) outputs.get(first + i);
            if ((((VulkanGpuTexture) views[i].texture()).usage() & RenderTarget.USAGE_STORAGE) == 0) {
                if (!warnedStorage) {
                    warnedStorage = true;
                    RTBridge.LOGGER.warn("[RTBridge] Ray traced {}: colortex{} has no storage usage; using the pack's voxel tracer", MODE_NAMES[mode], 12 + i);
                }
                return;
            }
        }
        VulkanGpuTexture out = (VulkanGpuTexture) views[0].texture();
        ensureDepthView((VulkanGpuTexture) depth);
        GpuTextureView atlasView = Minecraft.getInstance().getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS).getTextureView();

        int fullW = out.getWidth(0), fullH = out.getHeight(0);
        int renderW = fullW / 2, renderH = fullH / 2; // SEUS HRR: one quadrant per buffer section
        int traceW = mode == MODE_LIGHT_CACHE ? fullW : renderW, traceH = mode == MODE_LIGHT_CACHE ? fullH : renderH;
        int frame = SystemTimeUniforms.COUNTER.getAsInt();
        if (mode == MODE_GI) HashCache.beforeGiShading(rt, cb, frame); // (the pack's GI shading and cache pass follow)

        try (MemoryStack stack = MemoryStack.stackPush()) {
            // prepass colour writes (+ depth) -> this pass
            // (+ Iris's depth copies: no hand / no translucents)
            RtScene.memoryBarrier(cb, VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT,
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

            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(13, stack);
            VkWriteDescriptorSetAccelerationStructureKHR asWrite = VkWriteDescriptorSetAccelerationStructureKHR.calloc(stack).sType$Default()
                    .pAccelerationStructures(stack.longs(scene.tlas()));
            writes.get(0).sType$Default().pNext(asWrite.address()).dstSet(set).dstBinding(0).descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR);
            writes.get(1).sType$Default().dstSet(set).dstBinding(1).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(nearestSampler).imageView(depthView).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
            for (int i = 0; i < 4; i++)
                writes.get(2 + i).sType$Default().dstSet(set).dstBinding(2 + i).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                        .pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(views[i].vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
            writes.get(6).sType$Default().dstSet(set).dstBinding(6).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(nearestSampler)
                            .imageView(((VulkanGpuTextureView) atlasView).vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
            long[] entityViews = scene.entityTextureViews();
            VkDescriptorImageInfo.Buffer entityInfos = VkDescriptorImageInfo.calloc(EntityCapture.MAX_TEXTURES, stack);
            long atlasHandle = ((VulkanGpuTextureView) atlasView).vkImageView();
            for (int i = 0; i < EntityCapture.MAX_TEXTURES; i++)
                entityInfos.get(i).sampler(nearestSampler).imageView(i < entityViews.length && entityViews[i] != 0 ? entityViews[i] : atlasHandle).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
            writes.get(7).sType$Default().dstSet(set).dstBinding(7).descriptorCount(EntityCapture.MAX_TEXTURES)
                    .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(entityInfos);
            // without Iris's copies both are the main depth: no hand pixels
            long handView = handDepth != null && noHandDepth != null ? rt.depthView(handDepth) : depthView;
            long noHandView = handDepth != null && noHandDepth != null ? rt.depthView(noHandDepth) : depthView;
            writes.get(8).sType$Default().dstSet(set).dstBinding(8).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(nearestSampler).imageView(handView).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
            writes.get(9).sType$Default().dstSet(set).dstBinding(9).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(nearestSampler).imageView(noHandView).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
            long normalAtlasView = normalAtlasView();
            writes.get(10).sType$Default().dstSet(set).dstBinding(10).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(nearestSampler)
                            .imageView(normalAtlasView != 0 ? normalAtlasView : atlasHandle).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
            // this frame's rain for the reflection rays (all zero = none; the GPU reads it until the frame is done)
            RayTracing.Buffer rainBuffer = rt.pooledBuffer(RtRainPass.PARAMS_BYTES, VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, true);
            ByteBuffer rainParams = MemoryUtil.memByteBuffer(rainBuffer.mapped(), RtRainPass.PARAMS_BYTES);
            MemoryUtil.memSet(rainParams, 0);
            if (mode == MODE_REFLECTIONS && RtRainPass.reflectionsOn())
                RtRainPass.writeParams(rainParams, 0, scene, new Matrix4f(CapturedRenderingState.INSTANCE.getGbufferProjection()), renderH);
            rt.flush(rainBuffer);
            rt.recycle(rainBuffer);
            writes.get(11).sType$Default().dstSet(set).dstBinding(11).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
                    .pBufferInfo(VkDescriptorBufferInfo.calloc(1, stack).buffer(rainBuffer.handle()).offset(0).range(RtRainPass.PARAMS_BYTES));
            // ReSTIR DI's parameters (filled below; all zero = no reuse, the other modes)
            RayTracing.Buffer reuseBuffer = rt.pooledBuffer(REUSE_BYTES, VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, true);
            ByteBuffer reuseParams = MemoryUtil.memByteBuffer(reuseBuffer.mapped(), REUSE_BYTES);
            MemoryUtil.memSet(reuseParams, 0);
            writes.get(12).sType$Default().dstSet(set).dstBinding(12).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
                    .pBufferInfo(VkDescriptorBufferInfo.calloc(1, stack).buffer(reuseBuffer.handle()).offset(0).range(REUSE_BYTES));
            vkUpdateDescriptorSets(rt.vk, writes, null);

            Matrix4f viewInverse = new Matrix4f(CapturedRenderingState.INSTANCE.getGbufferModelView()).invert();
            Matrix4f projection = new Matrix4f(CapturedRenderingState.INSTANCE.getGbufferProjection());
            Matrix4f projectionInverse = new Matrix4f(projection).invert();
            boolean glStyle = RtShadowPass.isGlStyle(projection);
            Matrix4f shadowInverse = new Matrix4f(ShadowRenderer.MODELVIEW).invert();
            Vector3f light = new Vector3f(shadowInverse.m20(), shadowInverse.m21(), shadowInverse.m22()).normalize();
            Vec3 cam = Minecraft.getInstance().gameRenderer.mainCamera().position();
            float[] jitter = RtShadowPass.jitter(frame, dlssJitter);

            ByteBuffer pc = stack.malloc(PUSH_SIZE);
            projectionInverse.get(0, pc);
            viewInverse.get(64, pc);
            pc.putFloat(128, (float) (cam.x - scene.originX())).putFloat(132, (float) (cam.y - scene.originY()))
                    .putFloat(136, (float) (cam.z - scene.originZ())).putFloat(140, reflection ? reflectionDistance() : MAX_DISTANCE);
            pc.putFloat(144, light.x).putFloat(148, light.y).putFloat(152, light.z)
                    .putFloat(156, (float) Math.tan(Math.toRadians(DlssConfig.instance().rtSunRadius)));
            if (mode == MODE_LIGHT_CACHE) {
                // the pack's FractedCameraPosition (fract of the camera position + 0.5, 1 instead of 0)
                pc.putFloat(160, fixedFract(cam.x)).putFloat(164, fixedFract(cam.y)).putFloat(168, fixedFract(cam.z)).putFloat(172, 0f);
            } else {
                pc.putFloat(160, (jitter[0] * 2f - 1f) / fullW).putFloat(164, (jitter[1] * 2f - 1f) / fullH)
                        .putFloat(168, 1f / fullW).putFloat(172, 1f / fullH);
            }
            // (reflections: the direct light at their hits)
            boolean torches = DlssConfig.instance().rtTorchShadows;
            boolean emitters = DlssConfig.instance().rtEmissiveShadows;
            // (held lights and lightning bolts share the records: a bolt's segments first)
            boolean heldOn = DlssConfig.instance().rtHeldLight > 0f;
            boolean held = (mode == MODE_GI || mode == MODE_REFLECTIONS) && (heldOn || DlssConfig.instance().rtLightning > 0f && Lightning.active());
            pc.putInt(176, traceW).putInt(180, traceH).putInt(184, frame)
                    .putInt(188, (glStyle ? 2 : 0) | (mode << 2) | (torches ? 16 : 0) | (emitters ? 32 : 0) | (held ? 64 : 0)
                    | (RayTracing.skyDimension() ? 0 : 128) | (mode == MODE_GI && normalAtlasView != 0 ? 256 : 0)
                    | (reflection && DlssConfig.instance().rtTorchBounce >= 0.99f ? 512 : 0)
                    | (reflection && DlssConfig.instance().rtEmissiveBounce >= 0.99f ? 1024 : 0)
                    | (reflection ? 0 : DlssConfig.instance().rtGiDebug << 12));
            // std430 push block: uvec2 sectionTable @192, uvec2 sectionGrid @200, ivec2 gridRadius @208
            pc.putLong(192, scene.sectionTableAddress()).putLong(200, scene.sectionGridAddress())
                    .putInt(208, RtScene.GRID_R).putInt(212, RtScene.GRID_RY)
                    .putFloat(216, DlssConfig.instance().rtTorchLight)
                    .putFloat(220, reflection ? 0.125f * packOption("GI_LIGHT_TORCH_INTENSITY") : DlssConfig.instance().rtTorchBounce);
            // light-emitting blocks in light box glow units: the pack scales glow by 0.125 x GI_LIGHT_TORCH_INTENSITY
            // in GI (by GI_LIGHT_TORCH_INTENSITY in the light cache), their own light is 0.1 x GI_LIGHT_BLOCK_INTENSITY
            float blockToTorch = packOption("GI_LIGHT_BLOCK_INTENSITY") / Math.max(packOption("GI_LIGHT_TORCH_INTENSITY"), 1e-3f);
            pc.putFloat(224, DlssConfig.instance().rtEmissiveLight * 0.8f * blockToTorch)
                    .putFloat(228, DlssConfig.instance().rtEmissiveBounce * blockToTorch);
            // held light sources: this frame's records in a buffer the GPU reads until the frame is done
            long heldAddress = 0L;
            int heldCount = 0;
            if (held) {
                RayTracing.Buffer heldBuffer = rt.pooledBuffer((long) HeldLights.MAX * HeldLights.RECORD_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true);
                heldCount = Lightning.collect(heldBuffer.mapped(), scene.originX(), scene.originY(), scene.originZ(),
                        Minecraft.getInstance().gameRenderer.mainCamera().position());
                if (heldOn) heldCount += HeldLights.collect(heldBuffer.mapped() + (long) heldCount * HeldLights.RECORD_BYTES,
                        scene.originX(), scene.originY(), scene.originZ(), HeldLights.MAX - heldCount);
                rt.flush(heldBuffer);
                heldAddress = heldBuffer.address();
                rt.recycle(heldBuffer);
            }
            pc.putLong(232, heldAddress).putInt(240, heldCount)
                    .putFloat(244, DlssConfig.instance().rtHeldLight * packOption("HELD_LIGHT"))
                    .putFloat(248, packOption("PARALLAX_DEPTH") * 0.2f)
                    .putFloat(252, DlssConfig.instance().rtLavaLight);
            if (mode == MODE_GI && DlssConfig.instance().rtLightReuse && (torches || emitters || held)) {
                fillReuse(cb, reuseParams, traceW, traceH, frame, cam, scene, pc.getFloat(160), pc.getFloat(164), projection,
                        new Matrix4f(CapturedRenderingState.INSTANCE.getGbufferModelView()));
            } else {
                prevReuseValid = false;
            }
            rt.flush(reuseBuffer);
            rt.recycle(reuseBuffer);

            vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
            vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0, stack.longs(set), null);
            vkCmdPushConstants(cb, pipelineLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
            vkCmdDispatch(cb, (traceW + 7) / 8, (traceH + 7) / 8, 1);

            // hit data -> deferred1 samples it
            RtScene.memoryBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                    VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
        }
        lastRunFrame = frame;
        if (!loggedFirst) {
            loggedFirst = true;
            RTBridge.LOGGER.info("[RTBridge] Ray traced {}: first frame ({}x{} rays, depth fmt {}, block ids in the scene: {})",
                    MODE_NAMES[mode], traceW, traceH, VulkanConst.toVk(depth.getFormat()), scene.hasBlockIds());
        }
    }

    // ---- ReSTIR DI (GI pass) ----------------------------------------------------------------------------------

    /** std140 ReuseBlock (see the shader): mat4, 3 x vec4, uvec4, ivec4. */
    private static final int REUSE_BYTES = 144;
    /** std430 Reservoir: ivec3 section, uint info, vec3 surface, float W, uint normal, float M, 2 x pad. */
    private static final int RESERVOIR_BYTES = 48;
    /** A reservoir counts for at most this many past samples (keeps old light picks from dominating). */
    private static final int M_CAP = 10;
    /** Neighbours of the reprojected pixel looked at, and their distance (GI pixels). */
    /** Neighbours: none (tested offline: with unshadowed targets they add blotches, not noise reduction). */
    private static final int REUSE_NEIGHBOURS = 0, REUSE_RADIUS = 0;
    /** Last frame's and this frame's reservoirs (swapped every frame), one per traced pixel. */
    private final RayTracing.Buffer[] reservoirs = new RayTracing.Buffer[2];
    private int reservoirW, reservoirH, reservoirParity;
    /** What last frame's reservoirs were written with (reprojection into them). */
    private boolean prevReuseValid;
    private int prevReuseFrame, prevOriginX, prevOriginY, prevOriginZ;
    private double prevCamX, prevCamY, prevCamZ;
    private float prevJitterX, prevJitterY;
    private final Matrix4f prevViewProj = new Matrix4f();

    private void fillReuse(VkCommandBuffer cb, ByteBuffer u, int traceW, int traceH, int frame, Vec3 cam, RtScene scene,
                           float jitterX, float jitterY, Matrix4f projection, Matrix4f modelView) {
        if (reservoirs[0] == null || reservoirW != traceW || reservoirH != traceH) {
            for (int i = 0; i < 2; i++) {
                rt.retire(reservoirs[i]);
                reservoirs[i] = rt.createBuffer((long) traceW * traceH * RESERVOIR_BYTES,
                        VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT, false);
                vkCmdFillBuffer(cb, reservoirs[i].handle(), 0, VK_WHOLE_SIZE, 0); // all invalid
            }
            RtScene.memoryBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
            reservoirW = traceW;
            reservoirH = traceH;
            prevReuseValid = false;
            RTBridge.LOGGER.info("[RTBridge] Light reuse (ReSTIR DI): {}x{} reservoirs ({} MB)", traceW, traceH,
                    2L * traceW * traceH * RESERVOIR_BYTES / (1024 * 1024));
        }
        reservoirParity ^= 1;
        RayTracing.Buffer current = reservoirs[reservoirParity], previous = reservoirs[reservoirParity ^ 1];
        boolean usable = prevReuseValid && prevReuseFrame == frame - 1;
        prevViewProj.get(0, u);
        u.putFloat(64, (float) (cam.x - prevCamX)).putFloat(68, (float) (cam.y - prevCamY)).putFloat(72, (float) (cam.z - prevCamZ));
        u.putFloat(80, prevJitterX).putFloat(84, prevJitterY);
        u.putInt(96, prevOriginX - scene.originX()).putInt(100, prevOriginY - scene.originY()).putInt(104, prevOriginZ - scene.originZ())
                .putInt(108, M_CAP);
        u.putLong(112, previous.address()).putLong(120, current.address());
        u.putInt(128, usable ? 1 : 0).putInt(132, REUSE_NEIGHBOURS).putInt(136, REUSE_RADIUS);
        // for next frame
        prevViewProj.set(projection).mul(modelView);
        prevCamX = cam.x;
        prevCamY = cam.y;
        prevCamZ = cam.z;
        prevJitterX = jitterX;
        prevJitterY = jitterY;
        prevOriginX = scene.originX();
        prevOriginY = scene.originY();
        prevOriginZ = scene.originZ();
        prevReuseFrame = frame;
        prevReuseValid = true;
    }

    /** Reflection rays: far enough for Distant Horizons' terrain when it is in the scene. */
    private static float reflectionDistance() {
        return DlssConfig.instance().rtDistantHorizons ? Math.max(MAX_REFLECTION_DISTANCE, DlssConfig.instance().rtDhDistance + 256f) : MAX_REFLECTION_DISTANCE;
    }

    /** The resource pack's normal / height atlas Iris built for the block atlas (0: none, e.g. no PBR resource pack). */
    private static long normalAtlasView() {
        try {
            if (Minecraft.getInstance().getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS)
                    instanceof net.irisshaders.iris.pbr.texture.TextureAtlasExtension ext) {
                net.irisshaders.iris.pbr.texture.PBRAtlasHolder holder = ext.getPBRHolder();
                if (holder != null && holder.getNormalAtlas() != null
                        && holder.getNormalAtlas().getTextureView() instanceof VulkanGpuTextureView view) return view.vkImageView();
            }
        } catch (RuntimeException ignored) {
            // not uploaded yet
        }
        return 0L;
    }

    /** A float option of the current shader pack (its default when unset or unreadable: 1). */
    private static float packOption(String name) {
        try {
            return net.irisshaders.iris.Iris.getCurrentPack()
                    .map(pack -> Float.parseFloat(pack.getShaderPackOptions().getOptionValues().getStringValueOrDefault(name).trim()))
                    .orElse(1f);
        } catch (RuntimeException e) {
            return 1f;
        }
    }

    /**
     * The pack's FractedCameraPosition: frac(cameraPosition + 0.5), 0 -> 1 (shaders.properties). The + 0.5 matters:
     * without it every light cache ray started half a block off its cell's centre (on block faces / edges, depending
     * on where the camera stood), and rays slipped through walls: outside light in closed rooms.
     */
    private static float fixedFract(double v) {
        double w = v + 0.5;
        float f = (float) (w - Math.floor(w));
        return f == 0f ? 1f : f;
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

    void destroy() {
        for (int i = 0; i < 2; i++) if (reservoirs[i] != null) rt.destroyBuffer(reservoirs[i]);
        if (depthView != 0) vkDestroyImageView(rt.vk, depthView, null);
        vkDestroySampler(rt.vk, nearestSampler, null);
        vkDestroyDescriptorPool(rt.vk, descriptorPool, null);
        vkDestroyPipeline(rt.vk, pipeline, null);
        vkDestroyPipelineLayout(rt.vk, pipelineLayout, null);
        vkDestroyDescriptorSetLayout(rt.vk, descriptorSetLayout, null);
        vkDestroyShaderModule(rt.vk, shaderModule, null);
    }
}
