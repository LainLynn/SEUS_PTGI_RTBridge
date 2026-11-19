package dev.rtbridge.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanInstance;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.checkpoints.CheckpointExtension;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import dev.rtbridge.RTBridge;
import org.lwjgl.vulkan.VkDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = VulkanDevice.class, remap = false)
abstract class VulkanDeviceMixin {
    @Inject(method = "<init>", at = @At("RETURN"))
    private void rtBridge$onCreated(VulkanInstance instance, VulkanPhysicalDevice physicalDevice, FeatureSet features,
                                    VkDevice vkDevice, long vma, CheckpointExtension checkpoints, CallbackInfo ci) {
        RTBridge.onDeviceCreated((VulkanDevice) (Object) this, physicalDevice);
        dev.rtbridge.RTBridge.hdrOnDeviceCreated((VulkanDevice) (Object) this);
        dev.rtbridge.RayTracing.onDeviceCreated((VulkanDevice) (Object) this);
        dev.rtbridge.GpuProfiler.onDeviceCreated((VulkanDevice) (Object) this);
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void rtBridge$onClose(CallbackInfo ci) {
        dev.rtbridge.GpuProfiler.onDeviceClosing();
        dev.rtbridge.RTBridge.hdrOnDeviceClosing();
        dev.rtbridge.RayTracing.onDeviceClosing();
        RTBridge.onDeviceClosing((VulkanDevice) (Object) this);
    }
}
