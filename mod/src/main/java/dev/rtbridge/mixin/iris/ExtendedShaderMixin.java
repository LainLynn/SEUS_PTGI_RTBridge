package dev.rtbridge.mixin.iris;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import dev.rtbridge.PhysicsModCompat;
import dev.rtbridge.RTBridge;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.programs.ExtendedShader;
import net.irisshaders.iris.samplers.ProgramSamplers;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.nio.ByteBuffer;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Iris binds a program's uniform blocks by name from the uniform buffers the draw supplies and throws if one is
 * missing. The patched pack's water program declares Physics Mod's ocean blocks (PhysicsOcean, PhysicsOceanChunk),
 * which only Physics Mod's ocean draws supply: give every other draw a zero-filled stand-in.
 */
@Mixin(value = ExtendedShader.class, remap = false)
abstract class ExtendedShaderMixin {
    @Shadow
    private Map<String, Object> drawResources;
    @Shadow
    @Final
    private IrisRenderingPipeline parent;

    @Unique
    private static GpuBufferSlice rtBridge$zeroBlock;
    @Unique
    private static boolean rtBridge$loggedRealData;
    @Unique
    private static final Set<String> rtBridge$loggedTextures = ConcurrentHashMap.newKeySet();

    /**
     * Physics Mod's ripple (2D) and foam (3D) textures for the patched pack's water program, taken from the draw like
     * Iris's own glint texture. Draws without them get a placeholder of the right type (they never sample it).
     * The pack names them rtbridge_physicsRipples / rtbridge_physicsFoam: Physics Mod 3.2.8+ binds every physics_*
     * sampler of a program itself and throws on draws that don't carry its textures (ordinary water).
     */
    @WrapOperation(method = "<init>", at = @At(value = "INVOKE", target = "Lnet/irisshaders/iris/samplers/ProgramSamplers;finish()V"))
    private void rtBridge$physicsOceanTextures(ProgramSamplers samplers, Operation<Void> original) {
        if (PhysicsModCompat.present()) {
            samplers.addDrawTextureSampler(new SamplerHolder.TextureBinding("rtbridge/physics_ripples",
                    () -> rtBridge$drawTexture("physics_ripples", false), () -> GlSampler.LINEAR,
                    () -> rtBridge$drawSampler("physics_ripples")), false, "rtbridge_physicsRipples");
            samplers.addDrawTextureSampler(new SamplerHolder.TextureBinding("rtbridge/physics_foam",
                    () -> rtBridge$drawTexture("physics_foam", true), () -> GlSampler.LINEAR_REPEAT,
                    () -> rtBridge$drawSampler("physics_foam")), false, "rtbridge_physicsFoam");
        }
        original.call(samplers);
    }

    @Unique
    private GpuTextureView rtBridge$drawTexture(String name, boolean volume) {
        if (drawResources != null && drawResources.get(name) instanceof TextureViewAndSampler t && !t.view().isClosed()) {
            if (rtBridge$loggedTextures.add(name))
                RTBridge.LOGGER.info("[RTBridge] Physics Mod compat: texture {} bound from Physics Mod's draw", name);
            return t.view();
        }
        GpuTextureView placeholder = volume ? PhysicsModCompat.foamPlaceholder() : null;
        return placeholder != null ? placeholder : parent.getWhitePixel().getTextureView();
    }

    @Unique
    private GpuSampler rtBridge$drawSampler(String name) {
        return drawResources != null && drawResources.get(name) instanceof TextureViewAndSampler t ? t.sampler() : null;
    }

    @WrapOperation(method = "apply", at = @At(value = "INVOKE", target = "Ljava/util/Map;get(Ljava/lang/Object;)Ljava/lang/Object;"))
    private Object rtBridge$physicsOceanBlocks(Map<?, ?> map, Object key, Operation<Object> original) {
        Object value = original.call(map, key);
        if (!PhysicsModCompat.present() || !(key instanceof String name) || !PhysicsModCompat.isOceanUniformBlock(name)) return value;
        if (value != null) {
            if (!rtBridge$loggedRealData) {
                rtBridge$loggedRealData = true;
                RTBridge.LOGGER.info("[RTBridge] Physics Mod compat: ocean wave data ({}) bound from Physics Mod's draw", name);
            }
            return value;
        }
        if (rtBridge$zeroBlock == null) {
            GpuBuffer buffer = RenderSystem.getDevice().createBuffer(() -> "RTBridge Physics Mod ocean placeholder",
                    GpuBuffer.USAGE_UNIFORM, ByteBuffer.allocateDirect(256));
            rtBridge$zeroBlock = buffer.slice();
        }
        return rtBridge$zeroBlock;
    }
}
