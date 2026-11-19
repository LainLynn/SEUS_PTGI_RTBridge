package dev.rtbridge;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import dev.rtbridge.mixin.VulkanCommandEncoderAccessor;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;

import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK12.vkGetSemaphoreCounterValue;

/**
 * Where the GPU time of a frame goes (logTiming=true). Marks are GPU timestamps written into the frame's command
 * stream at points along Iris's world rendering (frame start, shadow pass, every deferred/composite program, our ray
 * tracing work, final pass, frame end). Each mark starts a named segment that runs until the next mark; segment times
 * are averaged per frame and logged every 15 s in frame order. Timestamps wait for all earlier work (bottom of pipe),
 * so a segment is the work recorded between two marks.
 */
public final class GpuProfiler {
    private static final int SLOTS = 6;          // frames in flight we can track
    private static final int MAX_MARKS = 96;     // per frame
    private static final long LOG_INTERVAL_MS = 15000;

    private static GpuProfiler instance;

    private final VulkanDevice device;
    private final VkDevice vk;
    private final long pool;
    private final double nsPerTick;
    private final long validMask;

    private final Slot[] slots = new Slot[SLOTS];
    private Slot recording;
    private int nextSlot;

    private final Map<String, double[]> totals = new LinkedHashMap<>(); // label -> {sum ms}
    private int framesMeasured;
    private double frameSumMs;
    private long lastLog = System.currentTimeMillis();

    private static final class Slot {
        final int base;
        final List<String> labels = new ArrayList<>();
        long submitIndex = -1; // >= 0: waiting for the GPU
        boolean resetPending = true;

        Slot(int base) {
            this.base = base;
        }
    }

    private GpuProfiler(VulkanDevice device) {
        this.device = device;
        this.vk = device.vkDevice();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(vk.getPhysicalDevice(), props);
            nsPerTick = props.limits().timestampPeriod();
            validMask = -1L; // NVIDIA: 64 valid bits; differences below are taken modulo anyway
            LongBuffer out = stack.mallocLong(1);
            int r = vkCreateQueryPool(vk, VkQueryPoolCreateInfo.calloc(stack).sType$Default()
                    .queryType(VK_QUERY_TYPE_TIMESTAMP).queryCount(SLOTS * MAX_MARKS), null, out);
            if (r != VK_SUCCESS) throw new IllegalStateException("vkCreateQueryPool " + r);
            pool = out.get(0);
        }
        for (int i = 0; i < SLOTS; i++) slots[i] = new Slot(i * MAX_MARKS);
    }

    public static void onDeviceCreated(VulkanDevice device) {
        try {
            instance = new GpuProfiler(device);
        } catch (Throwable t) {
            RTBridge.LOGGER.warn("[RTBridge] GPU pass timing unavailable: {}", t.toString());
        }
    }

    public static void onDeviceClosing() {
        GpuProfiler p = instance;
        instance = null;
        if (p != null) vkDestroyQueryPool(p.vk, p.pool, null);
    }

    private static GpuProfiler active() {
        GpuProfiler p = instance;
        return p != null && DlssConfig.instance().logTiming ? p : null;
    }

    private VkCommandBuffer commandBuffer() {
        return ((VulkanCommandEncoderAccessor) device.createCommandEncoder()).rtBridge$commandBuffer();
    }

    private long currentSubmitIndex() {
        return ((VulkanCommandEncoderAccessor) device.createCommandEncoder()).rtBridge$currentSubmitIndex();
    }

    private long completedSubmitIndex() {
        long semaphore = ((VulkanCommandEncoderAccessor) device.createCommandEncoder()).rtBridge$submitSemaphore();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer value = stack.mallocLong(1);
            return vkGetSemaphoreCounterValue(vk, semaphore, value) == VK_SUCCESS ? value.get(0) : -1;
        }
    }

    /** Start of Iris's world rendering: begins a new measured frame (if a slot is free). */
    public static void beginFrame() {
        GpuProfiler p = active();
        if (p == null) return;
        try {
            p.collect();
            if (p.recording != null) p.recording.labels.clear(); // previous frame never ended (e.g. no blit)
            Slot s = p.slots[p.nextSlot];
            if (s.submitIndex >= 0) { // GPU still on it: skip measuring this frame
                p.recording = null;
                return;
            }
            p.nextSlot = (p.nextSlot + 1) % SLOTS;
            VkCommandBuffer cb = p.commandBuffer();
            vkCmdResetQueryPool(cb, p.pool, s.base, MAX_MARKS);
            s.labels.clear();
            p.recording = s;
            p.write(cb, "frame start (sky, setup)");
        } catch (Throwable t) {
            p.fail(t);
        }
    }

    /** A named segment starts here (ends at the next mark). */
    public static void mark(String label) {
        GpuProfiler p = active();
        if (p == null || p.recording == null) return;
        try {
            p.write(p.commandBuffer(), label);
        } catch (Throwable t) {
            p.fail(t);
        }
    }

    /** Last mark of the frame (just before the swapchain blit / Frame Generation hand-off). */
    public static void endFrame() {
        GpuProfiler p = active();
        if (p == null) {
            GpuProfiler q = instance;
            if (q != null) q.recording = null;
            return;
        }
        if (p.recording == null) return;
        try {
            p.write(p.commandBuffer(), null);
            p.recording.submitIndex = p.currentSubmitIndex();
            p.recording = null;
            p.collect();
            p.maybeLog();
        } catch (Throwable t) {
            p.fail(t);
        }
    }

    private void write(VkCommandBuffer cb, String label) {
        Slot s = recording;
        if (s.labels.size() >= MAX_MARKS) return;
        vkCmdWriteTimestamp(cb, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, pool, s.base + s.labels.size());
        s.labels.add(label);
    }

    /** Reads every finished frame's timestamps into the running totals. */
    private void collect() {
        long done = completedSubmitIndex();
        if (done < 0) return;
        for (Slot s : slots) {
            if (s.submitIndex < 0 || s.submitIndex > done) continue;
            int n = s.labels.size();
            if (n >= 2) {
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    LongBuffer ticks = stack.mallocLong(n);
                    int r = vkGetQueryPoolResults(vk, pool, s.base, n, ticks, 8, VK_QUERY_RESULT_64_BIT);
                    if (r == VK_SUCCESS) {
                        double frameMs = 0;
                        for (int i = 0; i + 1 < n; i++) {
                            double ms = ((ticks.get(i + 1) - ticks.get(i)) & validMask) * nsPerTick / 1e6;
                            if (ms < 0 || ms > 1000) ms = 0;
                            totals.computeIfAbsent(s.labels.get(i), k -> new double[1])[0] += ms;
                            frameMs += ms;
                        }
                        frameSumMs += frameMs;
                        framesMeasured++;
                    }
                }
            }
            s.submitIndex = -1;
            s.labels.clear();
        }
    }

    private void maybeLog() {
        long now = System.currentTimeMillis();
        if (now - lastLog < LOG_INTERVAL_MS || framesMeasured == 0) return;
        lastLog = now;
        StringBuilder sb = new StringBuilder();
        double frame = frameSumMs / framesMeasured;
        sb.append(String.format("[RTBridge] GPU time per pass (average of %d frames, %.2f ms from world start to frame end):",
                framesMeasured, frame));
        for (Map.Entry<String, double[]> e : totals.entrySet()) {
            double ms = e.getValue()[0] / framesMeasured;
            if (ms < 0.02) continue;
            sb.append(String.format("%n    %7.3f ms  %5.1f%%  %s", ms, 100 * ms / frame, e.getKey()));
        }
        RTBridge.LOGGER.info(sb.toString());
        totals.clear();
        framesMeasured = 0;
        frameSumMs = 0;
    }

    private void fail(Throwable t) {
        RTBridge.LOGGER.warn("[RTBridge] GPU pass timing stopped: {}", t.toString());
        instance = null;
    }
}
