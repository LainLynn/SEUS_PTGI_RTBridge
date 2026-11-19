package dev.rtbridge.mixin.physics;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.rtbridge.PhysicsCapture;
import net.diebuddies.physics.Model;
import net.diebuddies.physics.PhysicsWorld;
import net.diebuddies.render.MainRenderer;
import net.minecraft.client.renderer.DynamicGpuData;
import org.joml.Matrix4f;
import com.llamalad7.mixinextras.sugar.Local;
import net.diebuddies.physics.PhysicsRenderable;
import org.joml.FrustumIntersection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Physics Mod's rigid bodies (broken blocks, plants, items...) for the RT scene: every model it queues for drawing
 * this frame, with its final model-view matrix and tint. Objects outside the camera's view (which Physics Mod culls)
 * still go into the RT scene for their shadows: the frustum test lets them through, and their draw is skipped by
 * handing Physics Mod no render buffers for them (it skips models without).
 */
@Mixin(value = MainRenderer.class, remap = false)
public abstract class MainRendererMixin {
    @Shadow
    private Matrix4f currentPose;

    /** The object being queued is outside the view: into the RT scene only. */
    @Unique
    private boolean rtBridge$offscreen;

    @Inject(method = "queueDrawCall", at = @At("HEAD"))
    private void rtBridge$beginObject(CallbackInfo ci) {
        rtBridge$offscreen = false;
    }

    @WrapOperation(method = "queueDrawCall", at = @At(value = "INVOKE", target = "Lorg/joml/FrustumIntersection;testSphere(FFFF)Z"))
    private boolean rtBridge$frustum(FrustumIntersection frustum, float x, float y, float z, float r, Operation<Boolean> original) {
        boolean visible = original.call(frustum, x, y, z, r);
        if (!visible && PhysicsCapture.wantsOffscreen()) {
            rtBridge$offscreen = true;
            return true;
        }
        return visible;
    }

    @Inject(method = "prepareMainRendering", at = @At("HEAD"))
    private void rtBridge$beginFrame(CallbackInfo ci) {
        PhysicsCapture.beginFrame();
    }

    @WrapOperation(method = "queueDrawCall", at = @At(value = "INVOKE",
            target = "Lnet/diebuddies/physics/PhysicsWorld;getRenderSlice(Lnet/diebuddies/physics/Model;)Lnet/diebuddies/physics/PhysicsWorld$ModelRenderBufferSlice;"))
    private PhysicsWorld.ModelRenderBufferSlice rtBridge$model(PhysicsWorld world, Model model, Operation<PhysicsWorld.ModelRenderBufferSlice> original,
                                                              @Local PhysicsRenderable renderable) {
        PhysicsWorld.ModelRenderBufferSlice slice = original.call(world, model);
        if (rtBridge$offscreen) {
            if (slice != null)
                PhysicsCapture.onOffscreen(model, ((MainRenderer) (Object) this).viewMatrix, currentPose,
                        renderable.getRed(), renderable.getGreen(), renderable.getBlue());
            return null; // not drawn
        }
        PhysicsCapture.onModel(model);
        return slice;
    }

    @WrapOperation(method = "queueDrawCall", at = @At(value = "INVOKE",
            target = "Lnet/diebuddies/render/MainRenderer;createTransformUniform(Lorg/joml/Matrix4f;FFFFLorg/joml/Matrix4f;)Lnet/minecraft/client/renderer/DynamicGpuData$Transform;"))
    private DynamicGpuData.Transform rtBridge$transform(Matrix4f pose, float r, float g, float b, float a, Matrix4f textureMatrix,
                                                       Operation<DynamicGpuData.Transform> original) {
        PhysicsCapture.onTransform(((MainRenderer) (Object) this).viewMatrix, pose, r, g, b, textureMatrix);
        return original.call(pose, r, g, b, a, textureMatrix);
    }
}
