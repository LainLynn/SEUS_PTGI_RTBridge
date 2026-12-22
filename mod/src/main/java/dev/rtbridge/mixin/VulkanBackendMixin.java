package dev.rtbridge.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import dev.rtbridge.RTBridge;
import dev.rtbridge.RayTracing;
import it.unimi.dsi.fastutil.ints.Int2IntMap;
import org.lwjgl.vulkan.VkDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = VulkanBackend.class, remap = false)
abstract class VulkanBackendMixin {
    /** Adds DLSS's device extensions/features to the set Minecraft passes to vkCreateDevice. */
    @WrapOperation(
            method = "createDevice(Lcom/mojang/renderpearl/api/device/GpuDebugOptions;)Lcom/mojang/renderpearl/api/device/GpuDevice;",
            at = @At(value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanBackend;createDevice(Lcom/mojang/renderpearl/backend/vulkan/init/FeatureSet;Lcom/mojang/renderpearl/backend/vulkan/VulkanPhysicalDevice;)Lorg/lwjgl/vulkan/VkDevice;"))
    private VkDevice rtBridge$addDlssDeviceFeatures(FeatureSet features, VulkanPhysicalDevice physicalDevice,
                                                    Operation<VkDevice> original) {
        return original.call(RayTracing.extendDeviceFeatures(RTBridge.extendDeviceFeatures(features, physicalDevice), physicalDevice), physicalDevice);
    }

    /** One extra graphics-family queue for the Frame Generation present thread. */
    @WrapOperation(
            method = "createDevice(Lcom/mojang/renderpearl/backend/vulkan/init/FeatureSet;Lcom/mojang/renderpearl/backend/vulkan/VulkanPhysicalDevice;)Lorg/lwjgl/vulkan/VkDevice;",
            at = @At(value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanPhysicalDevice;queueFamilyCreateInfoMap()Lit/unimi/dsi/fastutil/ints/Int2IntMap;"))
    private static Int2IntMap rtBridge$extraPresentQueue(VulkanPhysicalDevice physicalDevice, Operation<Int2IntMap> original) {
        return RTBridge.extendQueues(physicalDevice, original.call(physicalDevice));
    }
}
