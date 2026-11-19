package dev.rtbridge.mixin.iris;

import dev.rtbridge.PhysicsModCompat;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.programs.ShaderKey;
import net.irisshaders.iris.pipeline.programs.ShaderSupplier;
import net.irisshaders.iris.pipeline.transform.Patch;
import net.irisshaders.iris.shaderpack.programs.ProgramSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Optional;

/**
 * Physics Mod calls these (private) Iris methods from its own Iris hook to build "physics_*" programs, which cannot work
 * on the Vulkan Iris build (see PhysicsModCompat). Hand it an empty program instead of letting Iris throw: Physics Mod
 * then uses its fallback path, without the stack traces on every shader load.
 */
@Mixin(value = IrisRenderingPipeline.class, remap = false)
abstract class PhysicsModIrisMixin {
    @Inject(method = "createShader(Ljava/lang/String;Ljava/util/Optional;Lnet/irisshaders/iris/pipeline/programs/ShaderKey;Lnet/irisshaders/iris/pipeline/transform/Patch;)Lnet/irisshaders/iris/pipeline/programs/ShaderSupplier;",
            at = @At("HEAD"), cancellable = true)
    private void rtBridge$skipPhysicsModShader(String name, Optional<ProgramSource> source, ShaderKey key, Patch patch,
                                               CallbackInfoReturnable<ShaderSupplier> cir) {
        if (PhysicsModCompat.present() && name.startsWith("physics_")) cir.setReturnValue(new ShaderSupplier(key, () -> null));
    }

    @Inject(method = "createShadowShader(Ljava/lang/String;Ljava/util/Optional;Lnet/irisshaders/iris/pipeline/programs/ShaderKey;Lnet/irisshaders/iris/pipeline/transform/Patch;)Lnet/irisshaders/iris/pipeline/programs/ShaderSupplier;",
            at = @At("HEAD"), cancellable = true)
    private void rtBridge$skipPhysicsModShadowShader(String name, Optional<ProgramSource> source, ShaderKey key, Patch patch,
                                                     CallbackInfoReturnable<ShaderSupplier> cir) {
        if (PhysicsModCompat.present() && name.startsWith("physics_")) cir.setReturnValue(new ShaderSupplier(key, () -> null));
    }
}
