package dev.rtbridge.mixin;

import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import net.minecraft.client.renderer.RenderPipelines;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Slice;

/**
 * Lightning: depth test, but no depth writes. Vanilla's lightning pipeline writes depth; with a shader pack the bolt
 * goes into the deferred G-buffer pass (gbuffers_lightning), where its depth would sit over pixels that have no
 * surface data of the bolt - the pack adds the bolt as light of its own instead (see {@link dev.rtbridge.Lightning}).
 */
@Mixin(value = RenderPipelines.class, remap = false)
abstract class RenderPipelinesMixin {
    @ModifyArg(method = "<clinit>",
            slice = @Slice(from = @At(value = "CONSTANT", args = "stringValue=core/rendertype_lightning")),
            at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/pipeline/RenderPipeline$Builder;withDepthStencilState(Lcom/mojang/renderpearl/api/pipeline/DepthStencilState;)Lcom/mojang/renderpearl/api/pipeline/RenderPipeline$Builder;",
                    ordinal = 0))
    private static DepthStencilState rtBridge$lightningNoDepthWrite(DepthStencilState state) {
        return new DepthStencilState(state.depthTest(), false, state.depthBiasScaleFactor(), state.depthBiasConstant());
    }
}
