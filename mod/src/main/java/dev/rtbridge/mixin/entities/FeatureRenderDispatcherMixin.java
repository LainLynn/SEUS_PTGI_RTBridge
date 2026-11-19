package dev.rtbridge.mixin.entities;

import dev.rtbridge.EntityCapture;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Entity vertices are still on the CPU right before the staged buffer uploads them. */
@Mixin(value = FeatureRenderDispatcher.class, remap = false)
abstract class FeatureRenderDispatcherMixin {
    @Shadow @Final private StagedVertexBuffer stagedVertexBuffer;

    @Inject(method = "prepareFrameWithContext", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/StagedVertexBuffer;upload()V"))
    private void rtBridge$beforeUpload(CallbackInfoReturnable<FeatureRenderDispatcher.PreparedFrame> cir) {
        EntityCapture.beforeUpload(stagedVertexBuffer);
    }
}
