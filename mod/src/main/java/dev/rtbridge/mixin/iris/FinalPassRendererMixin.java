package dev.rtbridge.mixin.iris;

import dev.rtbridge.RTBridge;
import net.irisshaders.iris.pipeline.FinalPassRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Frame Generation: the shader pack's final image is complete here, before Minecraft draws the HUD. */
@Mixin(value = FinalPassRenderer.class, remap = false)
abstract class FinalPassRendererMixin {
    @Shadow
    @Final
    private com.google.common.collect.ImmutableList<?> swapPasses;
    @Shadow
    @Final
    private net.irisshaders.iris.targets.RenderTargets renderTargets;
    private static boolean rtBridge$loggedSwaps;

    @Inject(method = "renderFinalPass", at = @At("HEAD"), require = 0)
    private void rtBridge$beforeFinalPass(CallbackInfo ci) {
        dev.rtbridge.GpuProfiler.mark("final pass");
        if (!rtBridge$loggedSwaps) {
            rtBridge$loggedSwaps = true;
            // which buffers Iris copies back (alt -> main) after the final pass every frame: not cleared each frame
            // and flipped an odd number of times
            StringBuilder sb = new StringBuilder();
            try {
                for (Object pass : swapPasses) {
                    java.lang.reflect.Field f = pass.getClass().getDeclaredField("target");
                    f.setAccessible(true);
                    int target = f.getInt(pass);
                    var rt = renderTargets.get(target);
                    sb.append(" colortex").append(target).append(rt != null ? " (" + rt.getWidth() + "x" + rt.getHeight() + ")" : "");
                }
            } catch (ReflectiveOperationException | RuntimeException e) {
                sb.append(" (unreadable: ").append(e).append(')');
            }
            RTBridge.LOGGER.info("[RTBridge] Iris copies these buffers back after the final pass every frame:{}", sb.length() == 0 ? " none" : sb);
        }
    }

    @Inject(method = "renderFinalPass", require = 0, at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Lnet/irisshaders/iris/pipeline/programs/CompositeProgram;draw(Ljava/util/List;Lnet/irisshaders/iris/gl/framebuffer/ViewportData;JJ)V"))
    private void rtBridge$afterFinalDraw(CallbackInfo ci) {
        dev.rtbridge.GpuProfiler.mark("final pass: buffer copies back (Iris)");
    }

    @Inject(method = "renderFinalPass", at = @At("RETURN"), require = 0)
    private void rtBridge$afterFinalPass(CallbackInfo ci) {
        dev.rtbridge.GpuProfiler.mark("after final pass: RT debug views");
        dev.rtbridge.RayTracing.afterFinalPass(); // before the FG HUD-less copy, so it sees the debug view
        dev.rtbridge.GpuProfiler.mark("after final pass: FG HUD-less copy");
        RTBridge.afterFinalPass();
        dev.rtbridge.GpuProfiler.mark("after final pass: hand-off to HUD / GUI");
    }
}
