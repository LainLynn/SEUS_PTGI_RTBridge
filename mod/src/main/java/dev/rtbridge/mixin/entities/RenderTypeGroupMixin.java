package dev.rtbridge.mixin.entities;

import dev.rtbridge.EntityCapture;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/** Remembers each draw's render type (for the ray tracing entity capture). */
@Mixin(targets = "net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer$Group", remap = false)
abstract class RenderTypeGroupMixin {
    @Shadow @Final private List<StagedVertexBuffer.Draw> draws;
    @Shadow @Final private List<PreparedRenderType> drawRenderTypes;

    @Inject(method = "getOrAddDraw", at = @At("RETURN"))
    private void rtBridge$rememberType(RenderType renderType, CallbackInfoReturnable<StagedVertexBuffer.Draw> cir) {
        StagedVertexBuffer.Draw draw = cir.getReturnValue();
        int index = draws.lastIndexOf(draw);
        if (index >= 0 && index < drawRenderTypes.size()) EntityCapture.onDraw(draw, drawRenderTypes.get(index));
    }
}
