package dev.rtbridge;

import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import static org.lwjgl.vulkan.KHRAccelerationStructure.*;
import static org.lwjgl.vulkan.KHRRayTracingPositionFetch.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_DATA_ACCESS_BIT_KHR;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Sodium's terrain as ray tracing geometry: one bottom-level acceleration structure (BLAS) per chunk section and one
 * top-level structure (TLAS) of all sections, positioned relative to an origin that moves in 64-block steps.
 *
 * A section's triangle BLAS has up to two geometries: "opaque" quads (solid pass: the RT cores never ask about them)
 * and "alpha" quads (cutout pass, plus the pack's small light sources: shaders decide per hit whether they count).
 * Every quad has a 36-byte record in the section's quad buffer, opaque quads first: four packed texture coordinates,
 * four vertex colours (tint) and the pack's voxel material code ({@link PackMaterials}).
 *
 * Small light sources (torches, lanterns...) also become 1x1x1 boxes in a second, AABB-type BLAS per section
 * (instance mask 0x02). GI rays pass through them and collect their glow, like the pack's voxel tracer did; shadow
 * rays only see triangles (mask 0x01).
 *
 * The section table (32 bytes per TLAS instance custom index) holds: quad buffer address, opaque quad count, glow box
 * count, glow box record buffer address (16 bytes per box: block id, packed mid texcoord, vertex colour, packed box corner),
 * occupancy address, emitter record address (after the occupancy bits, {@link RtEmitters}), emitter record count.
 */
final class RtScene {
    /** Section builds per frame (keeps world loading from stalling a frame). */
    private static final int MAX_BUILDS_PER_FRAME = 384;
    private static final int MAX_TRIANGLES_PER_FRAME = 1_500_000;
    private static final float POSITION_SCALE = 32.0f / (1 << 20);
    private static final float POSITION_OFFSET = -8.0f;
    /** Byte offsets in Sodium's / Iris's chunk vertex formats. */
    private static final int COLOR_OFFSET = 8, TEXCOORD_OFFSET = 12, BLOCK_ID_OFFSET = 20;
    static final int INSTANCE_SIZE = 64;
    static final int QUAD_RECORD_BYTES = 36, GLOW_RECORD_BYTES = 16, TABLE_ENTRY_BYTES = 48;
    /** Per section: one bit per block (x + z*16 + y*256) that touches a face, after the quad records. */
    static final int OCCUPANCY_BYTES = 512;
    /** Section lookup grid around the TLAS origin: +-GRID_R sections horizontally, +-GRID_RY vertically. */
    static final int GRID_R = 32, GRID_RY = 16;
    static final int MASK_TRIANGLES = 0x01, MASK_GLOW = 0x02, MASK_ENTITY = 0x04;

    private final RayTracing rt;

    private static final class Section {
        final int x, y, z;
        long blas, blasAddress;
        RayTracing.Buffer storage;
        RayTracing.Buffer quads;
        long occupancyOffset;
        int opaqueQuads;
        int triangles;
        // glow boxes (null / 0 without)
        long glowBlas, glowBlasAddress;
        RayTracing.Buffer glowStorage, glowRecords;
        int glowCount;
        int emitterCount; // light-emitting block records after the occupancy bits
        float[] lights; // light sources for the sky glow (SkyGlow), null without
        // opacity micromap of the alpha quads (RtOpacity; 0 / null without)
        long micromap;
        RayTracing.Buffer micromapStorage;
        long contentHash;
        long[] partHashes; // diagnostics: positions, texcoords, colours, materials
        int quadCount;

        Section(int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }

        long bytes() {
            return storage.size() + quads.size() + (glowStorage != null ? glowStorage.size() + glowRecords.size() : 0)
                    + (micromapStorage != null ? micromapStorage.size() : 0);
        }
    }

    /** Decoded section geometry waiting for its BLAS builds. */
    private static final class Pending {
        final int x, y, z;
        final ByteBuffer positions;   // 12 bytes per vertex: opaque quads, then alpha quads
        final ByteBuffer quads;       // QUAD_RECORD_BYTES per quad, same order
        final int opaqueQuads, alphaQuads;
        final ByteBuffer glowBoxes;   // 24 bytes per box (VkAabbPositionsKHR), null without
        final ByteBuffer glowRecords; // GLOW_RECORD_BYTES per box
        final int glowCount;
        ByteBuffer emitters; // RtEmitters records, null without
        int emitterCount;
        float[] lights; // SkyGlow.collect
        long contentHash;
        long[] partHashes;

        Pending(int x, int y, int z, ByteBuffer positions, ByteBuffer quads, int opaqueQuads, int alphaQuads,
                ByteBuffer glowBoxes, ByteBuffer glowRecords, int glowCount) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.positions = positions;
            this.quads = quads;
            this.opaqueQuads = opaqueQuads;
            this.alphaQuads = alphaQuads;
            this.glowBoxes = glowBoxes;
            this.glowRecords = glowRecords;
            this.glowCount = glowCount;
        }

        void free() {
            MemoryUtil.memFree(positions);
            MemoryUtil.memFree(quads);
            if (glowBoxes != null) MemoryUtil.memFree(glowBoxes);
            if (glowRecords != null) MemoryUtil.memFree(glowRecords);
            if (emitters != null) MemoryUtil.memFree(emitters);
        }
    }

    private final Long2ObjectOpenHashMap<Section> sections = new Long2ObjectOpenHashMap<>();
    /** Sections in the scene per chunk column (x, z): where the real terrain is traced, RtDh leaves DH's copy out. */
    private final Long2IntOpenHashMap columns = new Long2IntOpenHashMap();
    private final Long2ObjectLinkedOpenHashMap<Pending> pending = new Long2ObjectLinkedOpenHashMap<>();

    private RayTracing.Buffer quadIndices;
    private int quadIndexVertexCapacity;

    private long tlas;
    private RayTracing.Buffer tlasStorage;
    private RayTracing.Buffer sectionTable;
    /** int per section around the TLAS origin: section table slot or -1 (see GRID_R / GRID_RY). */
    private RayTracing.Buffer sectionGrid;
    /** World block the TLAS is positioned around (instance translations are relative to it). */
    private int originX, originY, originZ;
    private boolean tlasValid;
    /** Sections were added, replaced or removed since the last TLAS build. */
    private boolean tlasDirty = true;
    /** The TLAS origin moves in steps of this many blocks (rays stay precise for hundreds of blocks around it). */
    private static final int ORIGIN_GRID = 64;
    /** Vertex format has the pack's block ids (Iris's mc_Entity at byte 20). */
    private boolean blockIds;
    /** The TLAS origin moved this frame. */
    private boolean originMoved;

    // Terrain part of the TLAS input, kept on the CPU (entities are appended every frame).
    private ByteBuffer terrainInstances, terrainTable;
    private int terrainInstanceCount, terrainTableCount;

    /** First Distant Horizons instance in the TLAS (the debug view tints DH terrain). */
    int dhFirstInstance() {
        return terrainInstanceCount + 1 + physicsSlotsInTlas;
    }
    // This frame's entities (from Iris's shadow pass, see EntityCapture): one BLAS, released after the frame.
    private long entityBlasAddress;
    private RayTracing.Buffer entityRecords;
    private long[] entityTextureViews = new long[0];
    private int entityQuads;
    /** The TLAS has an active entity instance (its last slot; inactive = reference 0). */
    private boolean entityInstanceInTlas;
    /** The TLAS was fully built with the current terrain instances (later frames only update the entity slot). */
    private boolean tlasUpdatable;
    private boolean loggedFirstEntities;
    private final RtPhysics physics;
    private final RtDh dh;
    private int dhCountInTlas;
    /** Physics slots in the TLAS (instance count changes take a full build) and whether any was active last frame. */
    private int physicsSlotsInTlas;
    private boolean physicsActiveInTlas;
    // The entity BLAS is kept across frames: refit (MODE_UPDATE) while the quad count stays the same, rebuilt in place
    // otherwise; its storage only grows.
    private static final int ENTITY_REFITS_PER_BUILD = 30;
    private long entityBlas;
    private long entityBlasDeviceAddress;
    private RayTracing.Buffer entityBlasStorage;
    private RayTracing.Buffer entityScratch;
    private int entityBlasCapacity;
    private int entityBlasQuads;
    private int entityRefits;
    private int entityRefitFrames, entityBuildFrames;

    // Stats
    private long totalTriangles, totalGlow, totalEmitters;
    private long storageBytes;
    private long builtSinceLog, decodedSinceLog, unchangedSinceLog, reusedSinceLog;
    /** Opacity micromaps since the last log: sections with one, micromap builds, alpha triangles by kind. */
    private long ommSectionsSinceLog, ommBuildsSinceLog, ommOpaqueSinceLog, ommMappedSinceLog, ommUnknownSinceLog;

    // Sections Sodium unloaded stay in the scene for a while: walking back and forth over a chunk border unloads and
    // reloads a whole ring of chunks at the edge of the render distance each time (hundreds of sections), and a
    // reloaded section with the same geometry then keeps its BLAS instead of being built again.
    private static final long PARK_NANOS = 20_000_000_000L;
    private static final int MAX_PARKED = 12_000;
    private final Long2LongOpenHashMap parkedUntil = new Long2LongOpenHashMap();
    private int parkCheck;
    // why sections Sodium re-meshes changed: [new section, quad count, positions, texcoords, colours, materials,
    // within 2 sections of the camera]
    private final long[] changeReasons = new long[7];

    /** Order-independent hashes of the quads' positions, texcoords, colours and materials (for diagnostics). */
    private static long[] partHashes(long posBase, long quadBase, int quads) {
        long[] out = new long[4];
        for (int q = 0; q < quads; q++) {
            long pos = posBase + (long) q * 48, rec = quadBase + (long) q * QUAD_RECORD_BYTES;
            long hp = 1, ht = 2, hc = 3;
            for (int i = 0; i < 12; i++) hp = (hp ^ MemoryUtil.memGetInt(pos + i * 4L)) * 0x100000001B3L;
            for (int i = 0; i < 4; i++) ht = (ht ^ MemoryUtil.memGetInt(rec + i * 4L)) * 0x100000001B3L;
            for (int i = 0; i < 4; i++) hc = (hc ^ MemoryUtil.memGetInt(rec + 16 + i * 4L)) * 0x100000001B3L;
            long hm = (4 ^ MemoryUtil.memGetInt(rec + 32)) * 0x100000001B3L;
            out[0] += mix(hp);
            out[1] += mix(ht);
            out[2] += mix(hc);
            out[3] += mix(hm);
        }
        return out;
    }

    private static long mix(long h) {
        h ^= h >>> 29;
        h *= 0xBF58476D1CE4E5B9L;
        return h ^ h >>> 32;
    }

    /** Order-independent hash of a section's quads (positions + records). */
    private static long contentHash(long posBase, long quadBase, int quads, int opaqueQuads) {
        long sum = 0, xor = 0;
        for (int q = 0; q < quads; q++) {
            long h = q < opaqueQuads ? 0x9E3779B97F4A7C15L : 0x632BE59BD9B4E019L;
            long pos = posBase + (long) q * 48, rec = quadBase + (long) q * QUAD_RECORD_BYTES;
            for (int i = 0; i < 12; i++) h = (h ^ MemoryUtil.memGetInt(pos + i * 4L)) * 0x100000001B3L;
            for (int i = 0; i < QUAD_RECORD_BYTES / 4; i++) h = (h ^ MemoryUtil.memGetInt(rec + i * 4L)) * 0x100000001B3L;
            h ^= h >>> 29;
            h *= 0xBF58476D1CE4E5B9L;
            h ^= h >>> 32;
            sum += h;
            xor ^= h * 0x94D049BB133111EBL;
        }
        return sum * 31 + xor + quads;
    }
    private long lastLog = System.currentTimeMillis();
    private boolean loggedFirstSection, loggedFirstTlas;

    RtScene(RayTracing rt) {
        this.rt = rt;
        this.compaction = new BlasCompaction(rt);
        this.physics = new RtPhysics(rt, this);
        this.dh = new RtDh(rt, this);
    }

    // ---- input from Sodium ------------------------------------------------------------------------

    /** meshes[0] = solid pass, meshes[1] = cutout pass, meshes[2] = translucent pass (any may be null). */
    void updateSection(int sx, int sy, int sz, ByteBuffer[] meshes, int[] vertexCounts) {
        long t = CpuTimer.start();
        try {
            updateSection0(sx, sy, sz, meshes, vertexCounts);
        } finally {
            CpuTimer.add(CpuTimer.SECTION_INPUT, t);
        }
    }

    private void updateSection0(int sx, int sy, int sz, ByteBuffer[] meshes, int[] vertexCounts) {
        long key = key(sx, sy, sz);
        int passes = meshes.length;
        int[] vertices = new int[passes], strides = new int[passes], quadCounts = new int[passes];
        long[] sources = new long[passes];
        int totalVertices = 0;
        boolean ids = true;
        for (int i = 0; i < passes; i++) {
            vertices[i] = usableVertices(meshes[i], vertexCounts[i]);
            if (vertices[i] == 0) continue;
            strides[i] = meshes[i].remaining() / vertexCounts[i];
            sources[i] = MemoryUtil.memAddress(meshes[i]);
            quadCounts[i] = vertices[i] / 4;
            totalVertices += vertices[i];
            ids &= strides[i] >= BLOCK_ID_OFFSET + 4;
        }
        Pending old = pending.remove(key);
        if (old != null) old.free();
        boolean wasParked = parkedUntil.remove(key) != parkedUntil.defaultReturnValue();
        if (totalVertices == 0) {
            removeSectionNow(key);
            return;
        }
        int solid = vertices[0], cutout = passes > 1 ? vertices[1] : 0, translucent = passes > 2 ? vertices[2] : 0;
        int solidStride = strides[0], cutoutStride = passes > 1 ? strides[1] : 0;

        // Solid-pass small light sources go with the alpha quads (GI rays skip them, shadow rays don't); cutout and
        // translucent quads are all alpha quads.
        int opaqueQuads = 0;
        for (int q = 0; q < quadCounts[0]; q++) if (material(sources[0] + (long) q * 4 * strides[0], ids, false) != PackMaterials.GLOW_SOURCE) opaqueQuads++;
        int totalQuads = totalVertices / 4;

        ByteBuffer positions = MemoryUtil.memAlloc(totalQuads * 4 * 12);
        ByteBuffer quads = MemoryUtil.memAlloc(totalQuads * QUAD_RECORD_BYTES + OCCUPANCY_BYTES);
        int[] occupancy = new int[OCCUPANCY_BYTES / 4];
        long posBase = MemoryUtil.memAddress(positions), quadBase = MemoryUtil.memAddress(quads);
        int opaqueCursor = 0, alphaCursor = opaqueQuads;
        IntOpenHashSet glowKeys = null;
        RtEmitters emitters = null;
        ByteBuffer glowBoxes = null, glowRecords = null;
        int glowCount = 0;
        java.util.List<float[]> glowGroups = new ArrayList<>(); // light sources: mean quad centre, id, colour, mid texcoord
        float groupX = 0, groupY = 0, groupZ = 0;
        int groupN = 0, groupId = 0, groupColour = 0, groupMid = 0;

        for (int pass = 0; pass < passes; pass++) {
            int count = quadCounts[pass];
            int stride = strides[pass];
            long src = sources[pass];
            for (int q = 0; q < count; q++) {
                long quadSrc = src + (long) q * 4 * stride;
                int material = material(quadSrc, ids, pass == 2);
                int slot = pass == 0 && material != PackMaterials.GLOW_SOURCE ? opaqueCursor++ : alphaCursor++;
                long pos = posBase + (long) slot * 48, rec = quadBase + (long) slot * QUAD_RECORD_BYTES;
                float cx = 0, cy = 0, cz = 0;
                for (int v = 0; v < 4; v++) {
                    long vp = quadSrc + (long) v * stride;
                    decodePosition(vp, pos + v * 12L);
                    cx += MemoryUtil.memGetFloat(pos + v * 12L);
                    cy += MemoryUtil.memGetFloat(pos + v * 12L + 4);
                    cz += MemoryUtil.memGetFloat(pos + v * 12L + 8);
                    MemoryUtil.memPutInt(rec + v * 4L, MemoryUtil.memGetInt(vp + TEXCOORD_OFFSET));
                    MemoryUtil.memPutInt(rec + 16 + v * 4L, MemoryUtil.memGetInt(vp + COLOR_OFFSET));
                }
                MemoryUtil.memPutInt(rec + 32, material);
                // (small light sources: their block only, below - a wall torch reaches 1/16 into the wall, which made the
                // light cache keep a cell inside the wall that sees the torch and leaks its light into the room)
                if (material != PackMaterials.PASS_THROUGH && material != PackMaterials.GLOW_SOURCE) markOccupancy(occupancy, pos, cx / 4, cy / 4, cz / 4);
                if (RtEmitters.emits(material)) {
                    if (emitters == null) emitters = new RtEmitters();
                    emitters.add(material, ids ? PackMaterials.blockIdFromVertex(MemoryUtil.memGetInt(quadSrc + BLOCK_ID_OFFSET)) : -1, pos, rec);
                }
                // Small light sources: one light box per source, in the block holding the middle of all its quads
                // (Sodium writes a block's quads one after another). A single quad's centre can lie in the next
                // block: a wall torch's stick reaches 1/16 into the wall, which put a second box inside the wall
                // block and let the torch shine through it.
                int glowId = material == PackMaterials.GLOW_SOURCE && ids ? PackMaterials.blockIdFromVertex(MemoryUtil.memGetInt(quadSrc + BLOCK_ID_OFFSET)) : -1;
                if (groupN > 0 && (material != PackMaterials.GLOW_SOURCE || glowId != groupId
                        || Math.abs(cx / 4 - groupX / groupN) > 0.75f || Math.abs(cy / 4 - groupY / groupN) > 0.75f
                        || Math.abs(cz / 4 - groupZ / groupN) > 0.75f)) {
                    glowGroups.add(new float[]{groupX / groupN, groupY / groupN, groupZ / groupN, Float.intBitsToFloat(groupId), Float.intBitsToFloat(groupColour), Float.intBitsToFloat(groupMid)});
                    groupN = 0;
                }
                if (material == PackMaterials.GLOW_SOURCE) {
                    if (groupN == 0) {
                        groupX = groupY = groupZ = 0;
                        groupId = glowId;
                        groupColour = MemoryUtil.memGetInt(quadSrc + COLOR_OFFSET);
                        groupMid = midTexcoord(rec);
                    }
                    groupX += cx / 4;
                    groupY += cy / 4;
                    groupZ += cz / 4;
                    groupN++;
                }
            }
            if (groupN > 0) {
                glowGroups.add(new float[]{groupX / groupN, groupY / groupN, groupZ / groupN, Float.intBitsToFloat(groupId), Float.intBitsToFloat(groupColour), Float.intBitsToFloat(groupMid)});
                groupN = 0;
            }
        }
        for (float[] g : glowGroups) {
            int bx = (int) Math.floor(g[0]), by = (int) Math.floor(g[1]), bz = (int) Math.floor(g[2]);
            int boxKey = ((bx + 16) & 63) | ((by + 16) & 63) << 6 | ((bz + 16) & 63) << 12;
            if (bx >= 0 && by >= 0 && bz >= 0 && bx <= 15 && by <= 15 && bz <= 15) {
                int bit = bx + bz * 16 + by * 256;
                occupancy[bit >>> 5] |= 1 << (bit & 31);
            }
            if (glowKeys == null) {
                glowKeys = new IntOpenHashSet();
                glowBoxes = MemoryUtil.memAlloc(64 * 24);
                glowRecords = MemoryUtil.memAlloc(64 * GLOW_RECORD_BYTES);
            }
            if (!glowKeys.add(boxKey)) continue;
            if (glowCount * 24 >= glowBoxes.capacity()) {
                glowBoxes = MemoryUtil.memRealloc(glowBoxes, glowBoxes.capacity() * 2);
                glowRecords = MemoryUtil.memRealloc(glowRecords, glowRecords.capacity() * 2);
            }
            long box = MemoryUtil.memAddress(glowBoxes) + glowCount * 24L;
            MemoryUtil.memPutFloat(box, bx);
            MemoryUtil.memPutFloat(box + 4, by);
            MemoryUtil.memPutFloat(box + 8, bz);
            MemoryUtil.memPutFloat(box + 12, bx + 1);
            MemoryUtil.memPutFloat(box + 16, by + 1);
            MemoryUtil.memPutFloat(box + 20, bz + 1);
            long r = MemoryUtil.memAddress(glowRecords) + (long) glowCount * GLOW_RECORD_BYTES;
            MemoryUtil.memPutInt(r, Float.floatToRawIntBits(g[3]));
            MemoryUtil.memPutInt(r + 4, Float.floatToRawIntBits(g[5]));
            MemoryUtil.memPutInt(r + 8, Float.floatToRawIntBits(g[4]));
            MemoryUtil.memPutInt(r + 12, boxKey); // box min corner, section-relative, +16 per axis, 6 bits each
            glowCount++;
        }
        long occ = quadBase + (long) totalQuads * QUAD_RECORD_BYTES;
        for (int i = 0; i < occupancy.length; i++) MemoryUtil.memPutInt(occ + i * 4L, occupancy[i]);
        blockIds |= ids;
        // Sodium rebuilds sections whose geometry did not change (seen: hundreds per second while walking around in
        // one place). Same quads as the section already in the scene (in any order): keep its BLAS.
        long hash = contentHash(posBase, quadBase, totalQuads, opaqueQuads);
        // the opacity micromaps come from the block atlas: after a reload, unchanged quads still need new ones
        if (rt.opacity != null && totalQuads > opaqueQuads) {
            rt.opacity.refreshAtlas();
            hash = mix(hash ^ (0x51ED27L * (rt.opacity.generation() + 1)));
        }
        Section current = sections.get(key);
        if (current != null && current.contentHash == hash) {
            MemoryUtil.memFree(positions);
            MemoryUtil.memFree(quads);
            if (glowBoxes != null) MemoryUtil.memFree(glowBoxes);
            if (glowRecords != null) MemoryUtil.memFree(glowRecords);
            if (wasParked) reusedSinceLog++; else unchangedSinceLog++;
            return;
        }
        ByteBuffer emitterRecords = emitters != null ? emitters.build() : null;
        long[] parts = partHashes(posBase, quadBase, totalQuads);
        if (current == null || current.partHashes == null) changeReasons[0]++;
        else {
            if (current.quadCount != totalQuads) changeReasons[1]++;
            for (int i = 0; i < 4; i++) if (current.partHashes[i] != parts[i]) changeReasons[2 + i]++;
        }
        {
            Vec3 cam = Minecraft.getInstance().gameRenderer.mainCamera().position();
            if (Math.abs(sx - ((int) Math.floor(cam.x) >> 4)) <= 2 && Math.abs(sy - ((int) Math.floor(cam.y) >> 4)) <= 2
                    && Math.abs(sz - ((int) Math.floor(cam.z) >> 4)) <= 2) changeReasons[6]++;
        }
        Pending next = new Pending(sx, sy, sz, positions, quads, opaqueQuads, totalQuads - opaqueQuads, glowBoxes, glowRecords, glowCount);
        next.contentHash = hash;
        next.partHashes = parts;
        next.emitters = emitterRecords;
        next.emitterCount = emitterRecords != null ? emitterRecords.capacity() / RtEmitters.RECORD_BYTES : 0;
        next.lights = SkyGlow.collect(glowBoxes, glowCount, emitterRecords);
        pending.put(key, next);
        decodedSinceLog++;
        if (!loggedFirstSection) {
            loggedFirstSection = true;
            RTBridge.LOGGER.info("[RTBridge] Ray tracing: receiving terrain from Sodium (first section {} {} {}: {} solid + {} cutout + {} translucent vertices, vertex stride {}/{}, block ids: {})",
                    sx, sy, sz, solid, cutout, translucent, solidStride, cutoutStride, ids);
        }
    }

    /**
     * Marks the air-side block of a quad: the pack's light cache only updates air cells next to a surface (cells inside
     * blocks stay zero). Minecraft / Sodium quads are wound so that cross(v1 - v0, v2 - v0) points out of the face.
     * Quads inside a block (plants, torches) mark that block.
     */
    private static void markOccupancy(int[] bits, long pos, float cx, float cy, float cz) {
        float ax = MemoryUtil.memGetFloat(pos + 12) - MemoryUtil.memGetFloat(pos), ay = MemoryUtil.memGetFloat(pos + 16) - MemoryUtil.memGetFloat(pos + 4),
                az = MemoryUtil.memGetFloat(pos + 20) - MemoryUtil.memGetFloat(pos + 8);
        float bx = MemoryUtil.memGetFloat(pos + 24) - MemoryUtil.memGetFloat(pos), by = MemoryUtil.memGetFloat(pos + 28) - MemoryUtil.memGetFloat(pos + 4),
                bz = MemoryUtil.memGetFloat(pos + 32) - MemoryUtil.memGetFloat(pos + 8);
        float nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx;
        float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (len < 1e-8f) return;
        float e = 0.05f / len;
        int x = (int) Math.floor(cx + nx * e), y = (int) Math.floor(cy + ny * e), z = (int) Math.floor(cz + nz * e);
        if (x < 0 || y < 0 || z < 0 || x > 15 || y > 15 || z > 15) return;
        int bit = x + z * 16 + y * 256;
        bits[bit >>> 5] |= 1 << (bit & 31);
    }

    private static int material(long quadSrc, boolean ids, boolean translucent) {
        if (!ids) return translucent ? PackMaterials.PASS_THROUGH : PackMaterials.ORDINARY;
        int id = PackMaterials.blockIdFromVertex(MemoryUtil.memGetInt(quadSrc + BLOCK_ID_OFFSET));
        if (translucent && (id == 8 || id == 9)) return PackMaterials.PASS_THROUGH; // water: rays pass, as before
        return PackMaterials.voxelMaterial(id);
    }

    /** Average of the quad's four packed texture coordinates, packed the same way (u | v << 16, 15 bits each). */
    private static int midTexcoord(long rec) {
        int u = 0, v = 0;
        for (int i = 0; i < 4; i++) {
            int t = MemoryUtil.memGetInt(rec + i * 4L);
            u += t & 0x7FFF;
            v += (t >>> 16) & 0x7FFF;
        }
        return (u / 4) | (v / 4) << 16;
    }

    /** Whole quads of a mesh with a recognisable layout (stride from byte size / vertex count). */
    private static int usableVertices(ByteBuffer mesh, int count) {
        if (mesh == null || count < 4) return 0;
        int stride = mesh.remaining() / count;
        if (stride < TEXCOORD_OFFSET + 4 || mesh.remaining() % count != 0) return 0;
        return count - count % 4;
    }

    private static void decodePosition(long p, long d) {
        int hi = MemoryUtil.memGetInt(p), lo = MemoryUtil.memGetInt(p + 4);
        int x = ((hi & 0x3FF) << 10) | (lo & 0x3FF);
        int y = (((hi >>> 10) & 0x3FF) << 10) | ((lo >>> 10) & 0x3FF);
        int z = (((hi >>> 20) & 0x3FF) << 10) | ((lo >>> 20) & 0x3FF);
        MemoryUtil.memPutFloat(d, x * POSITION_SCALE + POSITION_OFFSET);
        MemoryUtil.memPutFloat(d + 4, y * POSITION_SCALE + POSITION_OFFSET);
        MemoryUtil.memPutFloat(d + 8, z * POSITION_SCALE + POSITION_OFFSET);
    }

    /** Sodium unloaded the section: it leaves the scene after {@link #PARK_NANOS} unless it comes back. */
    void removeSection(int sx, int sy, int sz) {
        long key = key(sx, sy, sz);
        Pending p = pending.remove(key);
        if (p != null) p.free();
        if (!sections.containsKey(key)) return;
        if (parkedUntil.size() >= MAX_PARKED) {
            removeSectionNow(key);
            return;
        }
        parkedUntil.put(key, System.nanoTime() + PARK_NANOS);
    }

    /** Unloaded sections nobody brought back in time leave the scene (checked every 30 frames). */
    private void expireParked() {
        if (parkedUntil.isEmpty() || ++parkCheck < 30) return;
        parkCheck = 0;
        long now = System.nanoTime();
        var it = parkedUntil.long2LongEntrySet().fastIterator();
        while (it.hasNext()) {
            var e = it.next();
            if (e.getLongValue() - now <= 0) {
                long key = e.getLongKey();
                it.remove();
                removeSectionNow(key);
            }
        }
    }

    private void removeSectionNow(long key) {
        parkedUntil.remove(key);
        Pending p = pending.remove(key);
        if (p != null) p.free();
        Section s = sections.remove(key);
        SkyGlow.remove(key);
        if (s != null) {
            columnRemoved(s.x, s.z);
            retireSection(s);
            tlasDirty = true;
        }
    }

    void clear() {
        for (Pending p : pending.values()) p.free();
        pending.clear();
        for (Section s : sections.values()) retireSection(s);
        sections.clear();
        compaction.cancelAll();
        SkyGlow.clear();
        columns.clear();
        parkedUntil.clear();
        tlasValid = false;
        tlasDirty = true;
    }

    private void retireSection(Section s) {
        totalTriangles -= s.triangles;
        totalGlow -= s.glowCount;
        totalEmitters -= s.emitterCount;
        storageBytes -= s.bytes();
        long blas = s.blas, glowBlas = s.glowBlas;
        RayTracing.Buffer storage = s.storage, quads = s.quads, glowStorage = s.glowStorage, glowRecords = s.glowRecords;
        long micromap = s.micromap;
        RayTracing.Buffer micromapStorage = s.micromapStorage;
        rt.retire(() -> {
            vkDestroyAccelerationStructureKHR(rt.vk, blas, null);
            rt.destroyBuffer(storage);
            rt.destroyBuffer(quads);
            if (micromapStorage != null) { // (after the BLAS that refers to it)
                EXTOpacityMicromap.vkDestroyMicromapEXT(rt.vk, micromap, null);
                rt.destroyBuffer(micromapStorage);
            }
            if (glowStorage != null) {
                vkDestroyAccelerationStructureKHR(rt.vk, glowBlas, null);
                rt.destroyBuffer(glowStorage);
                rt.destroyBuffer(glowRecords);
            }
        });
    }

    // ---- per frame ------------------------------------------------------------------------------------

    void frame(VkCommandBuffer cb) {
        updateOrigin();
        long t = CpuTimer.start();
        expireParked();
        compaction.run(cb);
        buildPendingSections(cb);
        CpuTimer.add(CpuTimer.SCENE_SECTIONS, t);
        GpuProfiler.mark("  RT scene: entity BLAS");
        t = CpuTimer.start();
        buildEntities(cb);
        CpuTimer.add(CpuTimer.SCENE_ENTITIES, t);
        GpuProfiler.mark("  RT scene: physics objects");
        t = CpuTimer.start();
        physics.frame(cb, originX, originY, originZ);
        CpuTimer.add(CpuTimer.SCENE_PHYSICS, t);
        GpuProfiler.mark("  RT scene: Distant Horizons");
        dh.frame(cb, originX, originY, originZ);
        rt.finishUploads(cb); // (records of sections / Distant Horizons built this frame -> the RT passes)
        GpuProfiler.mark("  RT scene: TLAS");
        t = CpuTimer.start();
        buildTlas(cb);
        CpuTimer.add(CpuTimer.SCENE_TLAS, t);
    }

    private void updateOrigin() {
        Vec3 cam = Minecraft.getInstance().gameRenderer.mainCamera().position();
        int ox = (int) Math.floor(cam.x / ORIGIN_GRID) * ORIGIN_GRID;
        int oy = (int) Math.floor(cam.y / ORIGIN_GRID) * ORIGIN_GRID;
        int oz = (int) Math.floor(cam.z / ORIGIN_GRID) * ORIGIN_GRID;
        originMoved = ox != originX || oy != originY || oz != originZ;
        originX = ox;
        originY = oy;
        originZ = oz;
    }

    /**
     * This frame's entities as one BLAS (a single non-opaque geometry: the shadow rays alpha-test every quad). All of
     * its buffers are released once the GPU has finished the frame.
     */
    private void buildEntities(VkCommandBuffer cb) {
        entityBlasAddress = 0;
        entityRecords = null;
        entityTextureViews = new long[0];
        entityQuads = 0;
        EntityCapture.Frame f = EntityCapture.take();
        if (f == null) return;
        try {
            if (f.quadCount == 0) return;
            int quads = f.quadCount;
            ensureQuadIndices(quads * 4);
            long copyStart = CpuTimer.start();
            float dx = (float) (f.camX - originX), dy = (float) (f.camY - originY), dz = (float) (f.camZ - originZ);
            RayTracing.Buffer vb = rt.pooledBuffer((long) quads * 48, VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, true);
            long src = MemoryUtil.memAddress(f.positions), dst = vb.mapped();
            for (long i = 0, n = (long) quads * 4; i < n; i++) {
                MemoryUtil.memPutFloat(dst + i * 12, MemoryUtil.memGetFloat(src + i * 12) + dx);
                MemoryUtil.memPutFloat(dst + i * 12 + 4, MemoryUtil.memGetFloat(src + i * 12 + 4) + dy);
                MemoryUtil.memPutFloat(dst + i * 12 + 8, MemoryUtil.memGetFloat(src + i * 12 + 8) + dz);
            }
            rt.flush(vb);
            RayTracing.Buffer records = rt.pooledBuffer((long) quads * QUAD_RECORD_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true);
            MemoryUtil.memCopy(MemoryUtil.memAddress(f.quads), records.mapped(), (long) quads * QUAD_RECORD_BYTES);
            rt.flush(records);
            CpuTimer.add(CpuTimer.ENTITY_COPY, copyStart);

            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkAccelerationStructureGeometryKHR.Buffer geometry = VkAccelerationStructureGeometryKHR.calloc(1, stack);
                setTriangles(geometry.get(0), vb.address(), quads * 4, false);
                int flags = VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_BUILD_BIT_KHR | VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_UPDATE_BIT_KHR
                        | (RayTracing.positionFetch ? VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_DATA_ACCESS_BIT_KHR : 0);
                VkAccelerationStructureBuildGeometryInfoKHR.Buffer info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack);
                info.get(0).sType$Default().type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR).flags(flags)
                        .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR).pGeometries(geometry).geometryCount(1);
                // refit while the quad count stays the same (same entities, moved/animated); rebuild now and then so the
                // tree does not degrade as entities walk around
                boolean refit = entityBlas != 0 && quads == entityBlasQuads && entityRefits < ENTITY_REFITS_PER_BUILD;
                if (!refit) {
                    if (quads > entityBlasCapacity) {
                        int capacity = Math.max(quads + quads / 2, 1024);
                        VkAccelerationStructureBuildSizesInfoKHR sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack).sType$Default();
                        vkGetAccelerationStructureBuildSizesKHR(rt.vk, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, info.get(0), stack.ints(capacity * 2), sizes);
                        freeEntityBlas();
                        entityBlasStorage = rt.createBuffer(sizes.accelerationStructureSize(), VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, false);
                        entityBlas = createAs(stack, entityBlasStorage, VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR);
                        entityScratch = rt.createBuffer(Math.max(sizes.buildScratchSize(), sizes.updateScratchSize()) + rt.scratchAlignment,
                                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false);
                        entityBlasCapacity = capacity;
                        entityBlasDeviceAddress = asAddress(stack, entityBlas);
                    }
                    entityBlasQuads = quads;
                    entityRefits = 0;
                } else {
                    entityRefits++;
                    info.get(0).mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_UPDATE_KHR).srcAccelerationStructure(entityBlas);
                }
                // last frame's TLAS build and ray queries read this BLAS, and the scratch buffer is reused
                // (only compute shaders trace rays: waiting for fragment work would stall on this frame's gbuffers)
                memoryBarrier(cb, KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR | VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR | VK_ACCESS_SHADER_READ_BIT,
                        KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                        VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR | VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR);
                // timing: the barrier above is in "entity BLAS", the build / refit itself in its own segment
                GpuProfiler.mark(refit ? "  RT scene: entity refit" : "  RT scene: entity rebuild");
                info.get(0).dstAccelerationStructure(entityBlas).scratchData().deviceAddress(align(entityScratch.address(), rt.scratchAlignment));
                VkAccelerationStructureBuildRangeInfoKHR range = VkAccelerationStructureBuildRangeInfoKHR.calloc(stack).primitiveCount(quads * 2);
                long cmdStart = CpuTimer.start();
                vkCmdBuildAccelerationStructuresKHR(cb, info, stack.pointers(range.address()));
                CpuTimer.add(CpuTimer.ENTITY_CMD, cmdStart);
                entityBlasAddress = entityBlasDeviceAddress;
                if (refit) entityRefitFrames++; else entityBuildFrames++;
                rt.recycle(vb);
                rt.recycle(records);
            }
            entityRecords = records;
            entityTextureViews = f.textureViews;
            entityQuads = quads;
            memoryBarrier(cb, KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                    VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
                    KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                    VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR);
            if (!loggedFirstEntities) {
                loggedFirstEntities = true;
                RTBridge.LOGGER.info("[RTBridge] Ray tracing: first entity BLAS ({} quads, {} textures)", quads, f.textureViews.length);
            }
        } finally {
            f.free();
        }
    }

    private void buildPendingSections(VkCommandBuffer cb) {
        if (pending.isEmpty()) return;
        List<Pending> batch = new ArrayList<>();
        int triangles = 0;
        int maxVertices = 0;
        Iterator<Pending> it = pending.values().iterator();
        while (it.hasNext() && batch.size() < MAX_BUILDS_PER_FRAME && triangles < MAX_TRIANGLES_PER_FRAME) {
            Pending p = it.next();
            it.remove();
            batch.add(p);
            triangles += (p.opaqueQuads + p.alphaQuads) * 2;
            maxVertices = Math.max(maxVertices, Math.max(p.opaqueQuads, p.alphaQuads) * 4);
        }
        ensureQuadIndices(maxVertices);

        int n = batch.size();
        // Opacity micromaps for the alpha quads (RtOpacity, RTX 40 series and newer): classified on the CPU, built just
        // before the BLASes that use them. Sections whose alpha triangles all stay UNKNOWN get none (no use).
        RtOpacity.SectionMaps[] maps = new RtOpacity.SectionMaps[n];
        if (rt.opacity != null && rt.opacity.refreshAtlas()) {
            for (int i = 0; i < n; i++) {
                Pending p = batch.get(i);
                if (p.alphaQuads == 0) continue;
                RtOpacity.SectionMaps m = rt.opacity.classifySection(MemoryUtil.memAddress(p.quads), p.opaqueQuads, p.alphaQuads);
                if (m != null && (m.hasMicromap() || m.opaqueTriangles > 0)) maps[i] = m;
            }
        }
        // per section: usage counts of its micromap build, then of its BLAS geometry
        VkMicromapUsageEXT.Buffer ommUsages = VkMicromapUsageEXT.calloc(2 * n * (RtOpacity.LEVEL_CAP + 1));
        VkAccelerationStructureTrianglesOpacityMicromapEXT.Buffer ommGeometries = VkAccelerationStructureTrianglesOpacityMicromapEXT.calloc(n);
        // Per-build structs live on the heap: a full batch is larger than LWJGL's thread-local stack.
        // Build i: triangles of section i; build n + k: glow boxes of the k-th section that has some.
        VkAccelerationStructureGeometryKHR.Buffer geometries = VkAccelerationStructureGeometryKHR.calloc(3 * n);
        VkAccelerationStructureBuildGeometryInfoKHR.Buffer infos = VkAccelerationStructureBuildGeometryInfoKHR.calloc(2 * n);
        VkAccelerationStructureBuildRangeInfoKHR.Buffer ranges = VkAccelerationStructureBuildRangeInfoKHR.calloc(3 * n);
        PointerBuffer rangePointers = MemoryUtil.memAllocPointer(2 * n);
        List<RayTracing.Buffer> inputs = new ArrayList<>();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkAccelerationStructureBuildSizesInfoKHR sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack).sType$Default();
            Section[] built = new Section[n];
            long[] scratchOffsets = new long[2 * n];
            long scratchTotal = 0;
            int builds = 0;
            // (compactable: a section's BLAS is copied into a smaller buffer once its compacted size is known)
            int flags = VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR | VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_COMPACTION_BIT_KHR
                    | (RayTracing.positionFetch ? VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_DATA_ACCESS_BIT_KHR : 0);

            long[] micromaps = new long[n];
            RayTracing.Buffer[] micromapStorages = new RayTracing.Buffer[n];
            buildMicromaps(cb, stack, maps, ommUsages, micromaps, micromapStorages);

            // all build inputs (vertex positions, glow boxes, micromap indices) of the batch in one pooled buffer
            long inputBytes = 0;
            for (int i = 0; i < n; i++) {
                Pending p = batch.get(i);
                inputBytes += align((long) (p.opaqueQuads + p.alphaQuads) * 48, 256) + align((long) p.glowCount * 24, 256)
                        + (maps[i] != null ? align((long) p.alphaQuads * 2 * 4, 256) : 0);
            }
            RayTracing.Buffer input = rt.pooledBuffer(inputBytes, VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, true);
            inputs.add(input);
            long inputOffset = 0;
            for (int i = 0; i < n; i++) {
                Pending p = batch.get(i);
                int quadCount = p.opaqueQuads + p.alphaQuads;
                long vbOffset = inputOffset;
                inputOffset += align((long) quadCount * 48, 256);
                MemoryUtil.memCopy(MemoryUtil.memAddress(p.positions), input.mapped() + vbOffset, (long) quadCount * 48);
                long vbAddress = input.address() + vbOffset;

                Section s = new Section(p.x, p.y, p.z);
                s.contentHash = p.contentHash;
                s.partHashes = p.partHashes;
                s.quadCount = quadCount;
                long recordBytes = (long) quadCount * QUAD_RECORD_BYTES + OCCUPANCY_BYTES;
                // (in VRAM: shaders read it on every hit)
                s.quads = rt.createDeviceBuffer(recordBytes + (long) p.emitterCount * RtEmitters.RECORD_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
                rt.upload(cb, s.quads, 0, MemoryUtil.memAddress(p.quads), recordBytes);
                if (p.emitterCount > 0)
                    rt.upload(cb, s.quads, recordBytes, MemoryUtil.memAddress(p.emitters), (long) p.emitterCount * RtEmitters.RECORD_BYTES);
                s.emitterCount = p.emitterCount;
                s.opaqueQuads = p.opaqueQuads;
                s.occupancyOffset = (long) quadCount * QUAD_RECORD_BYTES;

                int geometryCount = 0;
                int[] primitiveCounts = new int[2];
                if (p.opaqueQuads > 0) {
                    setTriangles(geometries.get(3 * i), vbAddress, p.opaqueQuads * 4, true);
                    ranges.get(3 * i).primitiveCount(p.opaqueQuads * 2);
                    primitiveCounts[geometryCount++] = p.opaqueQuads * 2;
                }
                if (p.alphaQuads > 0) {
                    VkAccelerationStructureGeometryKHR alpha = geometries.get(3 * i + geometryCount);
                    setTriangles(alpha, vbAddress + p.opaqueQuads * 48L, p.alphaQuads * 4, false);
                    RtOpacity.SectionMaps m = maps[i];
                    if (m != null) {
                        long indexOffset = inputOffset;
                        inputOffset += align((long) p.alphaQuads * 2 * 4, 256);
                        MemoryUtil.memIntBuffer(input.mapped() + indexOffset, m.indices.length).put(m.indices);
                        VkAccelerationStructureTrianglesOpacityMicromapEXT omm = ommGeometries.get(i).sType$Default()
                                .indexType(VK_INDEX_TYPE_UINT32).indexStride(4).baseTriangle(0).micromap(micromaps[i]);
                        omm.indexBuffer().deviceAddress(input.address() + indexOffset);
                        int k = usageCounts(ommUsages, 2 * i + 1, m.trianglesPerLevel);
                        if (k > 0) omm.pUsageCounts(VkMicromapUsageEXT.create(ommUsages.get((2 * i + 1) * (RtOpacity.LEVEL_CAP + 1)).address(), k));
                        omm.usageCountsCount(k);
                        alpha.geometry().triangles().pNext(omm.address());
                        s.micromap = micromaps[i];
                        s.micromapStorage = micromapStorages[i];
                        ommSectionsSinceLog++;
                        ommOpaqueSinceLog += m.opaqueTriangles;
                        ommMappedSinceLog += m.indices.length - m.opaqueTriangles - m.unknownTriangles;
                        ommUnknownSinceLog += m.unknownTriangles;
                    }
                    ranges.get(3 * i + geometryCount).primitiveCount(p.alphaQuads * 2);
                    primitiveCounts[geometryCount++] = p.alphaQuads * 2;
                }

                VkAccelerationStructureBuildGeometryInfoKHR info = infos.get(builds).sType$Default()
                        .type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR).flags(flags)
                        .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
                        .pGeometries(VkAccelerationStructureGeometryKHR.create(geometries.get(3 * i).address(), geometryCount))
                        .geometryCount(geometryCount);
                vkGetAccelerationStructureBuildSizesKHR(rt.vk, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, info,
                        java.util.Arrays.copyOf(primitiveCounts, geometryCount), sizes);
                s.storage = rt.createBuffer(sizes.accelerationStructureSize(), VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, false);
                s.blas = createAs(stack, s.storage, VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR);
                s.blasAddress = asAddress(stack, s.blas);
                s.triangles = quadCount * 2;
                info.dstAccelerationStructure(s.blas);
                scratchOffsets[builds] = scratchTotal;
                scratchTotal += align(sizes.buildScratchSize(), rt.scratchAlignment);
                rangePointers.put(builds, ranges.get(3 * i).address());
                builds++;

                if (p.glowCount > 0) {
                    long boxesOffset = inputOffset;
                    inputOffset += align((long) p.glowCount * 24, 256);
                    MemoryUtil.memCopy(MemoryUtil.memAddress(p.glowBoxes), input.mapped() + boxesOffset, (long) p.glowCount * 24);
                    s.glowRecords = rt.createDeviceBuffer((long) p.glowCount * GLOW_RECORD_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
                    rt.upload(cb, s.glowRecords, 0, MemoryUtil.memAddress(p.glowRecords), (long) p.glowCount * GLOW_RECORD_BYTES);
                    s.glowCount = p.glowCount;

                    VkAccelerationStructureGeometryKHR g = geometries.get(3 * i + 2);
                    g.sType$Default().geometryType(VK_GEOMETRY_TYPE_AABBS_KHR).flags(VK_GEOMETRY_NO_DUPLICATE_ANY_HIT_INVOCATION_BIT_KHR);
                    g.geometry().aabbs().sType$Default().stride(24).data().deviceAddress(input.address() + boxesOffset);
                    ranges.get(3 * i + 2).primitiveCount(p.glowCount);
                    VkAccelerationStructureBuildGeometryInfoKHR glowInfo = infos.get(builds).sType$Default()
                            .type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR).flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                            .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
                            .pGeometries(VkAccelerationStructureGeometryKHR.create(g.address(), 1)).geometryCount(1);
                    vkGetAccelerationStructureBuildSizesKHR(rt.vk, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, glowInfo,
                            new int[]{p.glowCount}, sizes);
                    s.glowStorage = rt.createBuffer(sizes.accelerationStructureSize(), VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, false);
                    s.glowBlas = createAs(stack, s.glowStorage, VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR);
                    s.glowBlasAddress = asAddress(stack, s.glowBlas);
                    glowInfo.dstAccelerationStructure(s.glowBlas);
                    scratchOffsets[builds] = scratchTotal;
                    scratchTotal += align(sizes.buildScratchSize(), rt.scratchAlignment);
                    rangePointers.put(builds, ranges.get(3 * i + 2).address());
                    builds++;
                }
                s.lights = p.lights;
                p.free();
                built[i] = s;
            }

            rt.flush(input);
            RayTracing.Buffer scratch = rt.pooledBuffer(scratchTotal + rt.scratchAlignment, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false);
            long scratchBase = align(scratch.address(), rt.scratchAlignment);
            for (int i = 0; i < builds; i++) infos.get(i).scratchData().deviceAddress(scratchBase + scratchOffsets[i]);
            infos.limit(builds);
            rangePointers.limit(builds);
            vkCmdBuildAccelerationStructuresKHR(cb, infos, rangePointers);
            rt.recycle(scratch);
            for (RayTracing.Buffer b : inputs) rt.recycle(b);

            for (Section s : built) {
                Section old = sections.put(key(s.x, s.y, s.z), s);
                SkyGlow.put(key(s.x, s.y, s.z), s.x, s.y, s.z, s.lights); // its lights under the open sky
                if (old != null) retireSection(old);
                else columns.addTo(columnKey(s.x, s.z), 1);
                totalTriangles += s.triangles;
                totalGlow += s.glowCount;
                totalEmitters += s.emitterCount;
                storageBytes += s.bytes();
            }
            builtSinceLog += n;
            tlasDirty = true;
            builtBatch = built;
        } finally {
            geometries.free();
            infos.free();
            ranges.free();
            MemoryUtil.memFree(rangePointers);
            ommUsages.free();
            ommGeometries.free();
        }
        // BLAS writes -> TLAS build reads (and the compacted size query)
        memoryBarrier(cb, KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
                KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR);
        if (builtBatch != null) {
            queryCompactedSizes(cb, builtBatch);
            builtBatch = null;
        }
    }

    // ---- BLAS compaction ----------------------------------------------------------------------------------

    /** Section BLAS compaction (see {@link BlasCompaction}; Distant Horizons has its own). */
    private final BlasCompaction compaction;
    private Section[] builtBatch;

    /** After a build batch: its sections' BLASes are copied into their compacted size once the GPU is done with it. */
    private void queryCompactedSizes(VkCommandBuffer cb, Section[] built) {
        long[] handles = new long[built.length];
        for (int i = 0; i < built.length; i++) handles[i] = built[i].blas;
        compaction.query(cb, handles, (copyCb, sizes) -> {
            boolean copied = false;
            for (int i = 0; i < built.length; i++) {
                Section s = built[i];
                long size = sizes[i];
                // replaced or removed since (that BLAS is retired already), or too little to gain
                if (sections.get(key(s.x, s.y, s.z)) != s || s.blas != handles[i] || size <= 0 || size > s.storage.size() * 9 / 10) continue;
                RayTracing.Buffer storage = rt.createBuffer(size, VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, false);
                long blas = compaction.copyCompacted(copyCb, s.blas, storage, 0, size);
                long oldBlas = s.blas;
                RayTracing.Buffer oldStorage = s.storage;
                // (last frame's TLAS still points at it: gone once this frame is done)
                rt.retire(() -> {
                    vkDestroyAccelerationStructureKHR(rt.vk, oldBlas, null);
                    rt.destroyBuffer(oldStorage);
                });
                storageBytes += storage.size() - oldStorage.size();
                compaction.savedBytesSinceLog += oldStorage.size() - storage.size();
                compaction.compactedSinceLog++;
                s.blas = blas;
                s.storage = storage;
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    s.blasAddress = asAddress(stack, blas);
                }
                copied = true;
            }
            if (copied) tlasDirty = true; // new BLAS addresses
            return copied;
        });
    }

    /**
     * Records the micromap builds of the batch's sections that have per-micro-triangle data ({@link RtOpacity}), and the
     * barrier to the BLAS builds that read them. Fills micromaps / storages per batch index (0 / null for the others).
     */
    private void buildMicromaps(VkCommandBuffer cb, MemoryStack stack, RtOpacity.SectionMaps[] maps, VkMicromapUsageEXT.Buffer usages,
                                long[] micromaps, RayTracing.Buffer[] storages) {
        int n = maps.length, count = 0;
        long inputBytes = 256; // (room to align the start: triangle arrays and data must sit at multiples of 256)
        for (RtOpacity.SectionMaps m : maps) {
            if (m == null || !m.hasMicromap()) continue;
            count++;
            inputBytes += align((long) m.levels.length * 8, 256) + align(m.data.length, 256);
        }
        if (count == 0) return;
        RayTracing.Buffer input = rt.pooledBuffer(inputBytes, EXTOpacityMicromap.VK_BUFFER_USAGE_MICROMAP_BUILD_INPUT_READ_ONLY_BIT_EXT, true);
        VkMicromapBuildInfoEXT.Buffer infos = VkMicromapBuildInfoEXT.calloc(count);
        try {
            long base = align(input.address(), 256), mappedBase = input.mapped() + (base - input.address());
            long[] scratchOffsets = new long[count];
            long scratchTotal = 0, offset = 0;
            int b = 0;
            for (int i = 0; i < n; i++) {
                RtOpacity.SectionMaps m = maps[i];
                if (m == null || !m.hasMicromap()) continue;
                long triangleOffset = offset;
                offset += align((long) m.levels.length * 8, 256);
                long dataOffset = offset;
                offset += align(m.data.length, 256);
                // VkMicromapTriangleEXT: data offset (4 bytes), subdivision level (2), format (2)
                long tp = mappedBase + triangleOffset;
                for (int e = 0; e < m.levels.length; e++, tp += 8) {
                    MemoryUtil.memPutInt(tp, m.offsets[e]);
                    MemoryUtil.memPutShort(tp + 4, (short) m.levels[e]);
                    MemoryUtil.memPutShort(tp + 6, (short) EXTOpacityMicromap.VK_OPACITY_MICROMAP_FORMAT_4_STATE_EXT);
                }
                MemoryUtil.memByteBuffer(mappedBase + dataOffset, m.data.length).put(m.data);
                int k = usageCounts(usages, 2 * i, m.entriesPerLevel);
                VkMicromapBuildInfoEXT info = infos.get(b).sType$Default()
                        .type(EXTOpacityMicromap.VK_MICROMAP_TYPE_OPACITY_MICROMAP_EXT)
                        .flags(EXTOpacityMicromap.VK_BUILD_MICROMAP_PREFER_FAST_TRACE_BIT_EXT)
                        .mode(EXTOpacityMicromap.VK_BUILD_MICROMAP_MODE_BUILD_EXT)
                        .pUsageCounts(VkMicromapUsageEXT.create(usages.get(2 * i * (RtOpacity.LEVEL_CAP + 1)).address(), k))
                        .usageCountsCount(k)
                        .triangleArrayStride(8);
                info.data().deviceAddress(base + dataOffset);
                info.triangleArray().deviceAddress(base + triangleOffset);
                try (MemoryStack frame = stack.push()) {
                    VkMicromapBuildSizesInfoEXT sizes = VkMicromapBuildSizesInfoEXT.calloc(frame).sType$Default();
                    EXTOpacityMicromap.vkGetMicromapBuildSizesEXT(rt.vk, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, info, sizes);
                    RayTracing.Buffer storage = rt.createBuffer(sizes.micromapSize(), EXTOpacityMicromap.VK_BUFFER_USAGE_MICROMAP_STORAGE_BIT_EXT, false);
                    LongBuffer out = frame.mallocLong(1);
                    int result = EXTOpacityMicromap.vkCreateMicromapEXT(rt.vk, VkMicromapCreateInfoEXT.calloc(frame).sType$Default()
                            .buffer(storage.handle()).offset(0).size(sizes.micromapSize())
                            .type(EXTOpacityMicromap.VK_MICROMAP_TYPE_OPACITY_MICROMAP_EXT), null, out);
                    if (result != VK_SUCCESS) rt.destroyBuffer(storage);
                    RayTracing.check(result, "vkCreateMicromapEXT");
                    micromaps[i] = out.get(0);
                    storages[i] = storage;
                    info.dstMicromap(micromaps[i]);
                    scratchOffsets[b] = scratchTotal;
                    scratchTotal += align(Math.max(sizes.buildScratchSize(), 1), rt.scratchAlignment);
                }
                b++;
            }
            rt.flush(input);
            RayTracing.Buffer scratch = rt.pooledBuffer(scratchTotal + rt.scratchAlignment, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false);
            long scratchBase = align(scratch.address(), rt.scratchAlignment);
            for (int j = 0; j < count; j++) infos.get(j).scratchData().deviceAddress(scratchBase + scratchOffsets[j]);
            EXTOpacityMicromap.vkCmdBuildMicromapsEXT(cb, infos);
            rt.recycle(scratch);
            rt.recycle(input);
            ommBuildsSinceLog += count;
            // micromap writes -> the BLAS builds that read them
            try (MemoryStack frame = stack.push()) {
                VkMemoryBarrier2.Buffer mb = VkMemoryBarrier2.calloc(1, frame).sType$Default()
                        .srcStageMask(EXTOpacityMicromap.VK_PIPELINE_STAGE_2_MICROMAP_BUILD_BIT_EXT)
                        .srcAccessMask(EXTOpacityMicromap.VK_ACCESS_2_MICROMAP_WRITE_BIT_EXT)
                        .dstStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR)
                        .dstAccessMask(EXTOpacityMicromap.VK_ACCESS_2_MICROMAP_READ_BIT_EXT);
                VkDependencyInfo dependency = VkDependencyInfo.calloc(frame).sType$Default().pMemoryBarriers(mb);
                if (cb.getCapabilities().vkCmdPipelineBarrier2 != 0) VK13.vkCmdPipelineBarrier2(cb, dependency);
                else KHRSynchronization2.vkCmdPipelineBarrier2KHR(cb, dependency);
            }
        } finally {
            infos.free();
        }
    }

    /** Writes the non-zero per-level counts (4-state) into slot group {@code group} of {@code usages}; returns how many. */
    private static int usageCounts(VkMicromapUsageEXT.Buffer usages, int group, int[] perLevel) {
        int k = 0, first = group * (RtOpacity.LEVEL_CAP + 1);
        for (int level = 0; level < perLevel.length; level++) {
            if (perLevel[level] == 0) continue;
            usages.get(first + k++).count(perLevel[level]).subdivisionLevel(level)
                    .format(EXTOpacityMicromap.VK_OPACITY_MICROMAP_FORMAT_4_STATE_EXT);
        }
        return k;
    }

    void setTriangles(VkAccelerationStructureGeometryKHR g, long vertexAddress, int vertices, boolean opaque) {
        g.sType$Default().geometryType(VK_GEOMETRY_TYPE_TRIANGLES_KHR).flags(opaque ? VK_GEOMETRY_OPAQUE_BIT_KHR : 0);
        g.geometry().triangles().sType$Default()
                .vertexFormat(VK_FORMAT_R32G32B32_SFLOAT).vertexStride(12).maxVertex(vertices - 1)
                .indexType(VK_INDEX_TYPE_UINT32);
        g.geometry().triangles().vertexData().deviceAddress(vertexAddress);
        g.geometry().triangles().indexData().deviceAddress(quadIndices.address());
    }

    private void buildTlas(VkCommandBuffer cb) {
        boolean terrainChanged = !tlasValid || tlasDirty || originMoved;
        boolean entities = entityBlasAddress != 0;
        boolean physicsActive = physics.count() > 0;
        int physicsSlots = physics.capacity();
        // Nothing changed: last frame's TLAS (and its section table) is still right.
        boolean dhChanged = dh.changed();
        int dhCount = dh.count();
        if (!terrainChanged && !entities && !entityInstanceInTlas && !physicsActive && !physicsActiveInTlas && physicsSlots == physicsSlotsInTlas
                && !dhChanged) return;
        // Only the entities changed: refit the TLAS in place (an instance must not switch between active and
        // inactive in an update, so entities appearing / disappearing take a full build).
        boolean update = !terrainChanged && tlasUpdatable && entities == entityInstanceInTlas && physicsSlots == physicsSlotsInTlas
                && !dhChanged && dhCount == dhCountInTlas;
        tlasDirty = false;
        int n = sections.size();
        if (n == 0) {
            tlasValid = false;
            tlasUpdatable = false;
            entityInstanceInTlas = false;
            return;
        }
        if (terrainChanged || terrainInstances == null) buildTerrainInput();

        // the entity slot is always there (inactive without entities), so the instance count stays the same
        // Distant Horizons' containers follow the physics slots
        int instancesCount = terrainInstanceCount + 1 + physicsSlots + dhCount;
        int tableCount = terrainTableCount + 1 + physicsSlots + dhCount;
        RayTracing.Buffer instances = rt.pooledBuffer((long) instancesCount * INSTANCE_SIZE,
                VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, true);
        RayTracing.Buffer table = rt.pooledBuffer((long) tableCount * TABLE_ENTRY_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true);
        MemoryUtil.memCopy(MemoryUtil.memAddress(terrainInstances), instances.mapped(), (long) terrainInstanceCount * INSTANCE_SIZE);
        MemoryUtil.memCopy(MemoryUtil.memAddress(terrainTable), table.mapped(), (long) terrainTableCount * TABLE_ENTRY_BYTES);
        // entity positions are already relative to the origin; custom index = the table slot after the sections
        putInstance(instances.mapped() + (long) terrainInstanceCount * INSTANCE_SIZE, 0f, 0f, 0f, MASK_ENTITY, terrainTableCount,
                entities ? entityBlasAddress : 0L);
        {
            long t = table.mapped() + (long) terrainTableCount * TABLE_ENTRY_BYTES;
            MemoryUtil.memPutLong(t, entities ? entityRecords.address() : 0L);
            MemoryUtil.memPutInt(t + 8, 0);
            MemoryUtil.memPutInt(t + 12, 0);
            MemoryUtil.memPutLong(t + 16, 0L);
            MemoryUtil.memPutLong(t + 24, 0L);
            MemoryUtil.memPutLong(t + 32, 0L);
            MemoryUtil.memPutLong(t + 40, 0L);
        }
        entityInstanceInTlas = entities;
        // Physics Mod objects: their slots follow the entity slot (instances and table entries)
        physics.writeInstances(instances.mapped() + (long) (terrainInstanceCount + 1) * INSTANCE_SIZE,
                table.mapped() + (long) (terrainTableCount + 1) * TABLE_ENTRY_BYTES, terrainTableCount + 1);
        physicsSlotsInTlas = physicsSlots;
        physicsActiveInTlas = physicsActive;
        dh.writeInstances(instances.mapped() + (long) (terrainInstanceCount + 1 + physicsSlots) * INSTANCE_SIZE,
                table.mapped() + (long) (terrainTableCount + 1 + physicsSlots) * TABLE_ENTRY_BYTES, terrainTableCount + 1 + physicsSlots);
        dhCountInTlas = dhCount;
        rt.flush(instances);
        rt.flush(table);
        rt.recycle(instances);
        if (sectionTable != null) rt.recycle(sectionTable); // shaders read it until the TLAS is rebuilt
        sectionTable = table;

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkAccelerationStructureGeometryKHR.Buffer geometry = VkAccelerationStructureGeometryKHR.calloc(1, stack);
            geometry.get(0).sType$Default().geometryType(VK_GEOMETRY_TYPE_INSTANCES_KHR);
            geometry.get(0).geometry().instances().sType$Default().arrayOfPointers(false);
            geometry.get(0).geometry().instances().data().deviceAddress(instances.address());

            VkAccelerationStructureBuildGeometryInfoKHR.Buffer info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack);
            info.get(0).sType$Default().type(VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR)
                    .flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR | VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_UPDATE_BIT_KHR)
                    .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR).pGeometries(geometry).geometryCount(1);
            VkAccelerationStructureBuildSizesInfoKHR sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack).sType$Default();
            vkGetAccelerationStructureBuildSizesKHR(rt.vk, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, info.get(0), stack.ints(instancesCount), sizes);
            if (update && tlasStorage == null) update = false;

            if (!update && (tlasStorage == null || tlasStorage.size() < sizes.accelerationStructureSize())) {
                if (tlasStorage != null) {
                    long oldTlas = tlas;
                    RayTracing.Buffer oldStorage = tlasStorage;
                    rt.retire(() -> {
                        vkDestroyAccelerationStructureKHR(rt.vk, oldTlas, null);
                        rt.destroyBuffer(oldStorage);
                    });
                }
                long size = sizes.accelerationStructureSize() + sizes.accelerationStructureSize() / 2; // headroom
                tlasStorage = rt.createBuffer(size, VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, false);
                tlas = createAs(stack, tlasStorage, VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR);
            }
            long scratchSize = update ? sizes.updateScratchSize() : sizes.buildScratchSize();
            RayTracing.Buffer scratch = rt.pooledBuffer(scratchSize + rt.scratchAlignment, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false);
            if (update) info.get(0).mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_UPDATE_KHR).srcAccelerationStructure(tlas);
            info.get(0).dstAccelerationStructure(tlas).scratchData().deviceAddress(align(scratch.address(), rt.scratchAlignment));

            // Last frame's ray queries are done reading the TLAS before it is rebuilt in place.
            // Only compute shaders (and AS builds) read it: no wait for this frame's gbuffer drawing.
            memoryBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                    VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR,
                    KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR);
            VkAccelerationStructureBuildRangeInfoKHR range = VkAccelerationStructureBuildRangeInfoKHR.calloc(stack).primitiveCount(instancesCount);
            vkCmdBuildAccelerationStructuresKHR(cb, info, stack.pointers(range.address()));
            rt.recycle(scratch);
        }
        // TLAS ready for ray queries in compute / fragment shaders.
        memoryBarrier(cb, KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR | VK_ACCESS_SHADER_READ_BIT);
        tlasValid = true;
        tlasUpdatable = true;
    }

    /** Terrain instances, section table and lookup grid (only when sections change or the origin moves). */
    private void buildTerrainInput() {
        int n = sections.size();
        int glowSections = 0;
        for (Section s : sections.values()) if (s.glowCount > 0) glowSections++;
        int count = n + glowSections;
        if (terrainInstances == null || terrainInstances.capacity() < count * INSTANCE_SIZE) {
            if (terrainInstances != null) MemoryUtil.memFree(terrainInstances);
            terrainInstances = MemoryUtil.memAlloc((count + count / 4 + 64) * INSTANCE_SIZE);
        }
        if (terrainTable == null || terrainTable.capacity() < n * TABLE_ENTRY_BYTES) {
            if (terrainTable != null) MemoryUtil.memFree(terrainTable);
            terrainTable = MemoryUtil.memAlloc((n + n / 4 + 64) * TABLE_ENTRY_BYTES);
        }
        long gridEntries = (2L * GRID_R + 1) * (2L * GRID_R + 1) * (2L * GRID_RY + 1);
        RayTracing.Buffer grid = rt.pooledBuffer(gridEntries * 4, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true);
        long g = grid.mapped();
        MemoryUtil.memSet(g, 0xFF, gridEntries * 4); // -1: no section
        long p = MemoryUtil.memAddress(terrainInstances), t = MemoryUtil.memAddress(terrainTable);
        int index = 0;
        for (Section s : sections.values()) {
            float tx = s.x * 16 - originX, ty = s.y * 16 - originY, tz = s.z * 16 - originZ;
            putInstance(p, tx, ty, tz, MASK_TRIANGLES, index, s.blasAddress);
            p += INSTANCE_SIZE;
            if (s.glowCount > 0) {
                putInstance(p, tx, ty, tz, MASK_GLOW, index, s.glowBlasAddress);
                p += INSTANCE_SIZE;
            }
            MemoryUtil.memPutLong(t, s.quads.address());
            MemoryUtil.memPutInt(t + 8, s.opaqueQuads);
            MemoryUtil.memPutInt(t + 12, s.glowCount);
            MemoryUtil.memPutLong(t + 16, s.glowRecords != null ? s.glowRecords.address() : 0L);
            MemoryUtil.memPutLong(t + 24, s.quads.address() + s.occupancyOffset);
            MemoryUtil.memPutLong(t + 32, s.quads.address() + s.occupancyOffset + OCCUPANCY_BYTES);
            MemoryUtil.memPutInt(t + 40, s.emitterCount);
            MemoryUtil.memPutInt(t + 44, 0);
            int gx = s.x - (originX >> 4) + GRID_R, gy = s.y - (originY >> 4) + GRID_RY, gz = s.z - (originZ >> 4) + GRID_R;
            if (gx >= 0 && gy >= 0 && gz >= 0 && gx <= 2 * GRID_R && gy <= 2 * GRID_RY && gz <= 2 * GRID_R)
                MemoryUtil.memPutInt(g + 4L * ((gy * (2L * GRID_R + 1) + gz) * (2 * GRID_R + 1) + gx), index);
            t += TABLE_ENTRY_BYTES;
            index++;
        }
        rt.flush(grid);
        if (sectionGrid != null) rt.recycle(sectionGrid);
        sectionGrid = grid;
        terrainInstanceCount = count;
        terrainTableCount = n;
        if (!loggedFirstTlas) {
            loggedFirstTlas = true;
            RTBridge.LOGGER.info("[RTBridge] Ray tracing: first scene built ({} sections, {} with light boxes)", n, glowSections);
        }
    }

    static void putInstance(long p, float tx, float ty, float tz, int mask, int customIndex, long blasAddress) {
        // 3x4 row-major transform: identity rotation + translation
        MemoryUtil.memPutFloat(p, 1f);
        MemoryUtil.memPutFloat(p + 4, 0f);
        MemoryUtil.memPutFloat(p + 8, 0f);
        MemoryUtil.memPutFloat(p + 12, tx);
        MemoryUtil.memPutFloat(p + 16, 0f);
        MemoryUtil.memPutFloat(p + 20, 1f);
        MemoryUtil.memPutFloat(p + 24, 0f);
        MemoryUtil.memPutFloat(p + 28, ty);
        MemoryUtil.memPutFloat(p + 32, 0f);
        MemoryUtil.memPutFloat(p + 36, 0f);
        MemoryUtil.memPutFloat(p + 40, 1f);
        MemoryUtil.memPutFloat(p + 44, tz);
        MemoryUtil.memPutInt(p + 48, (mask << 24) | customIndex); // custom index = section table slot
        MemoryUtil.memPutInt(p + 52, VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR << 24);
        MemoryUtil.memPutLong(p + 56, blasAddress);
    }

    // ---- accessors for consumers --------------------------------------------------------------------

    boolean hasTlas() {
        return tlasValid;
    }

    long tlas() {
        return tlas;
    }

    /** Device address of the section table (TABLE_ENTRY_BYTES per instance custom index). */
    long sectionTableAddress() {
        return sectionTable.address();
    }

    long sectionGridAddress() {
        return sectionGrid.address();
    }

    /** Vulkan image views of this frame's entity textures (index = bits 8..15 of an entity quad's material). */
    long[] entityTextureViews() {
        long[] views = new long[EntityCapture.MAX_TEXTURES]; // 0 = unused slot
        System.arraycopy(entityTextureViews, 0, views, 0, Math.min(entityTextureViews.length, RtPhysics.FIRST_TEXTURE_SLOT));
        physics.fillTextures(views);
        return views;
    }

    /** The vertex format carries the pack's block ids (materials, light sources). */
    boolean hasBlockIds() {
        return blockIds;
    }

    int originX() {
        return originX;
    }

    int originY() {
        return originY;
    }

    int originZ() {
        return originZ;
    }

    void logStats() {
        long now = System.currentTimeMillis();
        if (now - lastLog < 15000) return;
        double seconds = (now - lastLog) / 1000.0;
        lastLog = now;
        RTBridge.LOGGER.info("[RTBridge] Ray tracing scene: {} sections, {} M triangles, {} light boxes, {} light-emitting block records, {} MB on the GPU, {} waiting; last {}s: {} sections decoded, {} built, {} unchanged (skipped), {} reloaded and reused ({} unloaded ones kept); entity BLAS {} refits / {} builds ({} quads, room for {}); {}",
                sections.size(), String.format("%.2f", totalTriangles / 1e6) + " (+" + entityQuads * 2 + " entity)", totalGlow, totalEmitters, storageBytes / (1024 * 1024), pending.size(),
                Math.round(seconds), decodedSinceLog, builtSinceLog, unchangedSinceLog, reusedSinceLog, parkedUntil.size(), entityRefitFrames, entityBuildFrames, entityQuads, entityBlasCapacity, physics.stats() + "; " + dh.stats() + "; " + HeldLights.stats());
        decodedSinceLog = builtSinceLog = unchangedSinceLog = reusedSinceLog = 0;
        if (rt.opacity != null && ommSectionsSinceLog > 0) {
            long all = ommOpaqueSinceLog + ommMappedSinceLog + ommUnknownSinceLog;
            RTBridge.LOGGER.info("[RTBridge] Opacity micromaps, last {}s: {} sections ({} micromap builds), alpha triangles {}% solid, {}% mapped, {}% left to the shader; {}",
                    Math.round(seconds), ommSectionsSinceLog, ommBuildsSinceLog, all > 0 ? 100 * ommOpaqueSinceLog / all : 0,
                    all > 0 ? 100 * ommMappedSinceLog / all : 0, all > 0 ? 100 * ommUnknownSinceLog / all : 0, rt.opacity.stats());
        }
        ommSectionsSinceLog = ommBuildsSinceLog = ommOpaqueSinceLog = ommMappedSinceLog = ommUnknownSinceLog = 0;
        RTBridge.LOGGER.info("[RTBridge] Ray tracing memory: {}", rt.memoryStats());
        String compacted = compaction.takeStats();
        if (compacted != null) RTBridge.LOGGER.info("[RTBridge] BLAS compaction (sections), last {}s: {}", Math.round(seconds), compacted);
        if (changeReasons[1] + changeReasons[2] + changeReasons[3] + changeReasons[4] + changeReasons[5] + changeReasons[0] > 0)
            RTBridge.LOGGER.info("[RTBridge] Re-meshed sections, what changed: {} new, {} quad count, {} positions, {} texcoords, {} colours, {} materials; {} within 2 sections of the camera",
                    changeReasons[0], changeReasons[1], changeReasons[2], changeReasons[3], changeReasons[4], changeReasons[5], changeReasons[6]);
        java.util.Arrays.fill(changeReasons, 0);
        entityRefitFrames = entityBuildFrames = 0;
    }

    // ---- helpers --------------------------------------------------------------------------------------

    /** Shared index buffer: quads (4 vertices) as two triangles 0-1-2, 2-3-0. */
    void ensureQuadIndices(int vertexCount) {
        if (quadIndices != null && quadIndexVertexCapacity >= vertexCount) return;
        int capacity = Math.max(vertexCount, Math.max(quadIndexVertexCapacity * 2, 4096));
        capacity -= capacity % 4;
        if (quadIndices != null) rt.retire(quadIndices);
        int quads = capacity / 4;
        quadIndices = rt.createBuffer((long) quads * 6 * 4, VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, true);
        long p = quadIndices.mapped();
        for (int q = 0; q < quads; q++, p += 24) {
            int b = q * 4;
            MemoryUtil.memPutInt(p, b);
            MemoryUtil.memPutInt(p + 4, b + 1);
            MemoryUtil.memPutInt(p + 8, b + 2);
            MemoryUtil.memPutInt(p + 12, b + 2);
            MemoryUtil.memPutInt(p + 16, b + 3);
            MemoryUtil.memPutInt(p + 20, b);
        }
        rt.flush(quadIndices);
        quadIndexVertexCapacity = capacity;
    }

    long createAs(MemoryStack stack, RayTracing.Buffer storage, int type) {
        VkAccelerationStructureCreateInfoKHR ci = VkAccelerationStructureCreateInfoKHR.calloc(stack).sType$Default()
                .buffer(storage.handle()).offset(0).size(storage.size()).type(type);
        LongBuffer out = stack.mallocLong(1);
        RayTracing.check(vkCreateAccelerationStructureKHR(rt.vk, ci, null, out), "vkCreateAccelerationStructureKHR");
        return out.get(0);
    }

    long asAddress(MemoryStack stack, long as) {
        return vkGetAccelerationStructureDeviceAddressKHR(rt.vk,
                VkAccelerationStructureDeviceAddressInfoKHR.calloc(stack).sType$Default().accelerationStructure(as));
    }

    static void memoryBarrier(VkCommandBuffer cb, int srcStage, int srcAccess, int dstStage, int dstAccess) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkMemoryBarrier.Buffer mb = VkMemoryBarrier.calloc(1, stack).sType$Default().srcAccessMask(srcAccess).dstAccessMask(dstAccess);
            vkCmdPipelineBarrier(cb, srcStage, dstStage, 0, mb, null, null);
        }
    }

    static long align(long value, long alignment) {
        return (value + alignment - 1) / alignment * alignment;
    }

    /** The scene traces real (vanilla) terrain in this chunk column. */
    boolean hasColumn(int chunkX, int chunkZ) {
        return columns.get(columnKey(chunkX, chunkZ)) > 0;
    }

    private void columnRemoved(int x, int z) {
        long k = columnKey(x, z);
        if (columns.addTo(k, -1) <= 1) columns.remove(k);
    }

    private static long columnKey(int x, int z) {
        return (long) x << 32 | (z & 0xFFFFFFFFL);
    }

    private static long key(int x, int y, int z) {
        return ((long) x & 0x3FFFFF) << 42 | ((long) y & 0xFFFFF) << 22 | ((long) z & 0x3FFFFF);
    }

    private void freeEntityBlas() {
        if (entityBlas == 0) return;
        long blas = entityBlas;
        RayTracing.Buffer storage = entityBlasStorage, scratch = entityScratch;
        rt.retire(() -> {
            vkDestroyAccelerationStructureKHR(rt.vk, blas, null);
            rt.destroyBuffer(storage);
            rt.destroyBuffer(scratch);
        });
        entityBlas = 0;
        entityBlasStorage = entityScratch = null;
        entityBlasCapacity = 0;
        entityBlasQuads = 0;
    }

    /** Dimension change: every section and Distant Horizons BLAS goes now (they belong to the old dimension). */
    long gpuBytes() {
        return storageBytes + dh.gpuBytes();
    }

    void freeForDimensionChange() {
        clear();
        dh.destroy();
    }

    void destroy() {
        clear();
        physics.destroy();
        dh.destroy();
        if (entityBlas != 0) {
            vkDestroyAccelerationStructureKHR(rt.vk, entityBlas, null);
            rt.destroyBuffer(entityBlasStorage);
            rt.destroyBuffer(entityScratch);
            entityBlas = 0;
        }
        if (terrainInstances != null) MemoryUtil.memFree(terrainInstances);
        if (terrainTable != null) MemoryUtil.memFree(terrainTable);
        terrainInstances = terrainTable = null;
        if (sectionTable != null) {
            rt.destroyBuffer(sectionTable);
            sectionTable = null;
        }
        if (sectionGrid != null) {
            rt.destroyBuffer(sectionGrid);
            sectionGrid = null;
        }
        if (tlasStorage != null) {
            vkDestroyAccelerationStructureKHR(rt.vk, tlas, null);
            rt.destroyBuffer(tlasStorage);
            tlasStorage = null;
        }
        if (quadIndices != null) {
            rt.destroyBuffer(quadIndices);
            quadIndices = null;
        }
    }
}
