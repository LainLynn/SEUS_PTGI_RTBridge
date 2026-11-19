package dev.rtbridge.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.rtbridge.Reflex;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkLatencySubmissionPresentIdNV;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSubmitInfo2;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Reflex: tag Minecraft's queue submissions with the current frame's present ID. */
@Mixin(targets = "com.mojang.renderpearl.backend.vulkan.VulkanQueue$Submission", remap = false)
abstract class VulkanQueueSubmissionMixin {
    @WrapOperation(method = "close", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/vulkan/KHRSynchronization2;vkQueueSubmit2KHR(Lorg/lwjgl/vulkan/VkQueue;Lorg/lwjgl/vulkan/VkSubmitInfo2$Buffer;J)I"))
    private int rtBridge$submit(VkQueue queue, VkSubmitInfo2.Buffer submits, long fence, Operation<Integer> original) {
        long id = Reflex.presentId();
        if (id == 0 || submits == null) return original.call(queue, submits, fence);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            int n = submits.remaining();
            long[] previous = new long[n];
            for (int i = 0; i < n; i++) {
                VkSubmitInfo2 s = submits.get(submits.position() + i);
                previous[i] = s.pNext();
                VkLatencySubmissionPresentIdNV tag = VkLatencySubmissionPresentIdNV.calloc(stack).sType$Default()
                        .presentID(id).pNext(previous[i]);
                s.pNext(tag.address());
            }
            int r = original.call(queue, submits, fence);
            for (int i = 0; i < n; i++) submits.get(submits.position() + i).pNext(previous[i]);
            return r;
        }
    }
}
