package dev.rtbridge.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface;
import org.lwjgl.vulkan.VkQueue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Swapchain internals for Frame Generation's extra presents. */
@Mixin(value = VulkanGpuSurface.class, remap = false)
public interface VulkanGpuSurfaceAccessor {
    @Accessor("swapchain")
    long rtBridge$swapchain();

    @Accessor("presentQueue")
    VkQueue rtBridge$presentQueue();

    @Accessor("swapchainWidth")
    int rtBridge$width();

    @Accessor("swapchainHeight")
    int rtBridge$height();

    @Accessor("swapchainOutOfDate")
    void rtBridge$setOutOfDate(boolean outOfDate);

    /** Minecraft's isSuboptimal() (which triggers swapchain recreation) only reads this flag. */
    @Accessor("swapchainSuboptimal")
    void rtBridge$setSuboptimal(boolean suboptimal);
}
