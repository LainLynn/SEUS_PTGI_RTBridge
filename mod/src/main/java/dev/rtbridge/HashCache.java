package dev.rtbridge;

import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkCommandBuffer;

import static org.lwjgl.util.vma.Vma.vmaInvalidateAllocation;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Hash-grid light cache, mod side (stage 1, cost build; design: https://claude.ai/artifact/9fjBax2XcDGncieerMmry7).
 * The table lives in the shader pack's bufferObject.7 (lib/HashCache.inc): the pack claims cells at GI hits and ages
 * them out in its cache pass. Here, once per frame before the pack's GI shading pass: a full clear when the buffer is
 * new (pack load) or the dimension changed, the per-frame header counter reset, and every few seconds a read-back of
 * the header for the log.
 */
public final class HashCache {
    static final int PACK_BUFFER = 7, HEADER_UINTS = 16, SLOTS = 1 << 21, SAMPLE = 256; // entries of 16 uints (lib/HashCache.inc HC_STRIDE)
    static final long BYTES = HEADER_UINTS * 4L + SLOTS * 64L;
    private static final long LOG_EVERY_MS = 3000;
    private static long lastHandle, lastLog, lastCopyFrame = -1, lastLogMs;
    private static boolean clearRequested;
    private static int state = -1;
    private static long[] lastTotals; // claims, evictions, lookups, probe steps, failed

    private HashCache() {
    }

    /** The pack's define (lib/HashCache.inc): only while ray tracing is on and the config allows it. */
    public static boolean enabledForPack() {
        return RayTracing.enabledForPack() && DlssConfig.instance().rtHashCache;
    }

    /** Dimension change: the cells belong to the old world. */
    static void requestClear() {
        clearRequested = true;
    }

    private static long packBuffer() {
        try {
            if (Iris.getPipelineManager().getPipelineNullable()
                    instanceof IrisRenderingPipeline pipeline && pipeline.getStorageBuffers() != null) {
                var ssbo = pipeline.getStorageBuffers().getBuffer(PACK_BUFFER);
                if (ssbo != null && ssbo.getSize() >= BYTES && ssbo.buffer() instanceof VulkanGpuBuffer vb && !vb.isClosed()) return vb.vkBuffer();
            }
        } catch (Throwable ignored) {
            // no Iris pipeline (yet), or a pack without the table
        }
        return 0L;
    }

    /** Before the pack's GI shading pass, outside a render pass. */
    static void beforeGiShading(RayTracing rt, VkCommandBuffer cb, int frame) {
        if (!enabledForPack()) return;
        long buffer = packBuffer();
        int s = buffer != 0 ? 1 : 0;
        if (s != state) {
            state = s;
            RTBridge.LOGGER.info("[RTBridge] Hash cache: {}", s == 1
                    ? "table found (bufferObject." + PACK_BUFFER + ", " + BYTES / (1024 * 1024) + " MB, " + SLOTS + " slots)"
                    : "no table (the pack has no bufferObject." + PACK_BUFFER + " of " + BYTES + " bytes)");
        }
        if (buffer == 0) return;
        // last frame's pack writes (GI shading, cache pass) -> the copy / clears
        RtScene.memoryBarrier(cb, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
        if (buffer != lastHandle || clearRequested) {
            vkCmdFillBuffer(cb, buffer, 0, VK_WHOLE_SIZE, 0);
            RTBridge.LOGGER.info("[RTBridge] Hash cache: table cleared ({})", buffer != lastHandle ? "new table" : "dimension change");
            lastHandle = buffer;
            clearRequested = false;
            lastTotals = null;
            lastCopyFrame = -1;
        } else {
            long now = System.currentTimeMillis();
            if (now - lastLog >= LOG_EVERY_MS && lastCopyFrame == frame - 1) {
                lastLog = now;
                RayTracing.Buffer readback = rt.createBuffer(HEADER_UINTS * 4L, VK_BUFFER_USAGE_TRANSFER_DST_BIT, true);
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    vkCmdCopyBuffer(cb, buffer, readback.handle(), VkBufferCopy.calloc(1, stack).srcOffset(0).dstOffset(0).size(HEADER_UINTS * 4L));
                }
                rt.retire(() -> {
                    vmaInvalidateAllocation(rt.vma, readback.allocation(), 0, VK_WHOLE_SIZE);
                    long p = readback.mapped();
                    long[] h = new long[HEADER_UINTS];
                    for (int i = 0; i < HEADER_UINTS; i++) h[i] = MemoryUtil.memGetInt(p + i * 4L) & 0xFFFFFFFFL;
                    rt.destroyBuffer(readback);
                    report(h, now);
                });
                RtScene.memoryBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT,
                        VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
            }
            vkCmdFillBuffer(cb, buffer, 0, 4, 0); // [0]: occupied slots this frame (the cache pass counts again)
        }
        // clears -> this frame's GI shading and cache pass
        RtScene.memoryBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
        lastCopyFrame = frame;
    }

    private static void report(long[] h, long now) {
        long used = h[0] * SAMPLE;
        long[] totals = {h[1], h[2], h[4], h[5], h[6]};
        if (lastTotals != null) {
            double seconds = Math.max((now - lastLogMs) / 1000.0, 1e-3);
            long claims = (totals[0] - lastTotals[0]) * SAMPLE, evictions = (totals[1] - lastTotals[1]) * SAMPLE;
            long lookups = (totals[2] - lastTotals[2]) * SAMPLE, steps = totals[3] - lastTotals[3], failed = (totals[4] - lastTotals[4]) * SAMPLE;
            long sampledLookups = totals[2] - lastTotals[2];
            RTBridge.LOGGER.info("[RTBridge] Hash cache: ~{} of {} slots in use ({}%); last {}s: ~{} lookups/s, ~{} new cells/s, ~{} evicted/s, "
                            + "probe length avg {} (longest {}), ~{} lookups found no slot",
                    used, SLOTS, String.format("%.1f", 100.0 * used / SLOTS), Math.round(seconds), Math.round(lookups / seconds),
                    Math.round(claims / seconds), Math.round(evictions / seconds),
                    sampledLookups > 0 ? String.format("%.2f", (double) steps / sampledLookups) : "-", h[3], failed);
        } else {
            RTBridge.LOGGER.info("[RTBridge] Hash cache: ~{} of {} slots in use", used, SLOTS);
        }
        lastTotals = totals;
        lastLogMs = now;
    }
}
