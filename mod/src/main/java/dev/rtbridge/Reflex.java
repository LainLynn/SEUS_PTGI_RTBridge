package dev.rtbridge;

import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface;
import dev.rtbridge.mixin.FrontendGpuSurfaceAccessor;
import dev.rtbridge.mixin.VulkanGpuSurfaceAccessor;
import net.minecraft.client.Minecraft;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.NVLowLatency2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkLatencySleepInfoNV;
import org.lwjgl.vulkan.VkLatencySleepModeInfoNV;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreTypeCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreWaitInfo;
import org.lwjgl.vulkan.VkSetLatencyMarkerInfoNV;

import java.nio.LongBuffer;

/**
 * NVIDIA Reflex via VK_NV_low_latency2. Per frame (Minecraft.runTick): latency sleep, then markers around
 * simulation, render submission and present. Present IDs: frame N presents as 2N; with Frame Generation the
 * generated frame before it is 2N-1 (IDs must strictly increase per swapchain).
 */
public final class Reflex {
    public static final int SIMULATION_START = 0, SIMULATION_END = 1, RENDERSUBMIT_START = 2, RENDERSUBMIT_END = 3,
            PRESENT_START = 4, PRESENT_END = 5, INPUT_SAMPLE = 6;

    /** VK_NV_low_latency2 + VK_KHR_present_id (and the presentId feature) were enabled on the device. */
    static boolean available;

    private static VulkanDevice device;
    private static DlssConfig config;
    private static long semaphore;
    private static long sleepValue;
    private static long frameId;
    private static boolean frameActive;
    private static long modeSwapchain;
    private static int modeApplied = -1;
    private static boolean loggedActive;
    private static int failures;

    private Reflex() {}

    static void init(VulkanDevice d, DlssConfig c) {
        if (!available) return;
        device = d;
        config = c;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSemaphoreTypeCreateInfo type = VkSemaphoreTypeCreateInfo.calloc(stack).sType$Default()
                    .semaphoreType(VK12.VK_SEMAPHORE_TYPE_TIMELINE).initialValue(0);
            VkSemaphoreCreateInfo ci = VkSemaphoreCreateInfo.calloc(stack).sType$Default().pNext(type.address());
            LongBuffer out = stack.mallocLong(1);
            if (VK10.vkCreateSemaphore(d.vkDevice(), ci, null, out) != VK10.VK_SUCCESS) {
                available = false;
                RTBridge.LOGGER.warn("[RTBridge] Reflex disabled: could not create its timeline semaphore");
                return;
            }
            semaphore = out.get(0);
        }
        RTBridge.LOGGER.info("[RTBridge] Reflex (VK_NV_low_latency2) available");
    }

    /** Present ID of the current frame's real present (0 if Reflex is not active this frame). */
    public static long presentId() {
        return frameActive ? frameId * 2 : 0;
    }

    public static boolean frameActive() {
        return frameActive;
    }

    /** A swapchain was (re)created: the latency mode must be applied to it again. */
    public static void onSwapchainCreated() {
        modeSwapchain = 0;
    }

    private static long swapchain() {
        GpuSurface surface = Minecraft.getInstance().windowSurface();
        if (surface == null) return 0;
        return ((FrontendGpuSurfaceAccessor) surface).rtBridge$backend() instanceof VulkanGpuSurface backend
                ? ((VulkanGpuSurfaceAccessor) backend).rtBridge$swapchain() : 0;
    }

    /** Start of a game-loop iteration: Reflex sleep, then simulation-start / input markers. */
    public static void frameStart() {
        frameActive = false;
        if (!available || device == null || failures >= 5) return;
        config.refresh();
        frameId++;
        long sc = swapchain();
        if (sc == 0) return;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            int desired = config.reflex;
            if (sc != modeSwapchain || desired != modeApplied) {
                VkLatencySleepModeInfoNV mode = VkLatencySleepModeInfoNV.calloc(stack).sType$Default()
                        .lowLatencyMode(desired > 0).lowLatencyBoost(desired == 2).minimumIntervalUs(0);
                int r = NVLowLatency2.vkSetLatencySleepModeNV(device.vkDevice(), sc, mode);
                if (r != VK10.VK_SUCCESS) {
                    failures++;
                    RTBridge.LOGGER.warn("[RTBridge] Reflex: setting latency mode failed (VkResult {})", r);
                    return;
                }
                modeSwapchain = sc;
                modeApplied = desired;
                RTBridge.LOGGER.info("[RTBridge] Reflex {}", new String[]{"off", "on", "on + boost"}[desired]);
            }
            if (desired == 0) return;
            frameActive = true;

            VkLatencySleepInfoNV sleep = VkLatencySleepInfoNV.calloc(stack).sType$Default()
                    .signalSemaphore(semaphore).value(++sleepValue);
            if (NVLowLatency2.vkLatencySleepNV(device.vkDevice(), sc, sleep) == VK10.VK_SUCCESS) {
                VkSemaphoreWaitInfo wait = VkSemaphoreWaitInfo.calloc(stack).sType$Default()
                        .semaphoreCount(1).pSemaphores(stack.longs(semaphore)).pValues(stack.longs(sleepValue));
                long waitStart = CpuTimer.start();
                VK12.vkWaitSemaphores(device.vkDevice(), wait, 100_000_000L); // at most 100 ms
                CpuTimer.add(CpuTimer.REFLEX_SLEEP, waitStart);
            }
            if (!loggedActive) {
                loggedActive = true;
                RTBridge.LOGGER.info("[RTBridge] Reflex sleeping and marking frames");
            }
        } catch (Throwable t) {
            failures++;
            frameActive = false;
            RTBridge.LOGGER.error("[RTBridge] Reflex frame start failed", t);
            return;
        }
        marker(SIMULATION_START);
        marker(INPUT_SAMPLE);
    }

    public static void marker(int marker) {
        if (!frameActive) return;
        long sc = swapchain();
        if (sc == 0) return;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSetLatencyMarkerInfoNV info = VkSetLatencyMarkerInfoNV.calloc(stack).sType$Default()
                    .presentID(frameId * 2).marker(marker);
            NVLowLatency2.vkSetLatencyMarkerNV(device.vkDevice(), sc, info);
        }
    }
}
