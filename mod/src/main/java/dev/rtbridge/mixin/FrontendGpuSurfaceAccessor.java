package dev.rtbridge.mixin;

import com.mojang.renderpearl.backend.api.GpuSurfaceBackend;
import com.mojang.renderpearl.frontend.FrontendGpuSurface;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = FrontendGpuSurface.class, remap = false)
public interface FrontendGpuSurfaceAccessor {
    @Accessor("backend")
    GpuSurfaceBackend rtBridge$backend();
}
