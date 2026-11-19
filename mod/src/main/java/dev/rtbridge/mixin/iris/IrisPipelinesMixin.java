package dev.rtbridge.mixin.iris;

import dev.rtbridge.PhysicsModCompat;
import net.irisshaders.iris.pipeline.IrisPipelines;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.programs.ShaderMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Registers other mods' pipelines with Iris before a shader pack's programs are prepared. */
@Mixin(value = IrisPipelines.class, remap = false)
abstract class IrisPipelinesMixin {
    @Inject(method = "preparePrograms", at = @At("HEAD"))
    private static void rtBridge$mapModPipelines(IrisRenderingPipeline pipeline, ShaderMap map, CallbackInfo ci) {
        PhysicsModCompat.mapPipelines();
    }
}
