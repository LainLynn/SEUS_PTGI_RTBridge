package dev.rtbridge.mixin.iris;

import dev.rtbridge.RayTracing;
import net.irisshaders.iris.pipeline.PipelineManager;
import net.irisshaders.iris.pipeline.WorldRenderingPipeline;
import net.irisshaders.iris.shaderpack.materialmap.NamespacedId;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Map;

/**
 * Before Iris creates the pipeline of another dimension, the ray tracing memory of the old one is released
 * ({@link RayTracing#onDimensionChange}): the old pipeline's targets are still alive for a few frames then, and with
 * everything else a 12 GB card would place the new targets in system memory.
 */
@Mixin(value = PipelineManager.class, remap = false)
public abstract class PipelineManagerMixin {
    @Shadow
    @Final
    private Map<NamespacedId, WorldRenderingPipeline> pipelinesPerDimension;

    @Unique
    private NamespacedId rtbridge$lastDimension;

    @Inject(method = "preparePipeline", at = @At("HEAD"), remap = false)
    private void rtbridge$beforeNewPipeline(NamespacedId dimension, CallbackInfoReturnable<WorldRenderingPipeline> cir) {
        if (pipelinesPerDimension.containsKey(dimension)) return;
        if (rtbridge$lastDimension != null && !rtbridge$lastDimension.equals(dimension)) RayTracing.onDimensionChange();
        rtbridge$lastDimension = dimension;
    }
}
