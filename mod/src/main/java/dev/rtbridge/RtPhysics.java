package dev.rtbridge;

import net.fabricmc.loader.api.FabricLoader;
import org.joml.Matrix4f;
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
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.lwjgl.vulkan.KHRAccelerationStructure.*;
import static org.lwjgl.vulkan.KHRRayTracingPositionFetch.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_DATA_ACCESS_BIT_KHR;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Physics Mod objects in the RT scene (see {@link PhysicsCapture}): one BLAS + quad records per model (built once,
 * kept while the model is drawn), one TLAS instance per object with its model matrix. The TLAS has a fixed number of
 * physics slots (it grows in powers of two, which takes a full TLAS build); unused slots point at a tiny dummy BLAS
 * with mask 0, so objects appearing and disappearing are just TLAS updates.
 */
final class RtPhysics {
    /** Texture slots of the entity texture array reserved for Physics Mod (the top ones). */
    static final int TEXTURE_SLOTS = 4;
    static final int FIRST_TEXTURE_SLOT = EntityCapture.MAX_TEXTURES - TEXTURE_SLOTS;
    private static final int MAX_OBJECTS = 16384;
    private static final int MAX_BUILD_TRIANGLES_PER_FRAME = 400_000;
    /** New models per frame (Physics Mod makes one per object, hundreds at once when plants / leaves break). */
    private static final int MAX_BUILDS_PER_FRAME = 64;
    private static final int EVICT_AFTER_FRAMES = 600;
    private static final boolean PHYSICS_MOD = FabricLoader.getInstance().isModLoaded("physicsmod");

    private record Key(PhysicsCapture.Mesh mesh, int tint, int texture) {
    }

    /** GPU memory shared by one batch of models (freed with its last model). */
    private static final class Batch {
        RayTracing.Buffer storage, records;
        int live;
    }

    private static final class GpuModel {
        long blas, blasAddress;
        Batch batch;
        long recordsAddress;
        long bytes;
        int triangles;
        int lastUsed;
    }

    // build cost breakdown since the last stats line (ns): vertex/record copy, size queries, allocation, AS creation, command
    private final long[] buildNanos = new long[5];

    private final RayTracing rt;
    private final RtScene scene;
    private final Map<Key, GpuModel> models = new HashMap<>();
    private final Map<Long, Integer> textureSlots = new HashMap<>();
    private final long[] frameTextures = new long[TEXTURE_SLOTS];
    private long dummyBlas, dummyBlasAddress;
    private RayTracing.Buffer dummyStorage;
    private int frame;

    // this frame's objects
    private long[] blasAddresses = new long[0];
    private long[] recordAddresses = new long[0];
    private float[] transforms = new float[0]; // 12 per object, 3x4 row-major
    private int count;
    private int capacity;
    private long gpuBytes;
    private int builtSinceLog;
    private boolean loggedFirst;

    RtPhysics(RayTracing rt, RtScene scene) {
        this.rt = rt;
        this.scene = scene;
    }

    /** Builds new models' BLASes and gathers this frame's instances (before the TLAS build). */
    void frame(VkCommandBuffer cb, int originX, int originY, int originZ) {
        frame++;
        count = 0;
        Arrays.fill(frameTextures, 0L);
        List<PhysicsCapture.Instance> list = PHYSICS_MOD ? PhysicsCapture.instances() : List.of();
        if (!list.isEmpty()) {
            int n = Math.min(list.size(), MAX_OBJECTS);
            if (blasAddresses.length < n) {
                int size = Math.max(n, blasAddresses.length * 2);
                blasAddresses = new long[size];
                recordAddresses = new long[size];
                transforms = new float[size * 12];
            }
            float dx = (float) (PhysicsCapture.cameraX() - originX), dy = (float) (PhysicsCapture.cameraY() - originY),
                    dz = (float) (PhysicsCapture.cameraZ() - originZ);
            // new models first, all in one batch (one input + one scratch buffer, one build command); the rest of
            // a burst follows in the next frames (those objects are missing from the RT scene until then)
            int buildBudget = MAX_BUILD_TRIANGLES_PER_FRAME;
            Key[] keys = new Key[n];
            LinkedHashSet<Key> toBuild = new LinkedHashSet<>();
            for (int i = 0; i < n; i++) {
                PhysicsCapture.Instance in = list.get(i);
                Key key = new Key(in.mesh(), in.tint(), textureSlot(in.textureView()));
                keys[i] = key;
                if (models.containsKey(key) || toBuild.contains(key) || toBuild.size() >= MAX_BUILDS_PER_FRAME) continue;
                int triangles = in.mesh().triangles().length / 3;
                if (triangles == 0 || triangles > buildBudget) continue;
                buildBudget -= triangles;
                toBuild.add(key);
            }
            boolean built = !toBuild.isEmpty();
            if (built) {
                long tb = CpuTimer.start();
                buildBatch(cb, new ArrayList<>(toBuild));
                CpuTimer.add(CpuTimer.PHYSICS_BUILD, tb);
            }
            for (int i = 0; i < n; i++) {
                PhysicsCapture.Instance in = list.get(i);
                Key key = keys[i];
                int tex = key.texture();
                GpuModel m = models.get(key);
                if (m == null) continue;
                m.lastUsed = frame;
                if (tex != EntityCapture.NO_TEXTURE) frameTextures[tex - FIRST_TEXTURE_SLOT] = in.textureView();
                blasAddresses[count] = m.blasAddress;
                recordAddresses[count] = m.recordsAddress;
                Matrix4f t = in.toCamera();
                int o = count * 12;
                transforms[o] = t.m00(); transforms[o + 1] = t.m10(); transforms[o + 2] = t.m20(); transforms[o + 3] = t.m30() + dx;
                transforms[o + 4] = t.m01(); transforms[o + 5] = t.m11(); transforms[o + 6] = t.m21(); transforms[o + 7] = t.m31() + dy;
                transforms[o + 8] = t.m02(); transforms[o + 9] = t.m12(); transforms[o + 10] = t.m22(); transforms[o + 11] = t.m32() + dz;
                count++;
            }
            if (built) {
                // new BLASes are complete before the TLAS build reads them
                RtScene.memoryBarrier(cb, KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                        VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
                        KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                        VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR);
            }
            if (count > 0 && !loggedFirst) {
                loggedFirst = true;
                RTBridge.LOGGER.info("[RTBridge] Ray tracing: first Physics Mod objects in the RT scene ({} objects, {} models)", count, models.size());
            }
        }
        if (count > capacity) {
            int c = Math.max(64, capacity);
            while (c < count) c *= 2;
            capacity = c;
        }
        if (capacity > 0 && dummyBlas == 0) buildDummy(cb);
        if ((frame & 63) == 0) evict();
    }

    /** TLAS slots reserved for physics objects (changes only when it grows). */
    int capacity() {
        return capacity;
    }

    /** Objects this frame (the first {@link #count()} slots are active). */
    int count() {
        return count;
    }

    /** Writes the physics slots: TLAS instances and their section table entries (custom index = firstTableIndex + slot). */
    void writeInstances(long instances, long table, int firstTableIndex) {
        for (int i = 0; i < capacity; i++) {
            long p = instances + (long) i * RtScene.INSTANCE_SIZE;
            long t = table + (long) i * RtScene.TABLE_ENTRY_BYTES;
            boolean active = i < count;
            if (active) {
                int o = i * 12;
                for (int k = 0; k < 12; k++) MemoryUtil.memPutFloat(p + k * 4L, transforms[o + k]);
            } else {
                for (int k = 0; k < 12; k++) MemoryUtil.memPutFloat(p + k * 4L, k % 5 == 0 ? 1f : 0f);
            }
            MemoryUtil.memPutInt(p + 48, ((active ? RtScene.MASK_ENTITY : 0) << 24) | (firstTableIndex + i));
            MemoryUtil.memPutInt(p + 52, VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR << 24);
            MemoryUtil.memPutLong(p + 56, active ? blasAddresses[i] : dummyBlasAddress);
            MemoryUtil.memPutLong(t, active ? recordAddresses[i] : 0L);
            MemoryUtil.memPutInt(t + 8, 0);
            MemoryUtil.memPutInt(t + 12, 0);
            MemoryUtil.memPutLong(t + 16, 0L);
            MemoryUtil.memPutLong(t + 24, 0L);
            MemoryUtil.memPutLong(t + 32, 0L);
            MemoryUtil.memPutLong(t + 40, 0L);
        }
    }

    /** Puts this frame's physics textures into their slots of the entity texture array (length MAX_TEXTURES). */
    void fillTextures(long[] views) {
        for (int i = 0; i < TEXTURE_SLOTS; i++) if (frameTextures[i] != 0) views[FIRST_TEXTURE_SLOT + i] = frameTextures[i];
    }

    String stats() {
        String s = count + " physics objects, " + models.size() + " models (" + gpuBytes / (1024 * 1024) + " MB, " + builtSinceLog + " built"
                + String.format(", build ms: copy %.1f, sizes %.1f, alloc %.1f, create %.1f, cmd %.1f)", buildNanos[0] / 1e6, buildNanos[1] / 1e6,
                buildNanos[2] / 1e6, buildNanos[3] / 1e6, buildNanos[4] / 1e6);
        builtSinceLog = 0;
        Arrays.fill(buildNanos, 0L);
        return s;
    }

    void destroy() {
        for (GpuModel m : models.values()) free(m, false);
        models.clear();
        if (dummyBlas != 0) {
            vkDestroyAccelerationStructureKHR(rt.vk, dummyBlas, null);
            rt.destroyBuffer(dummyStorage);
            dummyBlas = 0;
        }
    }

    // ---- internals -----------------------------------------------------------------------------------

    private int textureSlot(long view) {
        if (view == 0) return EntityCapture.NO_TEXTURE;
        Integer slot = textureSlots.get(view);
        if (slot != null) return slot;
        for (int s = FIRST_TEXTURE_SLOT; s < EntityCapture.MAX_TEXTURES; s++) {
            if (!textureSlots.containsValue(s)) {
                textureSlots.put(view, s);
                return s;
            }
        }
        return EntityCapture.NO_TEXTURE;
    }

    /**
     * BLASes + quad records for new models: one build command, and one storage + one record buffer for all of them
     * (Physics Mod makes a model per object: per-model allocations made bursts of new objects stutter).
     */
    private void buildBatch(VkCommandBuffer cb, List<Key> keys) {
        int k = keys.size();
        long t0 = System.nanoTime();
        int maxQuads = 0;
        long inputBytes = 0, recordBytes = 0;
        for (Key key : keys) {
            int quads = key.mesh().triangles().length / 3;
            maxQuads = Math.max(maxQuads, quads);
            inputBytes += RtScene.align((long) quads * 48, 256);
            recordBytes += RtScene.align((long) quads * RtScene.QUAD_RECORD_BYTES, 64);
        }
        scene.ensureQuadIndices(maxQuads * 4);
        RayTracing.Buffer input = rt.pooledBuffer(inputBytes, VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, true);
        Batch batch = new Batch();
        batch.records = rt.createBuffer(recordBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true);
        long t1 = System.nanoTime();
        VkAccelerationStructureGeometryKHR.Buffer geometries = VkAccelerationStructureGeometryKHR.calloc(k);
        VkAccelerationStructureBuildGeometryInfoKHR.Buffer infos = VkAccelerationStructureBuildGeometryInfoKHR.calloc(k);
        VkAccelerationStructureBuildRangeInfoKHR.Buffer ranges = VkAccelerationStructureBuildRangeInfoKHR.calloc(k);
        PointerBuffer rangePointers = MemoryUtil.memAllocPointer(k);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkAccelerationStructureBuildSizesInfoKHR sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack).sType$Default();
            long[] scratchOffsets = new long[k], asOffsets = new long[k], asSizes = new long[k];
            long scratchTotal = 0, storageTotal = 0, offset = 0, recordOffset = 0;
            GpuModel[] built = new GpuModel[k];
            long copyNs = 0, sizeNs = 0;
            for (int i = 0; i < k; i++) {
                long c0 = System.nanoTime();
                Key key = keys.get(i);
                PhysicsCapture.Mesh mesh = key.mesh();
                int[] tri = mesh.triangles();
                int quads = tri.length / 3;
                long p = input.mapped() + offset;
                long vbAddress = input.address() + offset;
                offset += RtScene.align((long) quads * 48, 256);
                long r = batch.records.mapped() + recordOffset;
                GpuModel m = new GpuModel();
                m.batch = batch;
                m.recordsAddress = batch.records.address() + recordOffset;
                recordOffset += RtScene.align((long) quads * RtScene.QUAD_RECORD_BYTES, 64);
                int material = EntityCapture.MATERIAL_ENTITY | key.texture() << 8;
                float[] pos = mesh.positions();
                for (int q = 0; q < quads; q++, p += 48, r += RtScene.QUAD_RECORD_BYTES) {
                    for (int c = 0; c < 4; c++) {
                        int v = tri[q * 3 + Math.min(c, 2)]; // corner 3 repeats corner 2: the quad's second triangle is empty
                        MemoryUtil.memPutFloat(p + c * 12L, pos[v * 3]);
                        MemoryUtil.memPutFloat(p + c * 12L + 4, pos[v * 3 + 1]);
                        MemoryUtil.memPutFloat(p + c * 12L + 8, pos[v * 3 + 2]);
                        MemoryUtil.memPutInt(r + c * 4L, mesh.texcoords()[v]);
                        MemoryUtil.memPutInt(r + 16 + c * 4L, PhysicsCapture.multiply(mesh.colors()[v], key.tint()));
                    }
                    MemoryUtil.memPutInt(r + 32, material);
                }
                long c1 = System.nanoTime();
                m.triangles = quads * 2;
                scene.setTriangles(geometries.get(i), vbAddress, quads * 4, false);
                VkAccelerationStructureBuildGeometryInfoKHR info = infos.get(i).sType$Default().type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
                        .flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR
                                | (RayTracing.positionFetch ? VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_DATA_ACCESS_BIT_KHR : 0))
                        .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
                        .pGeometries(VkAccelerationStructureGeometryKHR.create(geometries.get(i).address(), 1)).geometryCount(1);
                vkGetAccelerationStructureBuildSizesKHR(rt.vk, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, info, new int[]{quads * 2}, sizes);
                asSizes[i] = sizes.accelerationStructureSize();
                asOffsets[i] = storageTotal;
                storageTotal += RtScene.align(asSizes[i], 256); // acceleration structure offsets: multiples of 256
                scratchOffsets[i] = scratchTotal;
                scratchTotal += RtScene.align(sizes.buildScratchSize(), rt.scratchAlignment);
                ranges.get(i).primitiveCount(quads * 2);
                rangePointers.put(i, ranges.get(i).address());
                m.bytes = RtScene.align(asSizes[i], 256) + RtScene.align((long) quads * RtScene.QUAD_RECORD_BYTES, 64);
                built[i] = m;
                copyNs += c1 - c0;
                sizeNs += System.nanoTime() - c1;
            }
            rt.flush(input);
            rt.flush(batch.records);
            long t2 = System.nanoTime();
            batch.storage = rt.createBuffer(storageTotal, VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, false);
            RayTracing.Buffer scratch = rt.pooledBuffer(scratchTotal + rt.scratchAlignment, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false);
            long t3 = System.nanoTime();
            long scratchBase = RtScene.align(scratch.address(), rt.scratchAlignment);
            for (int i = 0; i < k; i++) {
                GpuModel m = built[i];
                VkAccelerationStructureCreateInfoKHR ci = VkAccelerationStructureCreateInfoKHR.calloc(stack).sType$Default()
                        .buffer(batch.storage.handle()).offset(asOffsets[i]).size(asSizes[i]).type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR);
                LongBuffer out = stack.mallocLong(1);
                RayTracing.check(vkCreateAccelerationStructureKHR(rt.vk, ci, null, out), "vkCreateAccelerationStructureKHR");
                m.blas = out.get(0);
                m.blasAddress = scene.asAddress(stack, m.blas);
                infos.get(i).dstAccelerationStructure(m.blas).scratchData().deviceAddress(scratchBase + scratchOffsets[i]);
                models.put(keys.get(i), m);
                batch.live++;
                gpuBytes += m.bytes;
                builtSinceLog++;
            }
            long t4 = System.nanoTime();
            vkCmdBuildAccelerationStructuresKHR(cb, infos, rangePointers);
            rt.recycle(scratch);
            rt.recycle(input);
            long t5 = System.nanoTime();
            buildNanos[0] += copyNs;
            buildNanos[1] += sizeNs;
            buildNanos[2] += (t1 - t0) + (t3 - t2);
            buildNanos[3] += t4 - t3;
            buildNanos[4] += t5 - t4;
        } finally {
            geometries.free();
            infos.free();
            ranges.free();
            MemoryUtil.memFree(rangePointers);
        }
    }

    /** A one-triangle BLAS for unused slots (mask 0: never hit). */
    private void buildDummy(VkCommandBuffer cb) {
        scene.ensureQuadIndices(4);
        RayTracing.Buffer vb = rt.createBuffer(48, VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, true);
        long p = vb.mapped();
        float[] v = {0, 0, 0, 0.01f, 0, 0, 0, 0.01f, 0, 0, 0.01f, 0};
        for (int i = 0; i < 12; i++) MemoryUtil.memPutFloat(p + i * 4L, v[i]);
        rt.flush(vb);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkAccelerationStructureGeometryKHR.Buffer geometry = VkAccelerationStructureGeometryKHR.calloc(1, stack);
            scene.setTriangles(geometry.get(0), vb.address(), 4, true);
            VkAccelerationStructureBuildGeometryInfoKHR.Buffer info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack);
            info.get(0).sType$Default().type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
                    .flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                    .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR).pGeometries(geometry).geometryCount(1);
            VkAccelerationStructureBuildSizesInfoKHR sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack).sType$Default();
            vkGetAccelerationStructureBuildSizesKHR(rt.vk, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, info.get(0), stack.ints(1), sizes);
            dummyStorage = rt.createBuffer(sizes.accelerationStructureSize(), VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, false);
            dummyBlas = scene.createAs(stack, dummyStorage, VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR);
            RayTracing.Buffer scratch = rt.pooledBuffer(sizes.buildScratchSize() + rt.scratchAlignment, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false);
            info.get(0).dstAccelerationStructure(dummyBlas).scratchData().deviceAddress(RtScene.align(scratch.address(), rt.scratchAlignment));
            VkAccelerationStructureBuildRangeInfoKHR range = VkAccelerationStructureBuildRangeInfoKHR.calloc(stack).primitiveCount(1);
            vkCmdBuildAccelerationStructuresKHR(cb, info, stack.pointers(range.address()));
            dummyBlasAddress = scene.asAddress(stack, dummyBlas);
            rt.recycle(scratch);
            rt.retire(vb);
        }
        RtScene.memoryBarrier(cb, KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
                KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR);
    }

    /** Models not drawn for a while (removed from the physics world, or out of view) give their GPU memory back. */
    private void evict() {
        Iterator<GpuModel> it = models.values().iterator();
        while (it.hasNext()) {
            GpuModel m = it.next();
            if (frame - m.lastUsed > EVICT_AFTER_FRAMES) {
                free(m, true);
                it.remove();
            }
        }
        // slots of textures no model uses any more (e.g. after a resource reload) become free
        Set<Integer> used = new HashSet<>();
        for (Key k : models.keySet()) used.add(k.texture());
        textureSlots.values().removeIf(slot -> !used.contains(slot));
    }

    private void free(GpuModel m, boolean deferred) {
        gpuBytes -= m.bytes;
        long blas = m.blas;
        Batch batch = m.batch;
        boolean last = --batch.live == 0;
        Runnable release = () -> {
            vkDestroyAccelerationStructureKHR(rt.vk, blas, null);
            if (last) {
                rt.destroyBuffer(batch.storage);
                rt.destroyBuffer(batch.records);
            }
        };
        if (deferred) rt.retire(release);
        else release.run();
    }
}
