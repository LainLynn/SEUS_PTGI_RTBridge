package dev.rtbridge.mixin.iris;

import dev.rtbridge.RTBridge;
import net.irisshaders.iris.targets.RenderTarget;
import net.irisshaders.iris.targets.RenderTargets;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Lets DLSS write its result straight into a colortex (needs STORAGE usage, set before any framebuffer exists). */
@Mixin(value = RenderTargets.class, remap = false)
abstract class RenderTargetsMixin {
    @Shadow
    @Final
    private RenderTarget[] targets;

    @Inject(method = "create(I)V", at = @At("RETURN"), require = 0)
    private void rtBridge$afterCreate(int index, CallbackInfo ci) {
        if (index >= 0 && index < targets.length) RTBridge.onRenderTargetCreated(index, targets[index]);
    }
}
