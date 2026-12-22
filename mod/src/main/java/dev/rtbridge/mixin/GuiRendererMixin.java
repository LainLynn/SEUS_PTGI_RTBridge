package dev.rtbridge.mixin;

import dev.rtbridge.GpuProfiler;
import net.minecraft.client.gui.render.GuiRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** GPU timing (logTiming): the HUD / GUI as its own segment. */
@Mixin(GuiRenderer.class)
abstract class GuiRendererMixin {
    @Inject(method = "render", at = @At("HEAD"), require = 0)
    private void rtBridge$beforeGui(CallbackInfo ci) {
        GpuProfiler.mark("HUD / GUI");
    }

    @Inject(method = "render", at = @At("RETURN"), require = 0)
    private void rtBridge$afterGui(CallbackInfo ci) {
        GpuProfiler.mark("after HUD / GUI (until the swapchain blit)");
    }
}
