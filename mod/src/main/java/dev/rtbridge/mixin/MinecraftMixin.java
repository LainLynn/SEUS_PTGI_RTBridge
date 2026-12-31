package dev.rtbridge.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.rtbridge.CpuTimer;
import dev.rtbridge.FrameWarp;
import dev.rtbridge.GpuProfiler;
import dev.rtbridge.RTBridge;
import dev.rtbridge.RayTracing;
import dev.rtbridge.Reflex;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Frame Generation presentation. renderFrame does: [isAcquired #0 guard] ... acquireNextTexture ... isAcquired #1 ->
 * blitFromTexture(encoder, mainColor); encoder.submit(); isAcquired #2 -> present(). In FG "on" mode the present
 * thread owns the swapchain: acquire/blit/present are redirected and Minecraft is told the image is acquired.
 */
@Mixin(value = Minecraft.class, remap = false)
abstract class MinecraftMixin {
    private static final String SURFACE = "Lcom/mojang/renderpearl/api/device/GpuSurface;";

    // ---- Reflex: sleep + markers -------------------------------------------------------------------

    @Inject(method = "runTick(Z)V", at = @At("HEAD"))
    private void rtBridge$reflexFrameStart(boolean advanceGameTime, CallbackInfo ci) {
        FrameWarp.afterPoll(); // (the game polls its events just before runTick)
        Reflex.frameStart();
    }

    @Inject(method = "renderFrame(Z)V", at = @At("HEAD"))
    private void rtBridge$reflexRenderStart(boolean renderLevel, CallbackInfo ci) {
        Reflex.marker(Reflex.SIMULATION_END);
        Reflex.marker(Reflex.RENDERSUBMIT_START);
    }

    @WrapOperation(method = "renderFrame(Z)V", at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;submit()V"))
    private void rtBridge$submit(CommandEncoder encoder, Operation<Void> original) {
        original.call(encoder);
        Reflex.marker(Reflex.RENDERSUBMIT_END);
    }

    @WrapOperation(method = "renderFrame(Z)V", at = @At(value = "INVOKE", target = SURFACE + "acquireNextTexture()V"))
    private void rtBridge$acquire(GpuSurface surface, Operation<Void> original) {
        long fgStart = CpuTimer.start();
        boolean fgPresents = RTBridge.fgBeginFrame();
        CpuTimer.add(CpuTimer.FG_FRAME_START, fgStart);
        if (fgPresents) return;
        original.call(surface);
    }

    @WrapOperation(method = "renderFrame(Z)V", at = @At(value = "INVOKE", target = SURFACE + "isAcquired()Z", ordinal = 1))
    private boolean rtBridge$acquiredBeforeBlit(GpuSurface surface, Operation<Boolean> original) {
        return RTBridge.fgPresentingThisFrame() || original.call(surface);
    }

    @WrapOperation(method = "renderFrame(Z)V", at = @At(value = "INVOKE", target = SURFACE + "isAcquired()Z", ordinal = 2))
    private boolean rtBridge$acquiredBeforePresent(GpuSurface surface, Operation<Boolean> original) {
        return RTBridge.fgPresentingThisFrame() || original.call(surface);
    }

    @WrapOperation(method = "renderFrame(Z)V", at = @At(value = "INVOKE",
            target = SURFACE + "blitFromTexture(Lcom/mojang/renderpearl/api/commands/CommandEncoder;Lcom/mojang/renderpearl/api/textures/GpuTextureView;)V"))
    private void rtBridge$blit(GpuSurface surface, CommandEncoder encoder, GpuTextureView source, Operation<Void> original) {
        GpuProfiler.endFrame();
        CpuTimer.endFrame();
        RayTracing.endOfFrame();
        source = RTBridge.hdrCompose(encoder, source); // HDR swapchain: the PQ encoded frame
        if (RTBridge.fgPresentingThisFrame()) {
            long handoffStart = CpuTimer.start();
            RTBridge.fgHandoff(source);
            CpuTimer.add(CpuTimer.FG_HANDOFF, handoffStart);
            return;
        }
        RTBridge.fgSkipFrame();
        original.call(surface, encoder, source);
    }

    @WrapOperation(method = "renderFrame(Z)V", at = @At(value = "INVOKE", target = SURFACE + "present()V"))
    private void rtBridge$present(GpuSurface surface, Operation<Void> original) {
        Reflex.marker(Reflex.PRESENT_START);
        if (RTBridge.fgPresentingThisFrame()) {
            RTBridge.fgQueuePresent();
        } else {
            original.call(surface);
        }
        Reflex.marker(Reflex.PRESENT_END);
    }
}
