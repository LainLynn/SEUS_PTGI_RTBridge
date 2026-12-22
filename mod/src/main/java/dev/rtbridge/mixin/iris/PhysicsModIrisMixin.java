package dev.rtbridge.mixin.iris;

import dev.rtbridge.PhysicsModCompat;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.programs.ShaderKey;
import net.irisshaders.iris.pipeline.programs.ShaderSupplier;
import net.irisshaders.iris.pipeline.transform.Patch;
import net.irisshaders.iris.shaderpack.programs.ProgramSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Optional;

/**
 * Physics Mod calls these (private) Iris methods from its own Iris hook to build "physics_*" programs. Its ocean, liquid
 * and smoke programs cannot work on the Vulkan Iris build (see PhysicsModCompat: the ocean is drawn with the pack's water
 * program instead): hand it an empty program for those instead of letting Iris throw.
 *
 * Its other programs ("physics_" + an Iris shader key, e.g. physics_entities_cutout_diffuse) are left alone: since
 * Physics Mod 3.2.8 they draw its objects (doors, lanterns...) on the Vulkan build, supplying the vertex colour,
 * lightmap and normal its vertex format lacks. Skipping them drew those objects black.
 */
@Mixin(value = IrisRenderingPipeline.class, remap = false)
abstract class PhysicsModIrisMixin {
    @Inject(method = "createShader(Ljava/lang/String;Ljava/util/Optional;Lnet/irisshaders/iris/pipeline/programs/ShaderKey;Lnet/irisshaders/iris/pipeline/transform/Patch;)Lnet/irisshaders/iris/pipeline/programs/ShaderSupplier;",
            at = @At("HEAD"), cancellable = true)
    private void rtBridge$skipPhysicsModShader(String name, Optional<ProgramSource> source, ShaderKey key, Patch patch,
                                               CallbackInfoReturnable<ShaderSupplier> cir) {
        if (rtBridge$replaced(name)) cir.setReturnValue(new ShaderSupplier(key, () -> null));
    }

    @Inject(method = "createShadowShader(Ljava/lang/String;Ljava/util/Optional;Lnet/irisshaders/iris/pipeline/programs/ShaderKey;Lnet/irisshaders/iris/pipeline/transform/Patch;)Lnet/irisshaders/iris/pipeline/programs/ShaderSupplier;",
            at = @At("HEAD"), cancellable = true)
    private void rtBridge$skipPhysicsModShadowShader(String name, Optional<ProgramSource> source, ShaderKey key, Patch patch,
                                                     CallbackInfoReturnable<ShaderSupplier> cir) {
        if (rtBridge$replaced(name)) cir.setReturnValue(new ShaderSupplier(key, () -> null));
    }

    @Unique
    private static boolean rtBridge$replaced(String name) {
        return PhysicsModCompat.present()
                && (name.startsWith("physics_ocean") || name.startsWith("physics_liquid") || name.startsWith("physics_smoke"));
    }
}
