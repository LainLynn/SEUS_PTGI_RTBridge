package dev.rtbridge.mixin.iris;

import dev.rtbridge.GpuProfiler;
import dev.rtbridge.StarSky;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** GPU pass timing (logTiming): marks along Iris's world rendering; the night sky upload (StarSky) at its start. */
@Mixin(value = IrisRenderingPipeline.class, remap = false)
abstract class IrisRenderingPipelineMixin {
    @Inject(method = "beginLevelRendering", at = @At("HEAD"), require = 0)
    private void rtBridge$frameStart(CallbackInfo ci) {
        GpuProfiler.beginFrame();
        StarSky.beforeLevel(); // the night sky data for a newly loaded pack
    }

    @Inject(method = "renderShadows", at = @At("HEAD"), require = 0)
    private void rtBridge$shadowsStart(CallbackInfo ci) {
        GpuProfiler.mark("shadow pass: setup, clears");
    }

    @Inject(method = "renderShadows", at = @At("RETURN"), require = 0)
    private void rtBridge$shadowsEnd(CallbackInfo ci) {
        GpuProfiler.mark("main geometry (terrain, entities, gbuffers)");
    }

    @Inject(method = "beginTranslucents", at = @At("RETURN"), require = 0)
    private void rtBridge$translucents(CallbackInfo ci) {
        GpuProfiler.mark("translucent geometry (water, glass, particles)");
    }

    @Inject(method = "beginHand", at = @At("HEAD"), require = 0)
    private void rtBridge$hand(CallbackInfo ci) {
        GpuProfiler.mark("hand");
    }

    @Inject(method = "finalizeLevelRendering", at = @At("HEAD"), require = 0)
    private void rtBridge$finalize(CallbackInfo ci) {
        GpuProfiler.mark("end of world geometry");
    }
}
