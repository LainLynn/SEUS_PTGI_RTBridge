package dev.rtbridge;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.renderpearl.api.textures.GpuTexture;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.lwjgl.system.MemoryUtil;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.lwjgl.vulkan.EXTOpacityMicromap.*;

/**
 * Opacity micromaps (VK_EXT_opacity_micromap, RTX 40 series and newer) for the alpha quads of the terrain BLASes.
 *
 * Without them every ray that touches a leaf, grass or flower triangle stops in the shader for an alpha test
 * ({@link RtGlsl} candidateKind). A micromap splits each triangle into 4^level micro-triangles and tells the RT cores
 * which ones are solid; hits on those are committed in hardware and never reach the shader.
 *
 * Contract (keeps the picture identical): only two states are written, OPAQUE and UNKNOWN.
 * <ul>
 * <li>OPAQUE only where every atlas texel the micro-triangle touches passes the shaders' alpha test (alpha > 0.1 at
 * level 0, nearest filtering). Every candidate loop confirms such a hit for every ray type, so committing it in hardware
 * changes nothing.</li>
 * <li>Never TRANSPARENT: that would hide the triangle from every ray, but the rain pass's sky rays treat each alpha quad
 * as solid (glass roofs and leaves keep the rain out). Empty texels stay UNKNOWN and go through the shader as
 * before.</li>
 * <li>Materials whose candidates are not a plain alpha test (water, stained glass, small light sources: see
 * {@link #pureAlphaTest}) are UNKNOWN as a whole, and so are animated sprites (the snapshot can't follow their
 * frames).</li>
 * </ul>
 * The texel data comes from Minecraft's sprite images (alive for as long as their atlas), read once per atlas.
 * Micromaps are shared by UV triangle within a section; each section owns its micromap (destroyed with its BLAS).
 *
 * The micro-triangle order is the spec's space-filling curve; {@link #curveIndex} follows the reference code in the
 * Vulkan specification (VK_EXT_opacity_micromap appendix, Copyright The Khronos Group Inc., CC-BY-4.0).
 */
final class RtOpacity {
    /** Highest subdivision level used (4^8 = 65536 micro-triangles, 16 KiB per triangle at 2 bits each). */
    static final int LEVEL_CAP = 8;
    /** Classified UV triangles kept (the cache starts over beyond this; a world uses a few thousand at most). */
    private static final int CACHE_LIMIT = 200_000;
    /** Special indices (unsigned casts of the negative enum values). */
    static final int INDEX_OPAQUE = VK_OPACITY_MICROMAP_SPECIAL_INDEX_FULLY_OPAQUE_EXT,
            INDEX_UNKNOWN = VK_OPACITY_MICROMAP_SPECIAL_INDEX_FULLY_UNKNOWN_TRANSPARENT_EXT;
    private static final int STATE_OPAQUE = 1, STATE_UNKNOWN = 2; // 4-state values (never 0 = transparent)

    private static Field spritesField, mipImagesField;

    final int maxLevel;
    /** Atlas texture the snapshot belongs to (a reload makes a new one). */
    private GpuTexture atlasTexture;
    private int atlasW, atlasH;
    /** One bit per atlas texel: certainly passes the alpha test (sprite pixel, not animated, alpha > 0.1). */
    private long[] solid;
    /** Bumped whenever the atlas changes (part of the sections' content hash, so they are rebuilt). */
    private int generation;
    private boolean failed;
    private final Map<TriKey, Entry> cache = new HashMap<>();
    private long classifiedTriangles, microTriangles, opaqueMicro;

    private record TriKey(long ab, int c) {}

    /** A classified UV triangle: all texels solid, none known solid, or per micro-triangle data. */
    private record Entry(int special, int level, byte[] data) {}

    RtOpacity(int maxLevel) {
        this.maxLevel = Math.min(maxLevel, LEVEL_CAP);
        if (!curveSelfTest(this.maxLevel)) throw new IllegalStateException("micro-triangle curve self test failed");
    }

    /** Changes when the block atlas is reloaded (resource packs, F3+T). */
    int generation() {
        return generation;
    }

    /**
     * Re-reads the block atlas if it changed. False if there is no usable snapshot (then every alpha triangle stays
     * UNKNOWN, i.e. the old behaviour).
     */
    boolean refreshAtlas() {
        if (failed) return false;
        try {
            AbstractTexture tex = Minecraft.getInstance().getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
            if (!(tex instanceof TextureAtlas atlas)) return false;
            GpuTexture gpu = atlas.getTexture();
            if (gpu == null) return false;
            if (gpu == atlasTexture) return solid != null;
            atlasTexture = gpu;
            generation++;
            cache.clear();
            solid = null;
            long t0 = System.nanoTime();
            if (spritesField == null) {
                spritesField = TextureAtlas.class.getDeclaredField("sprites");
                spritesField.setAccessible(true);
                mipImagesField = SpriteContents.class.getDeclaredField("byMipLevel");
                mipImagesField.setAccessible(true);
            }
            int w = gpu.getWidth(0), h = gpu.getHeight(0);
            long[] bits = new long[(int) (((long) w * h + 63) >>> 6)];
            @SuppressWarnings("unchecked")
            List<TextureAtlasSprite> sprites = (List<TextureAtlasSprite>) spritesField.get(atlas);
            int used = 0, animated = 0, unreadable = 0;
            for (TextureAtlasSprite sprite : sprites) {
                if (sprite.isAnimated()) {
                    animated++;
                    continue;
                }
                SpriteContents c = sprite.contents();
                NativeImage[] mips = (NativeImage[]) mipImagesField.get(c);
                NativeImage img = mips != null && mips.length > 0 ? mips[0] : null;
                int sw = c.width(), sh = c.height();
                if (img == null || img.format() != NativeImage.Format.RGBA || img.getWidth() < sw || img.getHeight() < sh) {
                    unreadable++;
                    continue;
                }
                int x0 = Math.round(sprite.getU0() * w), y0 = Math.round(sprite.getV0() * h);
                int[] argb = img.getPixels();
                int stride = img.getWidth();
                for (int y = 0; y < sh; y++) {
                    int ay = y0 + y;
                    if (ay < 0 || ay >= h) continue;
                    for (int x = 0; x < sw; x++) {
                        int ax = x0 + x;
                        if (ax < 0 || ax >= w) continue;
                        // the shaders' test: textureLod(...).a > 0.1 (26/255 = 0.102 passes, 25/255 = 0.098 doesn't)
                        if ((argb[y * stride + x] >>> 24) * 10 > 255) {
                            long i = (long) ay * w + ax;
                            bits[(int) (i >>> 6)] |= 1L << (i & 63);
                        }
                    }
                }
                used++;
            }
            atlasW = w;
            atlasH = h;
            solid = bits;
            RTBridge.LOGGER.info("[RTBridge] Opacity micromaps: block atlas {}x{} read ({} sprites, {} animated / {} unreadable left to the shader) in {} ms",
                    w, h, used, animated, unreadable, (System.nanoTime() - t0) / 1_000_000);
            return true;
        } catch (Throwable t) {
            RTBridge.LOGGER.error("[RTBridge] Opacity micromaps disabled: could not read the block atlas", t);
            failed = true;
            solid = null;
            return false;
        }
    }

    /** Candidates of these materials are only an alpha test (see RtGlsl candidateKind), for every ray type. */
    static boolean pureAlphaTest(int material) {
        return material != PackMaterials.PASS_THROUGH && material != PackMaterials.GLOW_SOURCE
                && material != PackMaterials.STAINED_GLASS && material != 254 /* MATERIAL_ENTITY */;
    }

    // ---- one section's alpha geometry ------------------------------------------------------------------

    /** What a section's alpha triangles need: the OMM index per triangle, and the micromap data (null without). */
    static final class SectionMaps {
        /** Per alpha triangle: micromap triangle index or a special index. */
        final int[] indices;
        /** Distinct micromap triangles: level per entry, data offset per entry, packed data. */
        final int[] levels;
        final int[] offsets;
        final byte[] data;
        /** Per level: how many entries (micromap build) and how many triangles use them (BLAS geometry). */
        final int[] entriesPerLevel = new int[LEVEL_CAP + 1], trianglesPerLevel = new int[LEVEL_CAP + 1];
        int opaqueTriangles, unknownTriangles;

        SectionMaps(int[] indices, int[] levels, int[] offsets, byte[] data) {
            this.indices = indices;
            this.levels = levels;
            this.offsets = offsets;
            this.data = data;
        }

        boolean hasMicromap() {
            return levels.length > 0;
        }
    }

    /**
     * Classifies the alpha quads of a section (records of {@link RtScene#QUAD_RECORD_BYTES} from {@code quadBase},
     * first alpha quad at index {@code firstAlpha}). Null if the atlas can't be used.
     */
    SectionMaps classifySection(long quadBase, int firstAlpha, int alphaQuads) {
        if (solid == null) return null;
        int[] indices = new int[alphaQuads * 2];
        Object2IntOpenHashMap<Entry> local = new Object2IntOpenHashMap<>();
        local.defaultReturnValue(-1);
        List<Entry> entries = new ArrayList<>();
        int opaque = 0, unknown = 0;
        for (int q = 0; q < alphaQuads; q++) {
            long rec = quadBase + (long) (firstAlpha + q) * RtScene.QUAD_RECORD_BYTES;
            int material = MemoryUtil.memGetInt(rec + 32) & 0xFF;
            for (int tri = 0; tri < 2; tri++) {
                int slot = q * 2 + tri;
                if (!pureAlphaTest(material)) {
                    indices[slot] = INDEX_UNKNOWN;
                    unknown++;
                    continue;
                }
                // quads are split 0-1-2, 2-3-0 (RtScene.ensureQuadIndices; RtGlsl triangleCorners)
                int c0 = tri == 0 ? 0 : 2, c1 = tri == 0 ? 1 : 3, c2 = tri == 0 ? 2 : 0;
                int t0 = MemoryUtil.memGetInt(rec + c0 * 4L), t1 = MemoryUtil.memGetInt(rec + c1 * 4L), t2 = MemoryUtil.memGetInt(rec + c2 * 4L);
                Entry e = entry(t0, t1, t2);
                if (e.data == null) {
                    indices[slot] = e.special;
                    if (e.special == INDEX_OPAQUE) opaque++; else unknown++;
                    continue;
                }
                int idx = local.getInt(e);
                if (idx < 0) {
                    idx = entries.size();
                    entries.add(e);
                    local.put(e, idx);
                }
                indices[slot] = idx;
            }
        }
        int n = entries.size();
        int[] levels = new int[n], offsets = new int[n];
        int bytes = 0;
        for (int i = 0; i < n; i++) {
            levels[i] = entries.get(i).level;
            offsets[i] = bytes;
            bytes += entries.get(i).data.length;
        }
        byte[] data = new byte[bytes];
        for (int i = 0; i < n; i++) System.arraycopy(entries.get(i).data, 0, data, offsets[i], entries.get(i).data.length);
        SectionMaps maps = new SectionMaps(indices, levels, offsets, data);
        for (int l : levels) maps.entriesPerLevel[l]++;
        for (int idx : indices) if (idx >= 0) maps.trianglesPerLevel[levels[idx]]++;
        maps.opaqueTriangles = opaque;
        maps.unknownTriangles = unknown;
        return maps;
    }

    private Entry entry(int t0, int t1, int t2) {
        TriKey key = new TriKey((t0 & 0xFFFFFFFFL) | (long) t1 << 32, t2);
        Entry e = cache.get(key);
        if (e != null) return e;
        if (cache.size() >= CACHE_LIMIT) cache.clear();
        e = classify(t0, t1, t2);
        cache.put(key, e);
        return e;
    }

    // ---- classification ----------------------------------------------------------------------------------

    /** Texture coordinates are packed u | v << 16, 15 bits each, / 32768 (RtGlsl unpackTexcoord). */
    private Entry classify(int t0, int t1, int t2) {
        float u0 = (t0 & 0x7FFF) / 32768f * atlasW, v0 = ((t0 >>> 16) & 0x7FFF) / 32768f * atlasH;
        float u1 = (t1 & 0x7FFF) / 32768f * atlasW, v1 = ((t1 >>> 16) & 0x7FFF) / 32768f * atlasH;
        float u2 = (t2 & 0x7FFF) / 32768f * atlasW, v2 = ((t2 >>> 16) & 0x7FFF) / 32768f * atlasH;
        classifiedTriangles++;
        float area = Math.abs((u1 - u0) * (v2 - v0) - (u2 - u0) * (v1 - v0)) * 0.5f; // in texels
        if (!(area > 1e-4f)) return new Entry(INDEX_UNKNOWN, 0, null);
        // whole triangle first (most cutout triangles are either fully solid or need the shader anyway)
        int whole = coverage(u0, v0, u1, v1, u2, v2);
        if (whole == STATE_OPAQUE) return new Entry(INDEX_OPAQUE, 0, null);
        if (whole == -1) return new Entry(INDEX_UNKNOWN, 0, null); // not a single solid texel
        // About two micro-triangles per texel: a sprite-aligned quad's micro-triangles then follow the texel grid.
        int level = 1;
        while (level < maxLevel && (1L << (2 * level)) < 2 * area) level++;
        int n = 1 << level, count = 1 << (2 * level);
        byte[] data = new byte[Math.max(1, count / 4)];
        int opaque = 0;
        float inv = 1f / n;
        for (int iv = 0; iv < n; iv++) {
            for (int iu = 0; iu + iv < n; iu++) {
                // upright (iu, iv) (iu + 1, iv) (iu, iv + 1), then the inverted one beside it
                for (int inverted = 0; inverted < 2; inverted++) {
                    if (inverted == 1 && iu + iv > n - 2) break;
                    float au, av, bu, bv, cu, cv;
                    if (inverted == 0) {
                        au = iu * inv; av = iv * inv; bu = (iu + 1) * inv; bv = av; cu = au; cv = (iv + 1) * inv;
                    } else {
                        au = (iu + 1) * inv; av = iv * inv; bu = iu * inv; bv = (iv + 1) * inv; cu = au; cv = bv;
                    }
                    // barycentric (u, v) = weights of corners 1 and 2, like the ray query's
                    int state = coverage(
                            lerp(u0, u1, u2, au, av), lerp(v0, v1, v2, au, av),
                            lerp(u0, u1, u2, bu, bv), lerp(v0, v1, v2, bu, bv),
                            lerp(u0, u1, u2, cu, cv), lerp(v0, v1, v2, cu, cv)) == STATE_OPAQUE ? STATE_OPAQUE : STATE_UNKNOWN;
                    float third = inverted == 0 ? 1f / 3f : 2f / 3f;
                    int index = curveIndex((iu + third) * inv, (iv + third) * inv, level);
                    data[index >>> 2] |= (byte) (state << ((index & 3) * 2)); // 2 bits each, LSB first
                    if (state == STATE_OPAQUE) opaque++;
                }
            }
        }
        microTriangles += count;
        opaqueMicro += opaque;
        if (opaque == 0) return new Entry(INDEX_UNKNOWN, 0, null);
        return new Entry(0, level, data);
    }

    private static float lerp(float p0, float p1, float p2, float u, float v) {
        return p0 * (1f - u - v) + p1 * u + p2 * v;
    }

    /**
     * STATE_OPAQUE if every texel the triangle (texel units) touches is solid, -1 if none is, else 0. The triangle is
     * grown by a hair, so texels it only touches along an edge count too (nearest sampling on an edge can pick either).
     */
    private int coverage(float ax, float ay, float bx, float by, float cx, float cy) {
        final float eps = 1e-3f;
        float minX = Math.min(ax, Math.min(bx, cx)) - eps, maxX = Math.max(ax, Math.max(bx, cx)) + eps;
        float minY = Math.min(ay, Math.min(by, cy)) - eps, maxY = Math.max(ay, Math.max(by, cy)) + eps;
        int x0 = (int) Math.floor(minX), x1 = (int) Math.floor(maxX), y0 = (int) Math.floor(minY), y1 = (int) Math.floor(maxY);
        boolean anySolid = false, anyEmpty = false;
        for (int y = y0; y <= y1; y++) {
            for (int x = x0; x <= x1; x++) {
                if (!overlaps(ax, ay, bx, by, cx, cy, x - eps, y - eps, x + 1 + eps, y + 1 + eps)) continue;
                boolean s = x >= 0 && y >= 0 && x < atlasW && y < atlasH && isSolid(x, y);
                if (s) anySolid = true; else anyEmpty = true;
                if (anySolid && anyEmpty) return 0;
            }
        }
        return anyEmpty ? -1 : anySolid ? STATE_OPAQUE : -1;
    }

    private boolean isSolid(int x, int y) {
        long i = (long) y * atlasW + x;
        return (solid[(int) (i >>> 6)] >>> (i & 63) & 1L) != 0;
    }

    /** Triangle / axis-aligned box overlap (separating axes: the box's two and the triangle's three edge normals). */
    private static boolean overlaps(float ax, float ay, float bx, float by, float cx, float cy,
                                    float lx, float ly, float hx, float hy) {
        if (Math.max(ax, Math.max(bx, cx)) < lx || Math.min(ax, Math.min(bx, cx)) > hx) return false;
        if (Math.max(ay, Math.max(by, cy)) < ly || Math.min(ay, Math.min(by, cy)) > hy) return false;
        return !separates(ax, ay, bx, by, cx, cy, lx, ly, hx, hy)
                && !separates(bx, by, cx, cy, ax, ay, lx, ly, hx, hy)
                && !separates(cx, cy, ax, ay, bx, by, lx, ly, hx, hy);
    }

    /** Does the line through edge p-q (with the triangle's third corner r on one side) keep the box on the other? */
    private static boolean separates(float px, float py, float qx, float qy, float rx, float ry,
                                     float lx, float ly, float hx, float hy) {
        float nx = qy - py, ny = px - qx; // edge normal
        float side = nx * (rx - px) + ny * (ry - py);
        if (side == 0f) return false; // degenerate
        float s = Math.signum(side);
        // the box corner furthest towards the triangle's side
        float bx = (nx * s) > 0 ? hx : lx, by = (ny * s) > 0 ? hy : ly;
        return s * (nx * (bx - px) + ny * (by - py)) < 0f;
    }

    // ---- micro-triangle order --------------------------------------------------------------------------

    /**
     * Index on the space-filling curve of the micro-triangle containing barycentrics (u, v) at a subdivision level.
     * After the reference code in the Vulkan specification (VK_EXT_opacity_micromap appendix, Copyright The Khronos
     * Group Inc., CC-BY-4.0).
     */
    static int curveIndex(float u, float v, int level) {
        u = Math.max(0f, Math.min(1f, u));
        v = Math.max(0f, Math.min(1f, v));
        int size = 1 << level;
        float fu = u * size, fv = v * size;
        int iu = (int) fu, iv = (int) fv;
        float uf = fu - iu, vf = fv - iv;
        if (iu >= size) iu = size - 1;
        if (iv >= size) iv = size - 1;
        int iuv = iu + iv;
        if (iuv >= size) iu -= iuv - size + 1;
        int iw = ~(iu + iv);
        if (uf + vf >= 1f && iuv < size - 1) --iw;
        int b0 = ~(iu ^ iw) & (size - 1);
        int t = (iu ^ iv) & b0;
        int f = t;
        f ^= f >>> 1;
        f ^= f >>> 2;
        f ^= f >>> 4;
        f ^= f >>> 8;
        int b1 = ((f ^ iu) & ~b0) | t;
        b0 = (b0 | (b0 << 8)) & 0x00ff00ff;
        b0 = (b0 | (b0 << 4)) & 0x0f0f0f0f;
        b0 = (b0 | (b0 << 2)) & 0x33333333;
        b0 = (b0 | (b0 << 1)) & 0x55555555;
        b1 = (b1 | (b1 << 8)) & 0x00ff00ff;
        b1 = (b1 | (b1 << 4)) & 0x0f0f0f0f;
        b1 = (b1 | (b1 << 2)) & 0x33333333;
        b1 = (b1 | (b1 << 1)) & 0x55555555;
        return b0 | (b1 << 1);
    }

    /** Every micro-triangle centre of every level must map to a distinct index in [0, 4^level). */
    static boolean curveSelfTest(int maxLevel) {
        for (int level = 1; level <= maxLevel; level++) {
            int n = 1 << level, count = 1 << (2 * level);
            boolean[] seen = new boolean[count];
            int found = 0;
            for (int iv = 0; iv < n; iv++) {
                for (int iu = 0; iu + iv < n; iu++) {
                    for (int inverted = 0; inverted < 2; inverted++) {
                        if (inverted == 1 && iu + iv > n - 2) break;
                        float third = inverted == 0 ? 1f / 3f : 2f / 3f;
                        int index = curveIndex((iu + third) / n, (iv + third) / n, level);
                        if (index < 0 || index >= count || seen[index]) return false;
                        seen[index] = true;
                        found++;
                    }
                }
            }
            if (found != count) return false;
        }
        // level 1 by the spec's description: corner 0, middle (flipped), corner 1, corner 2
        return curveIndex(0.1f, 0.1f, 1) == 0 && curveIndex(0.4f, 0.4f, 1) == 1
                && curveIndex(0.8f, 0.1f, 1) == 2 && curveIndex(0.1f, 0.8f, 1) == 3;
    }

    String stats() {
        return String.format("%d UV triangles classified (%.0f%% of their micro-triangles solid), cache %d",
                classifiedTriangles, microTriangles > 0 ? 100.0 * opaqueMicro / microTriangles : 0.0, cache.size());
    }
}
