package dev.rtbridge.mixin.iris;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.rtbridge.EntityCapture;
import dev.rtbridge.GpuProfiler;
import dev.rtbridge.RayTracing;
import net.irisshaders.iris.shadows.ShadowRenderTargets;
import net.irisshaders.iris.shadows.ShadowRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** GPU pass timing (logTiming): splits Iris's shadow pass into its parts. Marks sit outside render passes. */
@Mixin(value = ShadowRenderer.class, remap = false)
abstract class ShadowRendererMixin {
    private static final String CREATE_PASS = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;createRenderPass(Ljava/util/function/Supplier;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Ljava/util/Optional;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Ljava/util/OptionalDouble;)Lcom/mojang/renderpearl/api/commands/RenderPass;";

    @Inject(method = "renderShadowPass", at = @At(value = "INVOKE", target = CREATE_PASS, ordinal = 0), require = 0)
    private void rtBridge$opaque(CallbackInfo ci) {
        GpuProfiler.mark("  shadow: opaque + cutout terrain");
    }

    @Inject(method = "renderShadowPass", at = @At(value = "INVOKE", target = CREATE_PASS, ordinal = 1), require = 0)
    private void rtBridge$entities(CallbackInfo ci) {
        GpuProfiler.mark("  shadow: entities + block entities");
    }

    @Inject(method = "renderShadowPass", at = @At(value = "INVOKE", target = "Lnet/irisshaders/iris/shadows/ShadowRenderer;copyPreTranslucentDepth(Lnet/irisshaders/iris/mixin/LevelRendererAccessor;)V"), require = 0)
    private void rtBridge$copyDepth(CallbackInfo ci) {
        GpuProfiler.mark("  shadow: depth copy (shadowtex1)");
    }

    @Inject(method = "renderShadowPass", at = @At(value = "INVOKE", target = CREATE_PASS, ordinal = 2), require = 0)
    private void rtBridge$translucent(CallbackInfo ci) {
        GpuProfiler.mark("  shadow: translucent terrain (water, glass)");
    }

    @Inject(method = "renderShadowPass", at = @At(value = "INVOKE", target = "Lnet/irisshaders/iris/shadows/ShadowRenderer;generateMipmaps()V"), require = 0)
    private void rtBridge$mipmaps(CallbackInfo ci) {
        GpuProfiler.mark("  shadow: mipmaps");
    }

    @Inject(method = "renderShadowPass", at = @At(value = "INVOKE", target = "Lnet/irisshaders/iris/shadows/ShadowCompositeRenderer;renderAll()V"), require = 0)
    private void rtBridge$shadowcomp(CallbackInfo ci) {
        GpuProfiler.mark("  shadow: shadowcomp passes");
    }

    /** With ray traced sun shadows the pack no longer reads shadowtex1: skip the full-size depth copy (~0.5 ms). */
    @WrapOperation(method = "copyPreTranslucentDepth", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/shadows/ShadowRenderTargets;copyPreTranslucentDepth()V"), require = 0)
    private void rtBridge$skipDepthCopy(ShadowRenderTargets targets, Operation<Void> original) {
        if (!RayTracing.shadowsReplaceShadowMap()) original.call(targets);
    }

    // ---- With all ray traced passes running, the shadow map only serves Distant Horizons: skip Minecraft's terrain,
    // entities and block entities in the shadow pass (DH's own shadow drawing stays). ----

    @WrapOperation(method = "renderShadowPass", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;renderGroup(Lnet/minecraft/client/renderer/chunk/ChunkSectionLayerGroup;Lcom/mojang/renderpearl/api/commands/RenderPass;Lcom/mojang/renderpearl/api/textures/GpuSampler;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Z)V"))
    private void rtBridge$skipTerrain(net.minecraft.client.renderer.chunk.ChunkSectionsToRender sections,
                                      net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup group,
                                      com.mojang.renderpearl.api.commands.RenderPass pass,
                                      com.mojang.renderpearl.api.textures.GpuSampler sampler,
                                      com.mojang.renderpearl.api.textures.GpuTextureView view, boolean flag, Operation<Void> original) {
        if (!RayTracing.replacesShadowPass()) original.call(sections, group, pass, sampler, view, flag);
    }

    /**
     * Entities and block entities are still built by the shadow pass (from the sun's point of view: entities off screen
     * whose shadows fall into view, the player in first person), but their vertices go into the RT scene
     * ({@link EntityCapture}); with all RT passes running they are not drawn into the shadow map.
     */
    @WrapOperation(method = "renderShadowPass", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/shadows/ShadowRenderer;renderEntities(Lnet/irisshaders/iris/mixin/LevelRendererAccessor;Lnet/minecraft/client/renderer/entity/EntityRenderDispatcher;Lcom/mojang/blaze3d/vertex/PoseStack;FLnet/minecraft/client/renderer/culling/Frustum;DDD)I"))
    private int rtBridge$entities(ShadowRenderer self, net.irisshaders.iris.mixin.LevelRendererAccessor level,
                                  net.minecraft.client.renderer.entity.EntityRenderDispatcher dispatcher,
                                  com.mojang.blaze3d.vertex.PoseStack pose, float tickDelta,
                                  net.minecraft.client.renderer.culling.Frustum frustum, double x, double y, double z,
                                  Operation<Integer> original) {
        EntityCapture.setCamera(x, y, z);
        return original.call(self, level, dispatcher, pose, tickDelta, frustum, x, y, z);
    }

    /** The pack's ENTITY_SHADOW_DISTANCE: entities beyond it are not built for the shadow pass (nor the RT scene). */
    @WrapOperation(method = "extractVisibleEntities", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/entity/EntityRenderDispatcher;shouldRender(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/culling/Frustum;DDDF)Z"))
    private boolean rtBridge$entityShadowDistance(net.minecraft.client.renderer.entity.EntityRenderDispatcher dispatcher,
                                                  net.minecraft.world.entity.Entity entity,
                                                  net.minecraft.client.renderer.culling.Frustum frustum,
                                                  double camX, double camY, double camZ, float partialTick,
                                                  Operation<Boolean> original) {
        return EntityCapture.inShadowRange(entity, camX, camY, camZ)
                && original.call(dispatcher, entity, frustum, camX, camY, camZ, partialTick);
    }

    private static final String PREPARE_FRAME = "Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher;prepareFrame(Lnet/minecraft/client/renderer/SubmitNodeStorage;)Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;";

    @Inject(method = "renderShadowPass", require = 0, at = @At(value = "INVOKE", target = PREPARE_FRAME))
    private void rtBridge$captureBegin(CallbackInfo ci) {
        EntityCapture.begin();
    }

    @Inject(method = "renderShadowPass", require = 0, at = @At(value = "INVOKE", target = PREPARE_FRAME, shift = At.Shift.AFTER))
    private void rtBridge$captureEnd(CallbackInfo ci) {
        EntityCapture.end();
    }

    @WrapOperation(method = "renderShadowPass", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher;renderAllFeatures(Lcom/mojang/renderpearl/api/commands/RenderPass;Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;)V"))
    private void rtBridge$skipEntityDraws(com.mojang.renderpearl.api.commands.RenderPass pass,
                                          net.minecraft.client.renderer.feature.FeatureRenderDispatcher.PreparedFrame frame,
                                          Operation<Void> original) {
        if (!(RayTracing.replacesShadowPass() && EntityCapture.capturedThisFrame())) original.call(pass, frame);
    }
}
