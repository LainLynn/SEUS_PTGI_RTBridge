package dev.rtbridge;

/** GLSL shared by the ray query shaders: access to {@link RtScene}'s section table and per-quad records. */
final class RtGlsl {
    private RtGlsl() {
    }

    /**
     * Needs GL_EXT_buffer_reference + GL_EXT_buffer_reference_uvec2, a push constant block {@code pc} with
     * {@code uvec2 sectionTable} and a {@code sampler2D blockAtlas}.
     */
    static final String SCENE = """
            struct SectionEntry { uvec2 quads; uint opaqueQuads; uint glowCount; uvec2 glow; uvec2 occupancy; uvec2 emitters; uint emitterCount; uint pad; };
            layout(buffer_reference, std430, buffer_reference_align = 8) readonly buffer SectionTable { SectionEntry entries[]; };
            // per quad 9 uints: 4 packed texcoords, 4 vertex colours (RGBA8), pack voxel material
            layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer QuadData { uint data[]; };
            // per section 128 uints: one bit per block that touches a face (x + z*16 + y*256)
            layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer Occupancy { uint bits[]; };
            // per light box 4 uints: block id, packed mid texcoord, vertex colour, min corner (6 bits per axis, +16)
            layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer GlowData { uint data[]; };
            // per light-emitting block (or 4x4x4 cluster of them) 6 uints (RtEmitters): id | material << 16 | faces << 24,
            // texture rectangle min, max, vertex colour, box (5 bits per axis: min xyz, max xyz), block count
            layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer EmitterData { uint data[]; };

            const uint MASK_TRIANGLES = 0x01u, MASK_GLOW = 0x02u, MASK_ENTITY = 0x04u;
            const uint MATERIAL_ENTITY = 254u;
            const uint MATERIAL_GLOW_SOURCE = 241u;

            vec2 unpackTexcoord(uint v) {
                return vec2(v & 0x7FFFu, (v >> 16) & 0x7FFFu) / 32768.0;
            }

            SectionEntry sectionEntry(uint custom) {
                return SectionTable(pc.sectionTable).entries[custom];
            }

            // First uint of a quad's record; geometry 1 (alpha quads) follows the section's opaque quads.
            uint quadBase(SectionEntry e, int geometry, int primitive) {
                return (uint(primitive >> 1) + (geometry == 1 ? e.opaqueQuads : 0u)) * 9u;
            }

            // Quad corners of a triangle: quads are split 0-1-2, 2-3-0.
            uvec3 triangleCorners(int primitive) {
                return (primitive & 1) == 0 ? uvec3(0u, 1u, 2u) : uvec3(2u, 3u, 0u);
            }

            vec2 quadTexcoord(QuadData q, uint base, uvec3 c, vec2 bc) {
                return unpackTexcoord(q.data[base + c.x]) * (1.0 - bc.x - bc.y)
                     + unpackTexcoord(q.data[base + c.y]) * bc.x + unpackTexcoord(q.data[base + c.z]) * bc.y;
            }

            vec3 quadTint(QuadData q, uint base, uvec3 c, vec2 bc) {
                return unpackUnorm4x8(q.data[base + 4u + c.x]).rgb * (1.0 - bc.x - bc.y)
                     + unpackUnorm4x8(q.data[base + 4u + c.y]).rgb * bc.x + unpackUnorm4x8(q.data[base + 4u + c.z]).rgb * bc.y;
            }

            uint quadMaterial(QuadData q, uint base) {
                return q.data[base + 8u] & 0xFFu;
            }

            const uint MATERIAL_STAINED_GLASS = 37u, MATERIAL_PASS_THROUGH = 255u;
            const int RAY_SHADOW = 0, RAY_GI = 1, RAY_REFLECTION = 2, RAY_SUN = 3; // RAY_SUN: a shadow ray that takes glass colour
            const int CANDIDATE_PASS = 0, CANDIDATE_HIT = 1, CANDIDATE_TINT = 2;

            // The pack's stained glass colour (per voxel c*c; a ray crosses two faces of a block, so c per face).
            vec3 glassTint(vec4 tex) {
                vec3 c = pow(max(tex.rgb, vec3(0.0)), vec3(2.2));
                c = normalize(c + 1e-4) * pow(dot(c, c), 0.25);
                return mix(vec3(1.0), c, pow(tex.a, 0.2));
            }

            // What a candidate (non-opaque) triangle does to a ray: alpha test against the block atlas; water passes;
            // stained / tinted glass, ice, honey, slime tint GI and reflection rays (sunlight passes them); GI rays
            // pass the pack's small light sources (their glow comes from the light boxes).
            // Opacity micromaps (RtOpacity) commit hits on solid texels in hardware, without calling this: for every
            // material RtOpacity.pureAlphaTest accepts, a texel with alpha > 0.1 must stay a HIT for every ray type.
            int candidateKind(uint custom, int geometry, int primitive, vec2 bc, int rayType, out vec3 tint) {
                tint = vec3(1.0);
                SectionEntry e = sectionEntry(custom);
                QuadData q = QuadData(e.quads);
                uint base = quadBase(e, geometry, primitive);
                uint material = quadMaterial(q, base);
                if (material == MATERIAL_PASS_THROUGH) return CANDIDATE_PASS;
            #ifdef RT_ENTITY_TEXTURES
                // entities (mask 0x04, shadow rays only): alpha test against their own texture
                if (material == MATERIAL_ENTITY) {
                    uint tex = (q.data[base + 8u] >> 8) & 0xFFu;
                    if (tex >= uint(MAX_ENTITY_TEXTURES)) return CANDIDATE_HIT;
                    vec2 uv = quadTexcoord(q, base, triangleCorners(primitive), bc);
                    return textureLod(entityTextures[nonuniformEXT(tex)], uv, 0.0).a > 0.1 ? CANDIDATE_HIT : CANDIDATE_PASS;
                }
            #endif
                if (material == MATERIAL_GLOW_SOURCE && rayType == RAY_GI) return CANDIDATE_PASS;
                vec4 tex = textureLod(blockAtlas, quadTexcoord(q, base, triangleCorners(primitive), bc), 0.0);
                if (material == MATERIAL_STAINED_GLASS) {
                    if (rayType == RAY_SHADOW) return CANDIDATE_PASS;
                    // (RAY_SUN: sunlight through stained glass takes its colour, like the pack's shadowcolor)
                    tint = glassTint(tex);
                    return CANDIDATE_TINT;
                }
                return tex.a > 0.1 ? CANDIDATE_HIT : CANDIDATE_PASS;
            }

            bool candidateCounts(uint custom, int geometry, int primitive, vec2 bc, bool skipGlowSources) {
                vec3 tint;
                return candidateKind(custom, geometry, primitive, bc, skipGlowSources ? RAY_GI : RAY_SHADOW, tint) == CANDIDATE_HIT;
            }
            """;
}
