package dev.rtbridge.mixin.entities;

import net.minecraft.client.renderer.StagedVertexBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.List;

@Mixin(value = StagedVertexBuffer.class, remap = false)
public interface StagedVertexBufferAccessor {
    @Accessor("draws")
    List<StagedVertexBuffer.Draw> rtBridge$draws();

    /** Appends the open builder's vertices to its draw (upload() does the same first; safe to call twice). */
    @Invoker("finishLastVertexBuilder")
    void rtBridge$finishLastVertexBuilder();
}
