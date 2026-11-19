package dev.rtbridge.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.backend.vulkan.VulkanInstance;
import dev.rtbridge.RTBridge;
import org.lwjgl.PointerBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * HDR output: VK_EXT_swapchain_colorspace on the instance (for the HDR10 swapchain colour space). Minecraft enables
 * the instance extensions SDL asks for; this adds one to SDL's list.
 */
@Mixin(value = VulkanInstance.class, remap = false)
abstract class VulkanInstanceMixin {
    @WrapOperation(method = "<init>", require = 0, at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/sdl/SDLVulkan;SDL_Vulkan_GetInstanceExtensions()Lorg/lwjgl/PointerBuffer;"))
    private static PointerBuffer rtBridge$hdrInstanceExtension(Operation<PointerBuffer> original) {
        return RTBridge.hdrInstanceExtensions(original.call());
    }
}
