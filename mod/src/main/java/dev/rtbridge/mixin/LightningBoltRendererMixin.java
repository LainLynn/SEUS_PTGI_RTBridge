package dev.rtbridge.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.rtbridge.Lightning;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.LightningBoltRenderer;
import net.minecraft.client.renderer.entity.state.LightningBoltRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Lightning bolts: RTBridge's branching bolt instead of vanilla's (see {@link Lightning}). */
@Mixin(value = LightningBoltRenderer.class, remap = false)
abstract class LightningBoltRendererMixin {
    @Inject(method = "submit(Lnet/minecraft/client/renderer/entity/state/LightningBoltRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V",
            at = @At("HEAD"), cancellable = true)
    private void rtBridge$submit(LightningBoltRenderState state, PoseStack poseStack, SubmitNodeCollector collector, CameraRenderState camera,
                                 CallbackInfo ci) {
        Lightning.submit(state, poseStack, collector, camera);
        ci.cancel();
    }
}
