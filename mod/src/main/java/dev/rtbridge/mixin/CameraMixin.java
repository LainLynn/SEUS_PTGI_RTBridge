package dev.rtbridge.mixin;

import dev.rtbridge.FrameWarp;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Frame Warp: the frame is drawn from where the mouse is expected to point when it is shown, with a hidden margin. */
@Mixin(value = Camera.class, remap = false)
abstract class CameraMixin {
    @Shadow private float yRot;
    @Shadow private float xRot;
    @Shadow private float fov;
    @Shadow private float hudFov;

    @Shadow protected abstract void setRotation(float yRot, float xRot);

    // (before the frustum and the matrices are made from the rotation)
    @Inject(method = "alignWithEntity", at = @At("RETURN"))
    private void rtBridge$drawAhead(float partialTicks, CallbackInfo ci) {
        float[] lead = FrameWarp.cameraLead((Camera) (Object) this);
        if (lead != null) setRotation(yRot + lead[0], xRot + lead[1]);
    }

    // (before the frustum and the projection are made from the field of view; the hand has its own)
    @Inject(method = "update", at = @At(value = "FIELD", target = "Lnet/minecraft/client/Camera;hudFov:F",
            opcode = 181 /* PUTFIELD */, shift = At.Shift.AFTER))
    private void rtBridge$widen(DeltaTracker deltaTracker, CallbackInfo ci) {
        float shown = FrameWarp.widen((Camera) (Object) this);
        if (shown >= 1f) return;
        fov = rtBridge$wider(fov, shown);
        hudFov = rtBridge$wider(hudFov, shown);
    }

    @Unique
    private static float rtBridge$wider(float degrees, float shown) {
        return (float) Math.toDegrees(2.0 * Math.atan(Math.tan(Math.toRadians(degrees) * 0.5) / shown));
    }
}
