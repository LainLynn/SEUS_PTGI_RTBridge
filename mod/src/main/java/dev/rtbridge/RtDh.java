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

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static org.lwjgl.vulkan.KHRAccelerationStructure.*;
import static org.lwjgl.vulkan.KHRRayTracingPositionFetch.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_DATA_ACCESS_BIT_KHR;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Distant Horizons' terrain in the RT scene ({@link DhCapture}): one opaque BLAS per DH render container (built once,
 * in batches), one TLAS instance per container DH draws, with the terrain mask (every ray that sees terrain sees it).
 * Containers over the vanilla chunks' area are left out (DH draws coarse terrain there too, which would double the
 * real terrain), and so are containers beyond rtDhDistance. Quads carry their vertex colours (material
 * {@link #MATERIAL_DH}): the ray traced passes shade DH hits with them, like the DH renderer.
 */
final class RtDh {
    static final int MATERIAL_DH = 253;
    // (CPU: decoding ~250k quads took 15-50 ms in one frame while flying around: spread out)
    private static final int MAX_BUILD_QUADS_PER_FRAME = 40_000;
    private static final int MAX_BUILDS_PER_FRAME = 12;
    private static final int EVICT_AFTER_FRAMES = 1200;

    private static final class Model {
        DhCapture.Mesh mesh;
        long blas, blasAddress;
        RayTracing.Buffer storage, records;
        int quads;
        int lastActive;
    }

    private final RayTracing rt;
    private final RtScene scene;
    private final Map<Object, Model> models = new IdentityHashMap<>();
    private int frame;

    // this frame's instances
    private long[] blasAddresses = new long[0], recordAddresses = new long[0];
    private int[] quadCounts = new int[0];
    private float[] offsets = new float[0];
    private int count;
    private long signature, signatureInTlas = Long.MIN_VALUE;
    private long gpuBytes;
    private int builtSinceLog;
    private long triangles;
    private boolean loggedFirst;

    RtDh(RayTracing rt, RtScene scene) {
        this.rt = rt;
        this.scene = scene;
    }

    /** New BLASes, then this frame's instances (before the TLAS build). */
    void frame(VkCommandBuffer cb, int originX, int originY, int originZ) {
        frame++;
        count = 0;
        boolean on = DhCapture.enabled();
        if (!on) {
            if (!models.isEmpty()) { // (the copies stay: switched back on, they are back without DH re-uploading)
                for (Model m : models.values()) free(m);
                models.clear();
            }
            signature = 0;
            return;
        }
        List<Object> active = DhCapture.active();
        // models whose container DH closed or rebuilt
        for (Iterator<Map.Entry<Object, Model>> it = models.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Object, Model> e = it.next();
            if (DhCapture.mesh(e.getKey()) != e.getValue().mesh || frame - e.getValue().lastActive > EVICT_AFTER_FRAMES) {
                free(e.getValue());
                it.remove();
            }
        }

        Minecraft mc = Minecraft.getInstance();
        Vec3 cam = mc.gameRenderer.mainCamera().position();
        int r = mc.options.getEffectiveRenderDistance();
        int camChunkX = (int) Math.floor(cam.x) >> 4, camChunkZ = (int) Math.floor(cam.z) >> 4;
        // the vanilla chunks' square (blocks): DH's coarse copy of that terrain stays out
        int vx0 = (camChunkX - r) * 16, vx1 = (camChunkX + r + 1) * 16, vz0 = (camChunkZ - r) * 16, vz1 = (camChunkZ + r + 1) * 16;
        double range = DlssConfig.instance().rtDhDistance;

        List<Object> toBuild = new ArrayList<>();
        int buildQuads = 0;
        long sig = 1469598103934665603L;
        ensureCapacity(active.size());
        for (Object container : active) {
            DhCapture.Mesh mesh = DhCapture.mesh(container);
            if (mesh == null || mesh.quads == 0) continue;
            boolean overVanilla = mesh.boxMaxX >= vx0 && mesh.boxMinX < vx1 && mesh.boxMaxZ >= vz0 && mesh.boxMinZ < vz1;
            if (overVanilla) continue;
            double dx = Math.max(Math.max(mesh.boxMinX - cam.x, cam.x - mesh.boxMaxX), 0);
            double dz = Math.max(Math.max(mesh.boxMinZ - cam.z, cam.z - mesh.boxMaxZ), 0);
            if (dx * dx + dz * dz > range * range) continue;
            Model m = models.get(container);
            if (m == null) {
                // (a container bigger than the budget still goes, alone)
                if (toBuild.size() < MAX_BUILDS_PER_FRAME && (toBuild.isEmpty() || buildQuads + mesh.quads <= MAX_BUILD_QUADS_PER_FRAME)) {
                    toBuild.add(container);
                    buildQuads += mesh.quads;
                }
                continue; // in the TLAS from the next frame on
            }
            m.lastActive = frame;
            blasAddresses[count] = m.blasAddress;
            recordAddresses[count] = m.records.address();
            quadCounts[count] = m.quads;
            offsets[count * 3] = mesh.minX - originX;
            offsets[count * 3 + 1] = mesh.minY - originY;
            offsets[count * 3 + 2] = mesh.minZ - originZ;
            sig = (sig ^ m.blasAddress) * 1099511628211L;
            count++;
        }
        sig = (sig ^ originX) * 1099511628211L;
        sig = (sig ^ originY) * 1099511628211L;
        signature = (sig ^ originZ) * 1099511628211L;
        if (!toBuild.isEmpty()) {
            long t = CpuTimer.start();
            buildBatch(cb, toBuild);
            CpuTimer.add(CpuTimer.DH_BUILD, t);
            RtScene.memoryBarrier(cb, KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                    VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
                    KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                    VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR);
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
        String s = String.format("Distant Horizons: %d in the TLAS, %d BLASes (%.2f M triangles, %d MB, %d built), %d captured (%d MB)",
                count, models.size(), triangles / 1e6, gpuBytes / (1024 * 1024), builtSinceLog, DhCapture.meshCount(),
                DhCapture.capturedBytes() / (1024 * 1024));
        builtSinceLog = 0;
        return s;
    }

    long gpuBytes() {
        return gpuBytes;
    }

    void destroy() {
        for (Model m : models.values()) free(m);
        models.clear();
        if (staging != 0) MemoryUtil.nmemFree(staging);
        staging = 0;
        stagingBytes = 0;
        signature = 0;
    }

    // ---- internals -----------------------------------------------------------------------------------

    private void ensureCapacity(int n) {
        if (blasAddresses.length >= n) return;
        int size = Math.max(n, blasAddresses.length * 2);
        blasAddresses = new long[size];
        recordAddresses = new long[size];
        quadCounts = new int[size];
        offsets = new float[size * 3];
    }

    /** BLASes for new containers: one input + one scratch buffer, one build command. */
    private void buildBatch(VkCommandBuffer cb, List<Object> containers) {
        List<Model> built = new ArrayList<>();
        List<Object> keys = new ArrayList<>();
        int maxQuads = 0;
        long inputBytes = 0;
        for (Object c : containers) {
            DhCapture.Mesh mesh = DhCapture.mesh(c);
            if (mesh == null) continue;
            maxQuads = Math.max(maxQuads, mesh.quads);
            inputBytes += RtScene.align((long) mesh.quads * 48, 256);
            keys.add(c);
        }
        if (keys.isEmpty()) return;
        int k = keys.size();
        scene.ensureQuadIndices(maxQuads * 4);
        RayTracing.Buffer input = rt.pooledBuffer(inputBytes, VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, true);
        VkAccelerationStructureGeometryKHR.Buffer geometries = VkAccelerationStructureGeometryKHR.calloc(k);
        VkAccelerationStructureBuildGeometryInfoKHR.Buffer infos = VkAccelerationStructureBuildGeometryInfoKHR.calloc(k);
        VkAccelerationStructureBuildRangeInfoKHR.Buffer ranges = VkAccelerationStructureBuildRangeInfoKHR.calloc(k);
        PointerBuffer rangePointers = MemoryUtil.memAllocPointer(k);
        int n = 0;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkAccelerationStructureBuildSizesInfoKHR sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack).sType$Default();
            long[] scratchOffsets = new long[k];
            long scratchTotal = 0, offset = 0;
            for (Object key : keys) {
                DhCapture.Mesh mesh = DhCapture.mesh(key);
                if (mesh == null) continue;
                int quads = mesh.quads;
                long vb = input.mapped() + offset, vbAddress = input.address() + offset;
                long ta = CpuTimer.start();
                RayTracing.Buffer records = rt.createBuffer((long) quads * RtScene.QUAD_RECORD_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true);
                CpuTimer.add(CpuTimer.DH_ALLOC, ta);
                long tc = CpuTimer.start();
                synchronized (mesh) {
                    if (mesh.freed) {
                        rt.destroyBuffer(records);
                        continue;
                    }
                    // built in ordinary memory, then one sequential copy each: the mapped buffers can be write-combined
                    // (or across the bus), where scattered small writes from interleaved streams are very slow
                    long vbBytes = (long) quads * 48, recBytes = (long) quads * RtScene.QUAD_RECORD_BYTES;
                    ensureStaging(vbBytes + recBytes);
                    long sv = staging, sr = staging + vbBytes;
                    long src = MemoryUtil.memAddress(mesh.vertices);
                    for (int q = 0; q < quads; q++) {
                        long r = sr + (long) q * RtScene.QUAD_RECORD_BYTES;
                        for (int c = 0; c < 4; c++) {
                            long v = src + (long) (q * 4 + c) * DhCapture.VERTEX_BYTES, p = sv + (long) (q * 4 + c) * 12;
                            MemoryUtil.memPutFloat(p, MemoryUtil.memGetShort(v) & 0xFFFF);
                            MemoryUtil.memPutFloat(p + 4, MemoryUtil.memGetShort(v + 2) & 0xFFFF);
                            MemoryUtil.memPutFloat(p + 8, MemoryUtil.memGetShort(v + 4) & 0xFFFF);
                            MemoryUtil.memPutInt(r + c * 4L, 0);                                  // no texture
                            MemoryUtil.memPutInt(r + 16 + c * 4L, MemoryUtil.memGetInt(v + 8));    // colour
                        }
                        MemoryUtil.memPutInt(r + 32, MATERIAL_DH);
                    }
                    MemoryUtil.memCopy(sv, vb, vbBytes);
                    MemoryUtil.memCopy(sr, records.mapped(), recBytes);
                }
                CpuTimer.add(CpuTimer.DH_COPY, tc);
                offset += RtScene.align((long) quads * 48, 256);
                rt.flush(records);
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

                Model m = new Model();
                m.mesh = mesh;
                m.records = records;
                m.quads = quads;
                m.lastActive = frame;
                scene.setTriangles(geometries.get(n), vbAddress, quads * 4, true);
                VkAccelerationStructureBuildGeometryInfoKHR info = infos.get(n).sType$Default().type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
                        .flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR
                                | (RayTracing.positionFetch ? VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_DATA_ACCESS_BIT_KHR : 0))
                        .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
                        .pGeometries(VkAccelerationStructureGeometryKHR.create(geometries.get(n).address(), 1)).geometryCount(1);
                long ta2 = CpuTimer.start();
                vkGetAccelerationStructureBuildSizesKHR(rt.vk, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, info, new int[]{quads * 2}, sizes);
                m.storage = rt.createBuffer(sizes.accelerationStructureSize(), VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, false);
                VkAccelerationStructureCreateInfoKHR ci = VkAccelerationStructureCreateInfoKHR.calloc(stack).sType$Default()
                        .buffer(m.storage.handle()).offset(0).size(sizes.accelerationStructureSize()).type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR);
                java.nio.LongBuffer out = stack.mallocLong(1);
                RayTracing.check(vkCreateAccelerationStructureKHR(rt.vk, ci, null, out), "vkCreateAccelerationStructureKHR");
                m.blas = out.get(0);
                m.blasAddress = scene.asAddress(stack, m.blas);
                CpuTimer.add(CpuTimer.DH_ALLOC, ta2);
                info.dstAccelerationStructure(m.blas);
                scratchOffsets[n] = scratchTotal;
                scratchTotal += RtScene.align(sizes.buildScratchSize(), rt.scratchAlignment);
                ranges.get(n).primitiveCount(quads * 2);
                rangePointers.put(n, ranges.get(n).address());
                models.put(key, m);
                gpuBytes += m.storage.size() + records.size();
                triangles += quads * 2L;
                builtSinceLog++;
                n++;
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
        gpuBytes -= m.storage.size() + m.records.size();
        triangles -= m.quads * 2L;
        long blas = m.blas;
        RayTracing.Buffer storage = m.storage, records = m.records;
        rt.retire(() -> {
            vkDestroyAccelerationStructureKHR(rt.vk, blas, null);
            rt.destroyBuffer(storage);
            rt.destroyBuffer(records);
        });
    }
}
