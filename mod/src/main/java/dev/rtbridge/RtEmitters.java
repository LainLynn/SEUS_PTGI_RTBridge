package dev.rtbridge;

import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * The light-emitting blocks of one section (glowstone, sea lanterns, shroomlights, lava, magma, lit redstone ore, lit
 * furnace fronts, the pack's glowing lapis / redstone / emerald blocks...: pack materials 31..36), for the ray traced
 * direct light. One record per block, with the faces Sodium meshed (the ones that can be seen: the light leaves
 * through them). A section with more than {@link #MAX_PER_SECTION} of them (lava lakes, glowstone clusters) gets one
 * record per 4x4x4 cell instead: the cell's bounding box, lit through the union of its blocks' faces.
 *
 * Record ({@link #RECORD_BYTES}, 6 uints): block id | material << 16 | face mask << 24 (bits: -x +x -y +y -z +z),
 * texture rectangle min, max (packed like the quad texcoords), vertex colour, box (section-relative min and max
 * corner, 5 bits per axis: x | y << 5 | z << 10 | max x << 15 | ...), number of blocks.
 */
final class RtEmitters {
    static final int RECORD_BYTES = 24, MAX_PER_SECTION = 24;

    private final int[] faces = new int[4096];   // per block (x + z * 16 + y * 256): face mask, 0 = not an emitter
    private final int[] data = new int[4096 * 4]; // per block: id | material << 16, texture min, texture max, colour
    private int[] order = new int[32];
    private int count;

    static boolean emits(int material) {
        return material >= 31 && material <= 36;
    }

    /**
     * One quad of an emitter. {@code pos}: its four section-relative vertex positions (12 bytes each); {@code rec}: its
     * quad record (four packed texcoords, four colours).
     */
    void add(int material, int blockId, long pos, long rec) {
        float x0 = MemoryUtil.memGetFloat(pos), y0 = MemoryUtil.memGetFloat(pos + 4), z0 = MemoryUtil.memGetFloat(pos + 8);
        float ax = MemoryUtil.memGetFloat(pos + 12) - x0, ay = MemoryUtil.memGetFloat(pos + 16) - y0, az = MemoryUtil.memGetFloat(pos + 20) - z0;
        float bx = MemoryUtil.memGetFloat(pos + 24) - x0, by = MemoryUtil.memGetFloat(pos + 28) - y0, bz = MemoryUtil.memGetFloat(pos + 32) - z0;
        // outward normal (Sodium winds quads so that cross(v1 - v0, v2 - v0) points out of the face)
        float nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx;
        float cx = 0, cy = 0, cz = 0;
        for (int v = 0; v < 4; v++) {
            cx += MemoryUtil.memGetFloat(pos + v * 12L);
            cy += MemoryUtil.memGetFloat(pos + v * 12L + 4);
            cz += MemoryUtil.memGetFloat(pos + v * 12L + 8);
        }
        cx /= 4;
        cy /= 4;
        cz /= 4;
        int face;
        float ux = 0, uy = 0, uz = 0;
        if (Math.abs(nx) >= Math.abs(ny) && Math.abs(nx) >= Math.abs(nz)) {
            if (nx == 0) return;
            face = nx < 0 ? 0 : 1;
            ux = Math.signum(nx);
        } else if (Math.abs(ny) >= Math.abs(nz)) {
            face = ny < 0 ? 2 : 3;
            uy = Math.signum(ny);
        } else {
            face = nz < 0 ? 4 : 5;
            uz = Math.signum(nz);
        }
        // lit furnaces: only their front glows (the pack's 32..35: -z, +x, +z, -x)
        if (material >= 32 && material <= 35 && face != new int[]{4, 1, 5, 0}[material - 32]) return;
        int x = (int) Math.floor(cx - ux * 0.25f), y = (int) Math.floor(cy - uy * 0.25f), z = (int) Math.floor(cz - uz * 0.25f);
        if (x < 0 || y < 0 || z < 0 || x > 15 || y > 15 || z > 15) return;
        int key = x + z * 16 + y * 256;
        if (faces[key] == 0) {
            if (count == order.length) order = Arrays.copyOf(order, count * 2);
            order[count++] = key;
            int uMin = 0x7FFF, vMin = 0x7FFF, uMax = 0, vMax = 0;
            for (int i = 0; i < 4; i++) {
                int t = MemoryUtil.memGetInt(rec + i * 4L);
                uMin = Math.min(uMin, t & 0x7FFF);
                uMax = Math.max(uMax, t & 0x7FFF);
                vMin = Math.min(vMin, (t >>> 16) & 0x7FFF);
                vMax = Math.max(vMax, (t >>> 16) & 0x7FFF);
            }
            data[key * 4] = (blockId & 0xFFFF) | (material & 0xFF) << 16;
            data[key * 4 + 1] = uMin | vMin << 16;
            data[key * 4 + 2] = uMax | vMax << 16;
            data[key * 4 + 3] = MemoryUtil.memGetInt(rec + 16);
        }
        faces[key] |= 1 << face;
    }

    int blocks() {
        return count;
    }

    /** The records (null without emitters); their number is {@code capacity / RECORD_BYTES}. */
    ByteBuffer build() {
        if (count == 0) return null;
        if (count <= MAX_PER_SECTION) {
            ByteBuffer out = MemoryUtil.memAlloc(count * RECORD_BYTES);
            long a = MemoryUtil.memAddress(out);
            for (int i = 0; i < count; i++) {
                int key = order[i], x = key & 15, z = (key >> 4) & 15, y = key >> 8;
                put(a + (long) i * RECORD_BYTES, key, faces[key], x, y, z, x + 1, y + 1, z + 1, 1);
            }
            return out;
        }
        // 4x4x4 cells: bounding box of the cell's emitters, the faces of all of them, the first one's look
        int[] first = new int[64], mask = new int[64], n = new int[64], lo = new int[64], hi = new int[64];
        Arrays.fill(first, -1);
        int cells = 0;
        for (int i = 0; i < count; i++) {
            int key = order[i], x = key & 15, z = (key >> 4) & 15, y = key >> 8;
            int c = (x >> 2) + (z >> 2) * 4 + (y >> 2) * 16;
            int packedLo = x | y << 5 | z << 10, packedHi = (x + 1) | (y + 1) << 5 | (z + 1) << 10;
            if (first[c] < 0) {
                first[c] = key;
                lo[c] = packedLo;
                hi[c] = packedHi;
                cells++;
            } else {
                lo[c] = min3(lo[c], packedLo);
                hi[c] = max3(hi[c], packedHi);
            }
            mask[c] |= faces[key];
            n[c]++;
        }
        ByteBuffer out = MemoryUtil.memAlloc(cells * RECORD_BYTES);
        long a = MemoryUtil.memAddress(out);
        int r = 0;
        for (int c = 0; c < 64; c++) {
            if (first[c] < 0) continue;
            put(a + (long) r++ * RECORD_BYTES, first[c], mask[c], lo[c] & 31, lo[c] >> 5 & 31, lo[c] >> 10 & 31,
                    hi[c] & 31, hi[c] >> 5 & 31, hi[c] >> 10 & 31, n[c]);
        }
        return out;
    }

    private void put(long r, int key, int faceMask, int x0, int y0, int z0, int x1, int y1, int z1, int blocks) {
        MemoryUtil.memPutInt(r, data[key * 4] | faceMask << 24);
        MemoryUtil.memPutInt(r + 4, data[key * 4 + 1]);
        MemoryUtil.memPutInt(r + 8, data[key * 4 + 2]);
        MemoryUtil.memPutInt(r + 12, data[key * 4 + 3]);
        MemoryUtil.memPutInt(r + 16, x0 | y0 << 5 | z0 << 10 | x1 << 15 | y1 << 20 | z1 << 25);
        MemoryUtil.memPutInt(r + 20, blocks);
    }

    private static int min3(int a, int b) {
        return Math.min(a & 31, b & 31) | Math.min(a >> 5 & 31, b >> 5 & 31) << 5 | Math.min(a >> 10 & 31, b >> 10 & 31) << 10;
    }

    private static int max3(int a, int b) {
        return Math.max(a & 31, b & 31) | Math.max(a >> 5 & 31, b >> 5 & 31) << 5 | Math.max(a >> 10 & 31, b >> 10 & 31) << 10;
    }
}
