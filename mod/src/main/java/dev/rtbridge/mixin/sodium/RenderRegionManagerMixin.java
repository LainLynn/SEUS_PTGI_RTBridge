package dev.rtbridge.mixin.sodium;

import dev.rtbridge.RayTracing;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.UniformBufferManager;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.BuilderTaskOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionMeshParts;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.ByteBuffer;
import java.util.Collection;

/**
 * Ray tracing: hand every rebuilt section's solid + cutout geometry to RayTracing just before Sodium uploads it
 * (the CPU-side vertex data is still alive here), and forget everything when Sodium's renderer is torn down.
 */
@Mixin(value = RenderRegionManager.class, remap = false)
abstract class RenderRegionManagerMixin {
    @Unique
    private static final TerrainRenderPass[] RTBRIDGE$RT_PASSES = {DefaultTerrainRenderPasses.SOLID, DefaultTerrainRenderPasses.CUTOUT, DefaultTerrainRenderPasses.TRANSLUCENT};

    @Inject(method = "uploadResults(Lnet/caffeinemc/mods/sodium/client/render/chunk/region/RenderRegion;Ljava/util/Collection;Lnet/caffeinemc/mods/sodium/client/render/chunk/UniformBufferManager;)V",
            at = @At("HEAD"))
    private void rtBridge$captureMeshes(RenderRegion region, Collection<BuilderTaskOutput> outputs, UniformBufferManager uniforms, CallbackInfo ci) {
        if (!RayTracing.isActive()) return;
        for (BuilderTaskOutput output : outputs) {
            if (!(output instanceof ChunkBuildOutput build)) continue; // sort-only results keep their geometry
            RenderSection section = build.section;
            ByteBuffer[] meshes = new ByteBuffer[RTBRIDGE$RT_PASSES.length];
            int[] counts = new int[RTBRIDGE$RT_PASSES.length];
            for (int i = 0; i < RTBRIDGE$RT_PASSES.length; i++) {
                BuiltSectionMeshParts mesh = build.getMesh(RTBRIDGE$RT_PASSES[i]);
                if (mesh == null) continue;
                int total = 0;
                for (int c : mesh.computeVertexCounts()) total += c;
                meshes[i] = mesh.getVertexData().getDirectBuffer();
                counts[i] = total;
            }
            RayTracing.onSectionMesh(section.getChunkX(), section.getChunkY(), section.getChunkZ(), meshes, counts);
        }
    }

    @Inject(method = "delete", at = @At("HEAD"))
    private void rtBridge$deleteAll(CallbackInfo ci) {
        RayTracing.onAllSectionsRemoved();
    }
}
