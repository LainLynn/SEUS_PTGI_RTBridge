package dev.rtbridge;

import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.KHRAccelerationStructure;
import org.lwjgl.vulkan.VkAccelerationStructureBuildGeometryInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureBuildRangeInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureBuildSizesInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureCreateInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureGeometryKHR;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static org.lwjgl.vulkan.KHRAccelerationStructure.*;
import static org.lwjgl.vulkan.KHRRayTracingPositionFetch.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_DATA_ACCESS_BIT_KHR;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Distant Horizons' terrain in the RT scene ({@link DhCapture}): opaque BLASes per DH render container (built once,
 * in batches), TLAS instances for the containers DH draws, with the terrain mask (every ray that sees terrain sees it).
 * Quads carry their vertex colours (material {@link #MATERIAL_DH}): the ray traced passes shade DH hits with them,
 * like the DH renderer. Containers beyond rtDhDistance are left out.
 *
 * Where the scene has the real (vanilla) terrain, DH's coarse copy of it must stay out (it would double the terrain).
 * Vanilla terrain covers whole chunk columns, and Sodium draws a circle of them, so a container near the vanilla area
 * (within {@link #ZONE_MARGIN_CHUNKS} of the render distance square) is built split: one BLAS per chunk column (cell),
 * and each frame a cell goes into the TLAS only if the scene has no vanilla section in its column
 * ({@link RtScene#hasColumn}). Leaving such containers out whole cut distant hills off at the containers' edges.
 * Containers farther away are one BLAS.
 */
final class RtDh {
    static final int MATERIAL_DH = 253;
    // (CPU: decoding ~250k quads took 15-50 ms in one frame while flying around: spread out)
    private static final int MAX_BUILD_QUADS_PER_FRAME = 40_000;
    private static final int MAX_BUILDS_PER_FRAME = 12;
    private static final int EVICT_AFTER_FRAMES = 1200;
    /** Containers this many chunks around the render distance square are built split by chunk column. */
    private static final int ZONE_MARGIN_CHUNKS = 2;
    /** Wider containers are not split (too many cells): left out whole near vanilla terrain, as before. */
    private static final int MAX_SPLIT_CELLS_PER_AXIS = 32;
    private static final int QUAD_VERTEX_BYTES = 48; // 4 vertices x 3 floats

    private static final class Model {
        DhCapture.Mesh mesh;
        boolean split;
        int cells;
        int[] cellX, cellZ;       // chunk column (split only)
        int[] cellFirst, cellQuads; // quads of each cell in the records buffer (sorted by cell)
        long[] cellBlas, cellBlasAddress;
        RayTracing.Buffer storage, records;
        int quads;
        int lastActive;
        long section;
        boolean orphan; // its container is gone; kept as the stand-in until the section's new container is built
        int orphanSince;
        boolean freed;
    }

    private final RayTracing rt;
    private final RtScene scene;
    private final Map<Object, Model> models = new IdentityHashMap<>();
    /**
     * The newest model per DH section. When DH re-uploads a section (it does so all the time, even with the camera
     * still), the old container closes the frame the new one is drawn, but the new one's BLAS only comes a frame or
     * more later (build budget): until then the old model stays in the TLAS, so the terrain does not blink out of
     * reflections and shadows.
     */
    private final Map<Long, Model> bySection = new HashMap<>();
    private final List<Model> orphans = new ArrayList<>();
    private static final int ORPHAN_MAX_FRAMES = 600;
    // why containers DH draws are not (all) in the TLAS (last frame), and stand-ins in use
    private int lastNoCapture, lastTooWide, lastBeyondRange, lastAwaitingBuild, lastStandIns, lastSplit, lastCoveredCells, lastTracedCells;
    private int frame;

    // the zone around the vanilla terrain (chunks, inclusive) where containers are split, this frame
    private int zoneX0, zoneX1, zoneZ0, zoneZ1;

    // this frame's instances
    private long[] blasAddresses = new long[0], recordAddresses = new long[0];
    private int[] quadCounts = new int[0];
    private float[] offsets = new float[0];
    private int count;
    private long sig;
    private long signature, signatureInTlas = Long.MIN_VALUE;
    private long gpuBytes;
    private int builtSinceLog;
    private long triangles;
    private boolean loggedFirst;

    private final BlasCompaction compaction;
    /** Models built this frame (their compacted sizes are queried after the build). */
    private final List<Model> builtThisFrame = new ArrayList<>();

    RtDh(RayTracing rt, RtScene scene) {
        this.rt = rt;
        this.scene = scene;
        this.compaction = new BlasCompaction(rt);
    }

    /** New BLASes, then this frame's instances (before the TLAS build). */
    void frame(VkCommandBuffer cb, int originX, int originY, int originZ) {
        frame++;
        count = 0;
        boolean on = DhCapture.enabled();
        if (!on) {
            if (!models.isEmpty() || !orphans.isEmpty()) { // (the copies stay: switched back on, they are back without DH re-uploading)
                freeAll();
            }
            signature = 0;
            return;
        }
        List<Object> active = DhCapture.active();
        // models whose container DH closed or rebuilt
        for (Iterator<Map.Entry<Object, Model>> it = models.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Object, Model> e = it.next();
            Model m = e.getValue();
            boolean replaced = DhCapture.mesh(e.getKey()) != m.mesh;
            if (replaced || frame - m.lastActive > EVICT_AFTER_FRAMES) {
                it.remove();
                if (replaced && bySection.get(m.section) == m && frame - m.lastActive <= 1) {
                    m.orphan = true; // was drawn until now: stand-in for its section's next container
                    m.orphanSince = frame;
                    orphans.add(m);
                } else {
                    forget(m);
                }
            }
        }
        // stand-ins no longer needed (replaced by a built model) or unused / too old
        for (Iterator<Model> it = orphans.iterator(); it.hasNext(); ) {
            Model m = it.next();
            boolean current = bySection.get(m.section) == m;
            if (!current || frame - m.lastActive > 2 || frame - m.orphanSince > ORPHAN_MAX_FRAMES) {
                it.remove();
                if (current) bySection.remove(m.section);
                free(m);
            }
        }

        compaction.run(cb); // (before the instances below: they carry the new BLAS addresses)

        Minecraft mc = Minecraft.getInstance();
        Vec3 cam = mc.gameRenderer.mainCamera().position();
        int r = mc.options.getEffectiveRenderDistance() + ZONE_MARGIN_CHUNKS;
        int camChunkX = (int) Math.floor(cam.x) >> 4, camChunkZ = (int) Math.floor(cam.z) >> 4;
        zoneX0 = camChunkX - r;
        zoneX1 = camChunkX + r;
        zoneZ0 = camChunkZ - r;
        zoneZ1 = camChunkZ + r;
        double range = DlssConfig.instance().rtDhDistance;

        List<Object> toBuild = new ArrayList<>();
        List<Boolean> toBuildSplit = new ArrayList<>();
        int buildQuads = 0;
        sig = 1469598103934665603L;
        int noCapture = 0, tooWide = 0, beyondRange = 0, awaiting = 0, standIns = 0, split = 0;
        lastCoveredCells = 0;
        lastTracedCells = 0;
        for (Object container : active) {
            DhCapture.Mesh mesh = DhCapture.mesh(container);
            if (mesh == null) {
                noCapture++;
                continue;
            }
            if (mesh.quads == 0) continue;
            double dx = Math.max(Math.max(mesh.boxMinX - cam.x, cam.x - mesh.boxMaxX), 0);
            double dz = Math.max(Math.max(mesh.boxMinZ - cam.z, cam.z - mesh.boxMaxZ), 0);
            if (dx * dx + dz * dz > range * range) {
                beyondRange++;
                continue;
            }
            boolean inZone = inZone(mesh);
            Model m = models.get(container);
            if (m != null && inZone && !m.split) { // came near the vanilla terrain (the camera moved): rebuilt split
                models.remove(container);
                forget(m);
                m = null;
            }
            if (m == null) {
                if (inZone && !splittable(mesh)) {
                    tooWide++;
                    continue;
                }
                // (a container bigger than the budget still goes, alone)
                if (toBuild.size() < MAX_BUILDS_PER_FRAME && (toBuild.isEmpty() || buildQuads + mesh.quads <= MAX_BUILD_QUADS_PER_FRAME)) {
                    toBuild.add(container);
                    toBuildSplit.add(inZone);
                    buildQuads += mesh.quads;
                }
                awaiting++;
                // in the TLAS from the next frame on; until then the section's previous model, if DH just replaced it
                // (a whole one only away from the vanilla terrain)
                m = bySection.get(mesh.section);
                if (m == null || !m.orphan || (inZone && !m.split)) continue;
                standIns++;
            }
            m.lastActive = frame;
            if (m.split) split++;
            emit(m, originX, originY, originZ);
        }
        lastNoCapture = noCapture;
        lastTooWide = tooWide;
        lastBeyondRange = beyondRange;
        lastAwaitingBuild = awaiting;
        lastStandIns = standIns;
        lastSplit = split;
        sig = (sig ^ originX) * 1099511628211L;
        sig = (sig ^ originY) * 1099511628211L;
        signature = (sig ^ originZ) * 1099511628211L;
        if (!toBuild.isEmpty()) {
            long t = CpuTimer.start();
            buildBatch(cb, toBuild, toBuildSplit);
            CpuTimer.add(CpuTimer.DH_BUILD, t);
            RtScene.memoryBarrier(cb, KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                    VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
                    KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                    VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR);
            if (!builtThisFrame.isEmpty()) {
                queryCompactedSizes(cb, builtThisFrame.toArray(new Model[0]));
                builtThisFrame.clear();
            }
        }
    }

    /** After a build batch: its models' cell BLASes are copied into their compacted size once the GPU is done with it. */
    private void queryCompactedSizes(VkCommandBuffer cb, Model[] built) {
        long[][] originals = new long[built.length][];
        int total = 0;
        for (int i = 0; i < built.length; i++) {
            originals[i] = built[i].cellBlas;
            total += originals[i].length;
        }
        long[] handles = new long[total];
        int k = 0;
        for (long[] cells : originals) for (long blas : cells) handles[k++] = blas;
        compaction.query(cb, handles, (copyCb, sizes) -> {
            boolean copied = false;
            int base = 0;
            for (int i = 0; i < built.length; i++) {
                Model m = built[i];
                int cells = originals[i].length, first = base;
                base += cells;
                if (m.freed || m.cellBlas != originals[i]) continue; // gone, or compacted already
                long bytes = 0;
                boolean known = true;
                for (int c = 0; c < cells; c++) {
                    known &= sizes[first + c] > 0;
                    bytes += RtScene.align(sizes[first + c], 256);
                }
                if (!known || bytes > m.storage.size() * 9 / 10) continue; // too little to gain
                RayTracing.Buffer storage = rt.createBuffer(bytes, VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, false);
                long[] blases = new long[cells], addresses = new long[cells];
                long offset = 0;
                for (int c = 0; c < cells; c++) {
                    long size = sizes[first + c];
                    blases[c] = compaction.copyCompacted(copyCb, m.cellBlas[c], storage, offset, size);
                    try (MemoryStack stack = MemoryStack.stackPush()) {
                        addresses[c] = scene.asAddress(stack, blases[c]);
                    }
                    offset += RtScene.align(size, 256);
                }
                long[] oldBlases = m.cellBlas;
                RayTracing.Buffer oldStorage = m.storage;
                // (last frame's TLAS still points at them: gone once this frame is done)
                rt.retire(() -> {
                    for (long blas : oldBlases) vkDestroyAccelerationStructureKHR(rt.vk, blas, null);
                    rt.destroyBuffer(oldStorage);
                });
                gpuBytes += storage.size() - oldStorage.size();
                compaction.savedBytesSinceLog += oldStorage.size() - storage.size();
                compaction.compactedSinceLog += cells;
                m.cellBlas = blases;
                m.cellBlasAddress = addresses;
                m.storage = storage;
                copied = true;
            }
            return copied;
        });
    }

    private boolean inZone(DhCapture.Mesh mesh) {
        int cx0 = Math.floorDiv(mesh.boxMinX, 16), cx1 = Math.floorDiv(mesh.boxMaxX - 1, 16);
        int cz0 = Math.floorDiv(mesh.boxMinZ, 16), cz1 = Math.floorDiv(mesh.boxMaxZ - 1, 16);
        return cx1 >= zoneX0 && cx0 <= zoneX1 && cz1 >= zoneZ0 && cz0 <= zoneZ1;
    }

    private static boolean splittable(DhCapture.Mesh mesh) {
        return Math.floorDiv(mesh.boxMaxX - 1, 16) - Math.floorDiv(mesh.boxMinX, 16) < MAX_SPLIT_CELLS_PER_AXIS
                && Math.floorDiv(mesh.boxMaxZ - 1, 16) - Math.floorDiv(mesh.boxMinZ, 16) < MAX_SPLIT_CELLS_PER_AXIS;
    }

    /** This frame's instances of a model: all of it, or (split) the cells whose column has no vanilla terrain. */
    private void emit(Model m, int originX, int originY, int originZ) {
        for (int c = 0; c < m.cells; c++) {
            if (m.split && scene.hasColumn(m.cellX[c], m.cellZ[c])) {
                lastCoveredCells++;
                continue;
            }
            if (m.split) lastTracedCells++;
            ensureCapacity(count + 1);
            blasAddresses[count] = m.cellBlasAddress[c];
            recordAddresses[count] = m.records.address() + (long) m.cellFirst[c] * RtScene.QUAD_RECORD_BYTES;
            quadCounts[count] = m.cellQuads[c];
            offsets[count * 3] = m.mesh.minX - originX; // (a stand-in: its own corner, the same section's)
            offsets[count * 3 + 1] = m.mesh.minY - originY;
            offsets[count * 3 + 2] = m.mesh.minZ - originZ;
            sig = (sig ^ m.cellBlasAddress[c]) * 1099511628211L;
            count++;
        }
    }

    /** TLAS instances this frame. */
    int count() {
        return count;
    }

    /** The instance set differs from the one in the TLAS (a full TLAS build). */
    boolean changed() {
        return signature != signatureInTlas;
    }

    /** Writes this frame's instances and their section table entries (custom index = firstTableIndex + i). */
    void writeInstances(long instances, long table, int firstTableIndex) {
        for (int i = 0; i < count; i++) {
            RtScene.putInstance(instances + (long) i * RtScene.INSTANCE_SIZE, offsets[i * 3], offsets[i * 3 + 1], offsets[i * 3 + 2],
                    RtScene.MASK_TRIANGLES, firstTableIndex + i, blasAddresses[i]);
            long t = table + (long) i * RtScene.TABLE_ENTRY_BYTES;
            MemoryUtil.memPutLong(t, recordAddresses[i]);
            MemoryUtil.memPutInt(t + 8, quadCounts[i]); // all opaque: geometry 0
            MemoryUtil.memPutInt(t + 12, 0);
            MemoryUtil.memPutLong(t + 16, 0L);
            MemoryUtil.memPutLong(t + 24, 0L);
            MemoryUtil.memPutLong(t + 32, 0L);
            MemoryUtil.memPutLong(t + 40, 0L);
        }
        signatureInTlas = signature;
    }

    String stats() {
        String s = String.format("Distant Horizons: %d in the TLAS (%d stand-ins for re-uploaded sections; %d containers split by chunk column near "
                        + "the vanilla terrain: %d columns traced, %d left to the vanilla terrain), %d models (%.2f M triangles, %d MB, %d built), "
                        + "%d captured (%d MB); drawn by DH but not traced: %d never captured, %d too wide to split near the vanilla terrain, "
                        + "%d beyond rtDhDistance, %d awaiting a build",
                count, lastStandIns, lastSplit, lastTracedCells, lastCoveredCells, models.size() + orphans.size(), triangles / 1e6,
                gpuBytes / (1024 * 1024), builtSinceLog, DhCapture.meshCount(), DhCapture.capturedBytes() / (1024 * 1024),
                lastNoCapture, lastTooWide, lastBeyondRange, lastAwaitingBuild - lastStandIns);
        builtSinceLog = 0;
        String compacted = compaction.takeStats();
        return compacted != null ? s + ", " + compacted : s;
    }

    long gpuBytes() {
        return gpuBytes;
    }

    private void freeAll() {
        compaction.cancelAll();
        builtThisFrame.clear();
        for (Model m : models.values()) free(m);
        for (Model m : orphans) free(m);
        models.clear();
        orphans.clear();
        bySection.clear();
    }

    void destroy() {
        freeAll();
        if (staging != 0) MemoryUtil.nmemFree(staging);
        staging = 0;
        stagingBytes = 0;
        signature = 0;
    }

    // ---- internals -----------------------------------------------------------------------------------

    /** A model leaves for good (not a stand-in). */
    private void forget(Model m) {
        if (bySection.get(m.section) == m) bySection.remove(m.section);
        free(m);
    }

    private void ensureCapacity(int n) {
        if (blasAddresses.length >= n) return;
        int size = Math.max(Math.max(n, 64), blasAddresses.length * 2);
        blasAddresses = Arrays.copyOf(blasAddresses, size);
        recordAddresses = Arrays.copyOf(recordAddresses, size);
        quadCounts = Arrays.copyOf(quadCounts, size);
        offsets = Arrays.copyOf(offsets, size * 3);
    }

    /** Cells (one, or one per chunk column) of a container about to be built. */
    private static int maxCells(DhCapture.Mesh mesh, boolean split) {
        if (!split) return 1;
        int nx = Math.floorDiv(mesh.boxMaxX - 1, 16) - Math.floorDiv(mesh.boxMinX, 16) + 1;
        int nz = Math.floorDiv(mesh.boxMaxZ - 1, 16) - Math.floorDiv(mesh.boxMinZ, 16) + 1;
        return Math.max(1, nx) * Math.max(1, nz);
    }

    /**
     * BLASes for new containers: one input + one scratch buffer, one build command. A split container's quads are
     * sorted by chunk column (of the quad's centre) and each column gets its own BLAS, all in one storage buffer.
     */
    private void buildBatch(VkCommandBuffer cb, List<Object> containers, List<Boolean> splits) {
        List<Object> keys = new ArrayList<>();
        List<Boolean> keySplits = new ArrayList<>();
        int maxQuads = 0, maxUnits = 0;
        long inputBytes = 0;
        for (int i = 0; i < containers.size(); i++) {
            DhCapture.Mesh mesh = DhCapture.mesh(containers.get(i));
            if (mesh == null) continue;
            maxQuads = Math.max(maxQuads, mesh.quads);
            inputBytes += RtScene.align((long) mesh.quads * QUAD_VERTEX_BYTES, 256);
            maxUnits += maxCells(mesh, splits.get(i));
            keys.add(containers.get(i));
            keySplits.add(splits.get(i));
        }
        if (keys.isEmpty()) return;
        scene.ensureQuadIndices(maxQuads * 4);
        RayTracing.Buffer input = rt.pooledBuffer(inputBytes, VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, true);
        VkAccelerationStructureGeometryKHR.Buffer geometries = VkAccelerationStructureGeometryKHR.calloc(maxUnits);
        VkAccelerationStructureBuildGeometryInfoKHR.Buffer infos = VkAccelerationStructureBuildGeometryInfoKHR.calloc(maxUnits);
        VkAccelerationStructureBuildRangeInfoKHR.Buffer ranges = VkAccelerationStructureBuildRangeInfoKHR.calloc(maxUnits);
        PointerBuffer rangePointers = MemoryUtil.memAllocPointer(maxUnits);
        int n = 0;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkAccelerationStructureBuildSizesInfoKHR sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack).sType$Default();
            long[] scratchOffsets = new long[maxUnits];
            long scratchTotal = 0, offset = 0;
            for (int ki = 0; ki < keys.size(); ki++) {
                Object key = keys.get(ki);
                boolean split = keySplits.get(ki);
                DhCapture.Mesh mesh = DhCapture.mesh(key);
                if (mesh == null) continue;
                int quads = mesh.quads;
                long vb = input.mapped() + offset, vbAddress = input.address() + offset;
                long ta = CpuTimer.start();
                // (in VRAM: shaders read it on every hit)
                RayTracing.Buffer records = rt.createDeviceBuffer((long) quads * RtScene.QUAD_RECORD_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
                CpuTimer.add(CpuTimer.DH_ALLOC, ta);
                long tc = CpuTimer.start();
                Model m = new Model();
                synchronized (mesh) {
                    if (mesh.freed) {
                        rt.destroyBuffer(records);
                        continue;
                    }
                    long src = MemoryUtil.memAddress(mesh.vertices);
                    // the cells and the quad order (sorted by cell)
                    int[] order = null;
                    if (split) {
                        int c0x = Math.floorDiv(mesh.boxMinX, 16), c0z = Math.floorDiv(mesh.boxMinZ, 16);
                        int nx = Math.max(1, Math.floorDiv(mesh.boxMaxX - 1, 16) - c0x + 1);
                        int nz = Math.max(1, Math.floorDiv(mesh.boxMaxZ - 1, 16) - c0z + 1);
                        int[] cellOf = new int[quads];
                        int[] counts = new int[nx * nz];
                        for (int q = 0; q < quads; q++) {
                            long v = src + (long) q * 4 * DhCapture.VERTEX_BYTES;
                            float cxf = 0, czf = 0;
                            for (int c = 0; c < 4; c++) {
                                cxf += MemoryUtil.memGetFloat(v + (long) c * DhCapture.VERTEX_BYTES);
                                czf += MemoryUtil.memGetFloat(v + (long) c * DhCapture.VERTEX_BYTES + 8);
                            }
                            int ix = Math.floorDiv(mesh.minX + (int) Math.floor(cxf * 0.25f), 16) - c0x;
                            int iz = Math.floorDiv(mesh.minZ + (int) Math.floor(czf * 0.25f), 16) - c0z;
                            int cell = Math.clamp(iz, 0, nz - 1) * nx + Math.clamp(ix, 0, nx - 1);
                            cellOf[q] = cell;
                            counts[cell]++;
                        }
                        int cells = 0;
                        for (int k : counts) if (k > 0) cells++;
                        m.cells = cells;
                        m.cellX = new int[cells];
                        m.cellZ = new int[cells];
                        m.cellFirst = new int[cells];
                        m.cellQuads = new int[cells];
                        int[] start = new int[counts.length];
                        int pos = 0, ci = 0;
                        for (int cell = 0; cell < counts.length; cell++) {
                            if (counts[cell] == 0) continue;
                            start[cell] = pos;
                            m.cellX[ci] = c0x + cell % nx;
                            m.cellZ[ci] = c0z + cell / nx;
                            m.cellFirst[ci] = pos;
                            m.cellQuads[ci] = counts[cell];
                            pos += counts[cell];
                            ci++;
                        }
                        order = new int[quads];
                        for (int q = 0; q < quads; q++) order[start[cellOf[q]]++] = q;
                    } else {
                        m.cells = 1;
                        m.cellFirst = new int[]{0};
                        m.cellQuads = new int[]{quads};
                    }
                    // built in ordinary memory, then one sequential copy each: the mapped buffers can be write-combined
                    // (or across the bus), where scattered small writes from interleaved streams are very slow
                    long vbBytes = (long) quads * QUAD_VERTEX_BYTES, recBytes = (long) quads * RtScene.QUAD_RECORD_BYTES;
                    ensureStaging(vbBytes + recBytes);
                    long sv = staging, sr = staging + vbBytes;
                    for (int i = 0; i < quads; i++) {
                        int q = order != null ? order[i] : i;
                        long r = sr + (long) i * RtScene.QUAD_RECORD_BYTES;
                        for (int c = 0; c < 4; c++) {
                            long v = src + (long) (q * 4 + c) * DhCapture.VERTEX_BYTES, p = sv + (long) (i * 4 + c) * 12;
                            MemoryUtil.memCopy(v, p, 12);                                          // x, y, z floats
                            MemoryUtil.memPutInt(r + c * 4L, 0);                                  // no texture
                            MemoryUtil.memPutInt(r + 16 + c * 4L, MemoryUtil.memGetInt(v + 12));   // colour
                        }
                        MemoryUtil.memPutInt(r + 32, MATERIAL_DH);
                    }
                    MemoryUtil.memCopy(sv, vb, vbBytes);
                    rt.upload(cb, records, 0, sr, recBytes);
                }
                CpuTimer.add(CpuTimer.DH_COPY, tc);
                offset += RtScene.align((long) quads * QUAD_VERTEX_BYTES, 256);
                if (!loggedFirst) {
                    loggedFirst = true;
                    Vec3 cam = Minecraft.getInstance().gameRenderer.mainCamera().position();
                    StringBuilder sb = new StringBuilder();
                    for (int v = 0; v < Math.min(8, quads * 4); v++) {
                        long p = staging + v * 12L;
                        sb.append(String.format(" (%.0f %.0f %.0f)", MemoryUtil.memGetFloat(p), MemoryUtil.memGetFloat(p + 4), MemoryUtil.memGetFloat(p + 8)));
                    }
                    RTBridge.LOGGER.info("[RTBridge] Ray tracing: first Distant Horizons section: corner {} {} {}, bounds x {}..{} z {}..{}, {} quads, camera {} {} {}, first vertices (relative to the corner):{}",
                            mesh.minX, mesh.minY, mesh.minZ, mesh.boxMinX, mesh.boxMaxX, mesh.boxMinZ, mesh.boxMaxZ, quads,
                            Math.round(cam.x), Math.round(cam.y), Math.round(cam.z), sb);
                }

                m.mesh = mesh;
                m.split = split;
                m.records = records;
                m.quads = quads;
                m.lastActive = frame;
                m.cellBlas = new long[m.cells];
                m.cellBlasAddress = new long[m.cells];
                // sizes of the cells' BLASes, then one storage buffer for all of them
                long ta2 = CpuTimer.start();
                long[] asOffsets = new long[m.cells], asSizes = new long[m.cells];
                long storageBytes = 0;
                for (int c = 0; c < m.cells; c++) {
                    int u = n + c;
                    scene.setTriangles(geometries.get(u), vbAddress + (long) m.cellFirst[c] * QUAD_VERTEX_BYTES, m.cellQuads[c] * 4, true);
                    infos.get(u).sType$Default().type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
                            .flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR | VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_COMPACTION_BIT_KHR
                                    | (RayTracing.positionFetch ? VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_DATA_ACCESS_BIT_KHR : 0))
                            .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
                            .pGeometries(VkAccelerationStructureGeometryKHR.create(geometries.get(u).address(), 1)).geometryCount(1);
                    vkGetAccelerationStructureBuildSizesKHR(rt.vk, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, infos.get(u),
                            new int[]{m.cellQuads[c] * 2}, sizes);
                    asOffsets[c] = storageBytes;
                    asSizes[c] = sizes.accelerationStructureSize();
                    storageBytes += RtScene.align(asSizes[c], 256);
                    scratchOffsets[u] = scratchTotal;
                    scratchTotal += RtScene.align(sizes.buildScratchSize(), rt.scratchAlignment);
                }
                m.storage = rt.createBuffer(storageBytes, VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, false);
                for (int c = 0; c < m.cells; c++) {
                    int u = n + c;
                    // (its own stack frame per cell: a batch can have hundreds of cells, the thread's MemoryStack is small)
                    try (MemoryStack cellStack = MemoryStack.stackPush()) {
                        VkAccelerationStructureCreateInfoKHR ci = VkAccelerationStructureCreateInfoKHR.calloc(cellStack).sType$Default()
                                .buffer(m.storage.handle()).offset(asOffsets[c]).size(asSizes[c]).type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR);
                        LongBuffer out = cellStack.mallocLong(1);
                        RayTracing.check(vkCreateAccelerationStructureKHR(rt.vk, ci, null, out), "vkCreateAccelerationStructureKHR");
                        m.cellBlas[c] = out.get(0);
                        m.cellBlasAddress[c] = scene.asAddress(cellStack, m.cellBlas[c]);
                    }
                    infos.get(u).dstAccelerationStructure(m.cellBlas[c]);
                    ranges.get(u).primitiveCount(m.cellQuads[c] * 2);
                    rangePointers.put(u, ranges.get(u).address());
                }
                CpuTimer.add(CpuTimer.DH_ALLOC, ta2);
                n += m.cells;
                models.put(key, m);
                builtThisFrame.add(m);
                m.section = mesh.section;
                bySection.put(mesh.section, m); // (a stand-in it replaces is freed by next frame's clean-up)
                gpuBytes += m.storage.size() + records.size();
                triangles += quads * 2L;
                builtSinceLog++;
            }
            long tb = CpuTimer.start();
            if (n > 0) {
                rt.flush(input);
                RayTracing.Buffer scratch = rt.pooledBuffer(scratchTotal + rt.scratchAlignment, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false);
                long scratchBase = RtScene.align(scratch.address(), rt.scratchAlignment);
                for (int i = 0; i < n; i++) infos.get(i).scratchData().deviceAddress(scratchBase + scratchOffsets[i]);
                infos.limit(n);
                rangePointers.limit(n);
                vkCmdBuildAccelerationStructuresKHR(cb, infos, rangePointers);
                rt.recycle(scratch);
            }
            rt.recycle(input);
            CpuTimer.add(CpuTimer.DH_CMD, tb);
        } finally {
            geometries.free();
            infos.free();
            ranges.free();
            MemoryUtil.memFree(rangePointers);
        }
    }

    private long staging;
    private long stagingBytes;

    private void ensureStaging(long bytes) {
        if (stagingBytes >= bytes) return;
        if (staging != 0) MemoryUtil.nmemFree(staging);
        stagingBytes = Math.max(bytes, stagingBytes * 2);
        staging = MemoryUtil.nmemAlloc(stagingBytes);
    }

    private void free(Model m) {
        m.freed = true;
        gpuBytes -= m.storage.size() + m.records.size();
        triangles -= m.quads * 2L;
        long[] blases = m.cellBlas;
        RayTracing.Buffer storage = m.storage, records = m.records;
        rt.retire(() -> {
            for (long blas : blases) vkDestroyAccelerationStructureKHR(rt.vk, blas, null);
            rt.destroyBuffer(storage);
            rt.destroyBuffer(records);
        });
    }
}
