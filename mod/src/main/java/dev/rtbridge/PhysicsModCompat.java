package dev.rtbridge;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.fabricmc.loader.api.FabricLoader;
import net.irisshaders.iris.pipeline.IrisPipelines;
import net.irisshaders.iris.pipeline.programs.ShaderKey;
import net.minecraft.client.renderer.oit.OitPipelineSet;

/**
 * Physics Mod (net.diebuddies) on the Vulkan Iris build.
 *
 * Physics Mod's Iris integration targets OpenGL Iris: it builds its own ocean/liquid/smoke programs (the pack's water
 * shader with its wave code injected) and needs them as OpenGL programs. On the Vulkan Iris build that fails (logged
 * as "failed constructing ... shader" with stack traces on every shader load) and Physics Mod falls back to its own
 * ocean pipeline, which Iris does not know and therefore skips: with shaders on, ocean water is invisible.
 *
 * Here: its programs are skipped quietly (mixin.iris.PhysicsModIrisMixin) and its ocean pipelines are drawn with the
 * shader pack's translucent-terrain (water) program. The water is then lit and shaded by the pack; the large physical
 * waves (displaced in Physics Mod's own vertex shader) are not applied to the mesh shape.
 */
public final class PhysicsModCompat {
    private static final boolean PRESENT = FabricLoader.getInstance().isModLoaded("physicsmod");
    private static boolean mapped, failed;

    private PhysicsModCompat() {}

    public static boolean present() {
        return PRESENT;
    }

    private static com.mojang.renderpearl.api.textures.GpuTextureView foamPlaceholder;
    private static boolean foamPlaceholderFailed;

    /**
     * 1x1x1 3D texture for the pack's physics_foam sampler on draws without Physics Mod's foam (Vulkan needs a 3D view
     * bound for a sampler3D). Made with Physics Mod's own 3D-texture helper, which its Vulkan texture mixins support.
     */
    public static com.mojang.renderpearl.api.textures.GpuTextureView foamPlaceholder() {
        if (foamPlaceholder != null || foamPlaceholderFailed) return foamPlaceholder;
        try {
            Class<?> util = Class.forName("net.diebuddies.render.util.PhysicsRenderUtil");
            int usage3d = util.getField("USAGE_TEXTURE_3D").getInt(null);
            java.lang.reflect.Method create = util.getMethod("createTexture3D", String.class, int.class,
                    com.mojang.renderpearl.api.GpuFormat.class, int.class, int.class, int.class, int.class);
            com.mojang.renderpearl.api.textures.GpuTexture texture = (com.mojang.renderpearl.api.textures.GpuTexture) create.invoke(null,
                    "RTBridge Physics Mod foam placeholder",
                    com.mojang.renderpearl.api.textures.GpuTexture.USAGE_TEXTURE_BINDING | usage3d,
                    com.mojang.renderpearl.api.GpuFormat.RGBA8_UNORM, 1, 1, 1, 1);
            foamPlaceholder = com.mojang.blaze3d.systems.RenderSystem.getDevice().createTextureView(texture);
        } catch (Throwable t) {
            foamPlaceholderFailed = true;
            RTBridge.LOGGER.warn("[RTBridge] Physics Mod compat: could not create the foam placeholder texture ({})", t.toString());
        }
        return foamPlaceholder;
    }

    /** Physics Mod's per-draw ocean data, declared by the patched pack's water program. */
    public static boolean isOceanUniformBlock(String name) {
        return name.equals("PhysicsOcean") || name.equals("PhysicsOceanChunk");
    }

    /** Before Iris prepares a shader pack's programs: route Physics Mod's ocean pipelines to the pack's water program. */
    public static void mapPipelines() {
        if (!PRESENT || mapped || failed) return;
        try {
            Class<?> shaders = Class.forName("net.diebuddies.render.shader.PhysicsShaders");
            int n = 0;
            for (String field : new String[]{"PHYSICS_OCEAN_PIPELINE", "PHYSICS_OCEAN_FFT_PIPELINE"}) {
                if (shaders.getField(field).get(null) instanceof RenderPipeline p) {
                    IrisPipelines.assignPipeline(p, ShaderKey.TERRAIN_TRANSLUCENT);
                    n++;
                }
            }
            // With order-independent transparency, only the colour-writing stage maps to the water program; the
            // helper stages stay unmapped (Iris skips them).
            for (String field : new String[]{"PHYSICS_OCEAN_OIT_PIPELINES", "PHYSICS_OCEAN_FFT_OIT_PIPELINES"}) {
                if (shaders.getField(field).get(null) instanceof OitPipelineSet set) {
                    IrisPipelines.assignPipeline(set.accumulatePipeline(), ShaderKey.TERRAIN_TRANSLUCENT);
                    n++;
                }
            }
            mapped = true;
            RTBridge.LOGGER.info("[RTBridge] Physics Mod compat: {} ocean pipelines drawn with the shader pack's water program", n);
        } catch (Throwable t) {
            failed = true;
            RTBridge.LOGGER.warn("[RTBridge] Physics Mod compat: could not map ocean pipelines ({})", t.toString());
        }
    }
}
