package dev.rtbridge.mixin.physics;

import dev.rtbridge.PhysicsCapture;
import net.diebuddies.physics.Model;
import net.diebuddies.physics.PhysicsWorld;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.ByteBuffer;

/** Physics Mod frees a model's CPU mesh once it is uploaded: keep a copy of what it uploads for the RT scene. */
@Mixin(value = PhysicsWorld.class, remap = false)
public abstract class PhysicsWorldMixin {
    @Inject(method = "stageModelUpload", at = @At("HEAD"))
    private void rtBridge$onUpload(Model model, ByteBuffer vertices, ByteBuffer indices, int indexCount, CallbackInfoReturnable<Boolean> cir) {
        PhysicsCapture.onUpload((PhysicsWorld) (Object) this, model, vertices, indices, indexCount);
    }

    @Inject(method = "removeModelRenderBuffers", at = @At("HEAD"))
    private void rtBridge$onRemove(Model model, CallbackInfo ci) {
        PhysicsCapture.onRemove(model);
    }
}
