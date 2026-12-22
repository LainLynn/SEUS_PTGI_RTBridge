package dev.rtbridge;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkAccelerationStructureCreateInfoKHR;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCopyAccelerationStructureInfoKHR;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;

import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.Iterator;

import static org.lwjgl.vulkan.KHRAccelerationStructure.*;
import static org.lwjgl.vulkan.VK10.*;

/**
 * BLAS compaction for geometry that never changes in place (terrain sections, Distant Horizons containers): built with
 * ALLOW_COMPACTION, their compacted sizes are queried right after the build, and once the GPU has finished that frame
 * the owner copies them into buffers of that size (usually well under the build size).
 */
final class BlasCompaction {
    /** Records the copies of one queried batch; returns whether it recorded any. */
    interface Apply {
        boolean apply(VkCommandBuffer cb, long[] compactedSizes);
    }

    private static final class Pending {
        final long pool;
        final int count;
        final Apply apply;
        boolean ready;

        Pending(long pool, int count, Apply apply) {
            this.pool = pool;
            this.count = count;
            this.apply = apply;
        }
    }

    private final RayTracing rt;
    private final ArrayList<Pending> pending = new ArrayList<>();
    long compactedSinceLog, savedBytesSinceLog;

    BlasCompaction(RayTracing rt) {
        this.rt = rt;
    }

    /**
     * After the builds of {@code blases} and a barrier from their build: queries their compacted sizes. {@code apply}
     * runs from a later {@link #run} once this frame is done on the GPU.
     */
    void query(VkCommandBuffer cb, long[] blases, Apply apply) {
        if (blases.length == 0) return;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer out = stack.mallocLong(1);
            RayTracing.check(vkCreateQueryPool(rt.vk, VkQueryPoolCreateInfo.calloc(stack).sType$Default()
                    .queryType(VK_QUERY_TYPE_ACCELERATION_STRUCTURE_COMPACTED_SIZE_KHR).queryCount(blases.length), null, out), "vkCreateQueryPool");
            long pool = out.get(0);
            vkCmdResetQueryPool(cb, pool, 0, blases.length);
            vkCmdWriteAccelerationStructuresPropertiesKHR(cb, stack.longs(blases), VK_QUERY_TYPE_ACCELERATION_STRUCTURE_COMPACTED_SIZE_KHR, pool, 0);
            Pending p = new Pending(pool, blases.length, apply);
            pending.add(p);
            rt.retire(() -> p.ready = true);
        }
    }

    /** Applies the batches the GPU has finished; then a barrier from the copies to this frame's TLAS build. */
    boolean run(VkCommandBuffer cb) {
        if (pending.isEmpty()) return false;
        boolean copied = false;
        for (Iterator<Pending> it = pending.iterator(); it.hasNext(); ) {
            Pending p = it.next();
            if (!p.ready) continue;
            it.remove();
            long[] sizes = new long[p.count];
            int result = vkGetQueryPoolResults(rt.vk, p.pool, 0, p.count, sizes, 8, VK_QUERY_RESULT_64_BIT);
            long pool = p.pool;
            rt.retire(() -> vkDestroyQueryPool(rt.vk, pool, null));
            if (result == VK_SUCCESS) copied |= p.apply.apply(cb, sizes);
        }
        if (copied)
            RtScene.memoryBarrier(cb, VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
                    VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR);
        return copied;
    }

    /** Drops every batch not applied yet (their geometry is being freed). */
    void cancelAll() {
        for (Pending p : pending) {
            long pool = p.pool;
            rt.retire(() -> vkDestroyQueryPool(rt.vk, pool, null));
        }
        pending.clear();
    }

    /** A new BLAS at {@code offset} in {@code storage}, with {@code src} copied into it compacted. Returns the new BLAS. */
    long copyCompacted(VkCommandBuffer cb, long src, RayTracing.Buffer storage, long offset, long size) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer out = stack.mallocLong(1);
            RayTracing.check(vkCreateAccelerationStructureKHR(rt.vk, VkAccelerationStructureCreateInfoKHR.calloc(stack)
                    .sType$Default().buffer(storage.handle()).offset(offset).size(size).type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR),
                    null, out), "vkCreateAccelerationStructureKHR");
            long blas = out.get(0);
            vkCmdCopyAccelerationStructureKHR(cb, VkCopyAccelerationStructureInfoKHR.calloc(stack).sType$Default()
                    .src(src).dst(blas).mode(VK_COPY_ACCELERATION_STRUCTURE_MODE_COMPACT_KHR));
            return blas;
        }
    }

    /** "N BLASes compacted, X MB saved" since the last call (null: none). */
    String takeStats() {
        if (compactedSinceLog == 0) return null;
        String s = compactedSinceLog + " BLASes compacted, " + savedBytesSinceLog / (1024 * 1024) + " MB saved";
        compactedSinceLog = savedBytesSinceLog = 0;
        return s;
    }
}
