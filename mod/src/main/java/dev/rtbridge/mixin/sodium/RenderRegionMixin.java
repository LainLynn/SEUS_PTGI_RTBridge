package dev.rtbridge.mixin.sodium;

import dev.rtbridge.RayTracing;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Ray tracing: a section left Sodium's renderer (unloaded), so its geometry leaves the ray tracing scene too. */
@Mixin(value = RenderRegion.class, remap = false)
abstract class RenderRegionMixin {
    @Inject(method = "removeSection", at = @At("HEAD"))
    private void rtBridge$removeSection(RenderSection section, CallbackInfo ci) {
        if (RayTracing.isActive()) RayTracing.onSectionRemoved(section.getChunkX(), section.getChunkY(), section.getChunkZ());
    }
}
