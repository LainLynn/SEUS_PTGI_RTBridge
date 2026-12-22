package dev.rtbridge.mixin;

import com.mojang.renderpearl.backend.vulkan.DestructionQueue;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Exposes the encoder's (lazily begun) current frame command buffer. */
@Mixin(value = VulkanCommandEncoder.class, remap = false)
public interface VulkanCommandEncoderAccessor {
    @Invoker("commandBuffer")
    VkCommandBuffer rtBridge$commandBuffer();

    /** Timeline semaphore signalled by each submit() with the submit index. */
    @Accessor("submitSemaphore")
    long rtBridge$submitSemaphore();

    @Accessor("currentSubmitIndex")
    long rtBridge$currentSubmitIndex();

    /** Destroyed objects wait here until their frame's GPU work is done (a few submits). */
    @Accessor("destroyQueue")
    DestructionQueue<?> rtBridge$destroyQueue();
}
