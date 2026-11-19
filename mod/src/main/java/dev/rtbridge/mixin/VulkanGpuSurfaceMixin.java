package dev.rtbridge.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface;
import dev.rtbridge.RTBridge;
import dev.rtbridge.Reflex;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPresentIdKHR;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR;
import org.lwjgl.vulkan.VkSwapchainLatencyCreateInfoNV;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.LongBuffer;

/**
 * Frame Generation: the present thread must be idle before Minecraft recreates or destroys the swapchain.
 * Reflex: swapchains are created latency-enabled; Minecraft's own presents carry the frame's present ID.
 */
@Mixin(value = VulkanGpuSurface.class, remap = false)
abstract class VulkanGpuSurfaceMixin {
    @Inject(method = "configure", at = @At("HEAD"))
    private void rtBridge$beforeConfigure(CallbackInfo ci) {
        RTBridge.beforeSwapchainChange();
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void rtBridge$beforeClose(CallbackInfo ci) {
        RTBridge.beforeSwapchainChange();
    }

    @WrapOperation(method = "configure", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/vulkan/KHRSwapchain;vkCreateSwapchainKHR(Lorg/lwjgl/vulkan/VkDevice;Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Ljava/nio/LongBuffer;)I"))
    private int rtBridge$createSwapchain(VkDevice device, VkSwapchainCreateInfoKHR info, VkAllocationCallbacks allocator,
                                        LongBuffer swapchain, Operation<Integer> original) {
        dev.rtbridge.Hdr.adjustSwapchain(info);
        if (!RTBridge.reflexAvailable()) {
            int r = original.call(device, info, allocator, swapchain);
            if (r == 0) dev.rtbridge.Hdr.afterSwapchainCreated(device, swapchain.get(0));
            return r;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSwapchainLatencyCreateInfoNV latency = VkSwapchainLatencyCreateInfoNV.calloc(stack).sType$Default()
                    .latencyModeEnable(true).pNext(info.pNext());
            info.pNext(latency.address());
            int r = original.call(device, info, allocator, swapchain);
            info.pNext(latency.pNext());
            if (r == 0) dev.rtbridge.Hdr.afterSwapchainCreated(device, swapchain.get(0));
            Reflex.onSwapchainCreated();
            return r;
        }
    }

    /** HDR output: an HDR10 swapchain format when hdr=true (else Minecraft's own sRGB pick). */
    @Inject(method = "pickSwapchainSurfaceFormat", at = @At("HEAD"), cancellable = true)
    private void rtBridge$pickFormat(org.lwjgl.vulkan.VkSurfaceFormatKHR.Buffer formats,
                                     org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<org.lwjgl.vulkan.VkSurfaceFormatKHR> cir) {
        org.lwjgl.vulkan.VkSurfaceFormatKHR hdr = dev.rtbridge.Hdr.pickHdrFormat(formats);
        if (hdr != null) cir.setReturnValue(hdr);
    }

    @WrapOperation(method = "present", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/vulkan/KHRSwapchain;vkQueuePresentKHR(Lorg/lwjgl/vulkan/VkQueue;Lorg/lwjgl/vulkan/VkPresentInfoKHR;)I"))
    private int rtBridge$present(VkQueue queue, VkPresentInfoKHR info, Operation<Integer> original) {
        long id = Reflex.presentId();
        if (id == 0) return original.call(queue, info);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPresentIdKHR presentId = VkPresentIdKHR.calloc(stack).sType$Default()
                    .swapchainCount(1).pPresentIds(stack.longs(id)).pNext(info.pNext());
            info.pNext(presentId.address());
            int r = original.call(queue, info);
            info.pNext(presentId.pNext());
            return r;
        }
    }
}
