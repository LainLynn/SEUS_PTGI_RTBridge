package dev.rtbridge.mixin.entities;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import net.minecraft.client.renderer.StagedVertexBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

@Mixin(value = StagedVertexBuffer.Draw.class, remap = false)
public interface StagedDrawAccessor {
    @Accessor("format")
    VertexFormat rtBridge$format();

    @Accessor("primitiveTopology")
    PrimitiveTopology rtBridge$primitiveTopology();

    @Accessor("vertexBufferSlices")
    List<ByteBufferBuilder.Result> rtBridge$vertexBufferSlices();

    @Accessor("vertexCount")
    int rtBridge$vertexCount();
}
