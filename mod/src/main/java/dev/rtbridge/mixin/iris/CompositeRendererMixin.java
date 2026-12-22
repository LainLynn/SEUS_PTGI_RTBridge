package dev.rtbridge.mixin.iris;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.rtbridge.GpuProfiler;
import dev.rtbridge.RTBridge;
import net.irisshaders.iris.gl.framebuffer.ViewportData;
import net.irisshaders.iris.pipeline.CompositeRenderer;
import net.irisshaders.iris.pipeline.programs.CompositeProgram;
import net.irisshaders.iris.targets.RenderTargets;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;

/** Runs DLSS straight after the shader pack's DLSS input pass (identified by the buffers it writes). */
@Mixin(value = CompositeRenderer.class, remap = false)
abstract class CompositeRendererMixin {
    @Shadow
    @Final
    private RenderTargets renderTargets;

    @WrapOperation(method = "renderAll", require = 0,
            at = @At(value = "INVOKE",
                    target = "Lnet/irisshaders/iris/pipeline/programs/CompositeProgram;draw(Ljava/util/List;Lnet/irisshaders/iris/gl/framebuffer/ViewportData;JJ)V"))
    private void rtBridge$afterPassDraw(CompositeProgram program, List<GpuTextureView> outputs, ViewportData viewport,
                                        long gameTime, long frameCounter, Operation<Void> original) {
        String name = ((CompositeProgramAccessor) program).rtBridge$name();
        GpuProfiler.mark(name);
        original.call(program, outputs, viewport, gameTime, frameCounter);
        GpuProfiler.mark("after " + name);
        RTBridge.afterCompositePass(renderTargets, outputs, name);
    }
}
