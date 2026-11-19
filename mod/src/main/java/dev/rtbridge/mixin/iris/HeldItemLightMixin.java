package dev.rtbridge.mixin.iris;

import dev.rtbridge.HeldLights;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** The pack's own held light (heldBlockLightValue, deferred12) is off while the ray traced one ({@link HeldLights}) runs. */
@Mixin(targets = "net.irisshaders.iris.uniforms.IdMapUniforms$HeldItemSupplier", remap = false)
public class HeldItemLightMixin {
    @Inject(method = "getLightValue", at = @At("HEAD"), cancellable = true, remap = false)
    private void rtbridge$rayTracedHeldLight(CallbackInfoReturnable<Integer> cir) {
        if (HeldLights.replacesPackLight()) cir.setReturnValue(0);
    }
}
