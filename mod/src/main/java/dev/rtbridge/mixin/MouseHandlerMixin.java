package dev.rtbridge.mixin;

import dev.rtbridge.FrameWarp;
import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Frame Warp: which mouse motion the game has seen, and when it turned the player by it. */
@Mixin(value = MouseHandler.class, remap = false)
abstract class MouseHandlerMixin {
    @Inject(method = "onMove", at = @At("HEAD"))
    private void rtBridge$onMove(long window, double x, double y, double dx, double dy, CallbackInfo ci) {
        FrameWarp.onMouseMove(dx, dy);
    }

    @Inject(method = "grabMouse", at = @At("RETURN"))
    private void rtBridge$onGrab(CallbackInfo ci) {
        FrameWarp.onMouseGrabbed();
    }

    @Inject(method = "handleAccumulatedMovement", at = @At("RETURN"))
    private void rtBridge$afterTurn(CallbackInfo ci) {
        FrameWarp.afterPlayerTurned();
    }
}
