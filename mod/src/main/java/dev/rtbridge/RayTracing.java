package dev.rtbridge;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct;
import dev.rtbridge.mixin.VulkanCommandEncoderAccessor;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.util.vma.VmaAllocationInfo;
import org.lwjgl.util.vma.VmaAllocatorCreateInfo;
import org.lwjgl.util.vma.VmaVulkanFunctions;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkBufferDeviceAddressInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructureFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructurePropertiesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkPhysicalDeviceRayQueryFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceRayTracingPositionFetchFeaturesKHR;

import java.nio.LongBuffer;
import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.Set;

import static org.lwjgl.util.vma.Vma.*;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.vkGetPhysicalDeviceProperties2;
import static org.lwjgl.vulkan.VK12.*;

/**
 * Hardware ray tracing, stage 1: enables the ray tracing device extensions, mirrors Sodium's terrain into
 * acceleration structures (RtScene) and, in debug mode, replaces the picture with a ray-queried view (RtDebugView).
 *
 * Everything here records into Minecraft's frame command buffer; memory is released once Minecraft's submit timeline
 * semaphore shows the GPU is past the frame that last used it. Fail-safe: any error turns ray tracing off.
 */
public final class RayTracing {
    private static final String[] REQUIRED_EXTENSIONS = {
            "VK_KHR_acceleration_structure", "VK_KHR_ray_query", "VK_KHR_deferred_host_operations"};
    private static final String POSITION_FETCH_EXTENSION = "VK_KHR_ray_tracing_position_fetch";
    private static final VulkanPNextStruct AS_FEATURES = new VulkanPNextStruct(VkPhysicalDeviceAccelerationStructureFeaturesKHR.class);
    private static final VulkanPNextStruct RAY_QUERY_FEATURES = new VulkanPNextStruct(VkPhysicalDeviceRayQueryFeaturesKHR.class);
    private static final VulkanPNextStruct POSITION_FETCH_FEATURES = new VulkanPNextStruct(VkPhysicalDeviceRayTracingPositionFetchFeaturesKHR.class);
    private static final String OPACITY_MICROMAP_EXTENSION = "VK_EXT_opacity_micromap";
    private static final VulkanPNextStruct OPACITY_MICROMAP_FEATURES = new VulkanPNextStruct(org.lwjgl.vulkan.VkPhysicalDeviceOpacityMicromapFeaturesEXT.class);

    /** The extensions were requested at device creation (config was on/debug and the GPU has them). */
    private static boolean requested;
    static boolean positionFetch;
    /** VK_EXT_opacity_micromap was requested at device creation (RTX 40 series and newer, rtOpacityMicromaps). */
    private static boolean opacityMicromapsRequested;
    private static RayTracing instance;

    final VulkanDevice device;
    final VkDevice vk;
    final long vma;
    final int scratchAlignment;
    /** Opacity micromaps for the terrain's alpha quads (null: not supported / off; the shaders' alpha test does it all). */
    final RtOpacity opacity;
    private final ArrayDeque<Retired> retired = new ArrayDeque<>();
    final RtScene scene;
    private RtDebugView debugView;
    private RtShadowPass shadowPass;
    private boolean shadowPassFailed;
    private RtGiPass giPass, reflectionPass, cachePass;
    private boolean giPassFailed, reflectionPassFailed, cachePassFailed;
    private RtShadowPass godrayPass;
    private boolean godrayPassFailed, loggedShadowSkip;
    private RtRainPass rainPass;
    private boolean rainPassFailed;
    /** The snow & rain fog lit by the lights around (RtGiPass.MODE_LIT_HAZE, after the rain pass). */
    private RtGiPass litHazePass;
    private boolean litHazePassFailed;
    private boolean failed;
    private boolean updatedThisFrame;

    private record Retired(long submitIndex, Runnable release) {}

    /** A VMA buffer with its device address (and host pointer when mapped). */
    record Buffer(long handle, long allocation, long address, long mapped, long size, int usage, boolean deviceLocal) {}

    // Where host-written buffers landed (diagnostics: shaders read section / Distant Horizons records on every ray hit,
    // which is slow from system memory). Bytes alive now: [0] in VRAM (resizable BAR), [1] in system memory; storage
    // buffers (the records shaders read) and everything else (per-frame inputs, uniforms) separately.
    private final long[] hostStorageBytes = new long[2], hostOtherBytes = new long[2];
    private final Set<Integer> loggedSystemMemory = new java.util.HashSet<>();

    // Reused short-lived buffers (per-frame BLAS / TLAS inputs, scratch): creating and freeing a few MB of buffers
    // every frame cost about a millisecond of CPU time per frame and caused hitches. Keyed by usage (+ host bit).
    private final java.util.Map<Integer, ArrayDeque<Buffer>> pool = new java.util.HashMap<>();
    private final java.util.Map<Buffer, Long> pooledSince = new java.util.IdentityHashMap<>();
    private static final int POOL_PER_KIND = 12;
    private static final long POOL_MIN_SIZE = 64 * 1024, POOL_IDLE_FRAMES = 600;
    private long poolFrame;

    private RayTracing(VulkanDevice device) {
        this.device = device;
        this.vk = device.vkDevice();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VmaVulkanFunctions functions = VmaVulkanFunctions.calloc(stack).set(vk.getPhysicalDevice().getInstance(), vk);
            VmaAllocatorCreateInfo info = VmaAllocatorCreateInfo.calloc(stack)
                    .flags(VMA_ALLOCATOR_CREATE_BUFFER_DEVICE_ADDRESS_BIT)
                    .physicalDevice(vk.getPhysicalDevice()).device(vk).instance(vk.getPhysicalDevice().getInstance())
                    .vulkanApiVersion(VK_API_VERSION_1_2).pVulkanFunctions(functions);
            PointerBuffer pp = stack.mallocPointer(1);
            check(vmaCreateAllocator(info, pp), "vmaCreateAllocator");
            vma = pp.get(0);

            VkPhysicalDeviceAccelerationStructurePropertiesKHR asProps = VkPhysicalDeviceAccelerationStructurePropertiesKHR.calloc(stack).sType$Default();
            VkPhysicalDeviceProperties2 props = VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(asProps.address());
            vkGetPhysicalDeviceProperties2(vk.getPhysicalDevice(), props);
            scratchAlignment = Math.max(256, asProps.minAccelerationStructureScratchOffsetAlignment());
            logMemoryHeaps(stack);
        }
        opacity = createOpacity();
        scene = new RtScene(this);
    }

    /** Null unless the device has VK_EXT_opacity_micromap enabled (and its setup works): then OMMs stay off. */
    private RtOpacity createOpacity() {
        if (!opacityMicromapsRequested) return null;
        try {
            if (!vk.getCapabilities().VK_EXT_opacity_micromap) {
                RTBridge.LOGGER.warn("[RTBridge] Opacity micromaps: extension was requested but is not enabled on the device");
                return null;
            }
            int maxLevel;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                org.lwjgl.vulkan.VkPhysicalDeviceOpacityMicromapPropertiesEXT ommProps =
                        org.lwjgl.vulkan.VkPhysicalDeviceOpacityMicromapPropertiesEXT.calloc(stack).sType$Default();
                vkGetPhysicalDeviceProperties2(vk.getPhysicalDevice(), VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(ommProps.address()));
                maxLevel = ommProps.maxOpacity4StateSubdivisionLevel();
            }
            if (maxLevel < 1) {
                RTBridge.LOGGER.warn("[RTBridge] Opacity micromaps: device allows no 4-state subdivision ({}), off", maxLevel);
                return null;
            }
            RtOpacity o = new RtOpacity(maxLevel);
            RTBridge.LOGGER.info("[RTBridge] Opacity micromaps: on (4-state, subdivision up to {}, device max {})", o.maxLevel, maxLevel);
            return o;
        } catch (Throwable t) {
            RTBridge.LOGGER.error("[RTBridge] Opacity micromaps disabled: setup failed", t);
            return null;
        }
    }

    // ---- device creation ---------------------------------------------------------------------------

    /** Before vkCreateDevice: add the ray tracing extensions and features when the config asks for them. */
    public static FeatureSet extendDeviceFeatures(FeatureSet original, VulkanPhysicalDevice physicalDevice) {
        try {
            if (DlssConfig.instance().rayTracing == 0) return original;
            Set<String> extensions = new LinkedHashSet<>();
            for (String ext : REQUIRED_EXTENSIONS) {
                if (!physicalDevice.hasDeviceExtension(ext)) {
                    RTBridge.LOGGER.warn("[RTBridge] Ray tracing unavailable: {} lacks {}", physicalDevice.deviceName(), ext);
                    return original;
                }
                extensions.add(ext);
            }
            Set<VulkanFeature> features = new LinkedHashSet<>();
            features.add(new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "bufferDeviceAddress"));
            features.add(new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "timelineSemaphore"));
            features.add(new VulkanFeature(AS_FEATURES, "accelerationStructure"));
            features.add(new VulkanFeature(RAY_QUERY_FEATURES, "rayQuery"));
            // entity textures for the shadow rays' alpha test (an array indexed per hit)
            features.add(new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderSampledImageArrayDynamicIndexing"));
            features.add(new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "shaderSampledImageArrayNonUniformIndexing"));
            FeatureSet set = new FeatureSet("RTBridge ray tracing", Set.copyOf(extensions), Set.copyOf(features));
            if (!set.allFeaturesSupported(physicalDevice.vkPhysicalDevice())) {
                RTBridge.LOGGER.warn("[RTBridge] Ray tracing unavailable: missing features {}", set.unsupportedFeatures(physicalDevice.vkPhysicalDevice()));
                return original;
            }
            FeatureSet result = original.composite(set);
            if (physicalDevice.hasDeviceExtension(POSITION_FETCH_EXTENSION)) {
                FeatureSet fetch = new FeatureSet("RTBridge ray tracing position fetch", Set.of(POSITION_FETCH_EXTENSION),
                        Set.of(new VulkanFeature(POSITION_FETCH_FEATURES, "rayTracingPositionFetch")));
                if (fetch.allFeaturesSupported(physicalDevice.vkPhysicalDevice())) {
                    result = result.composite(fetch);
                    positionFetch = true;
                }
            }
            opacityMicromapsRequested = false;
            if (!DlssConfig.instance().rtOpacityMicromaps) {
                RTBridge.LOGGER.info("[RTBridge] Opacity micromaps: off (rtOpacityMicromaps=false)");
            } else if (!physicalDevice.hasDeviceExtension(OPACITY_MICROMAP_EXTENSION)) {
                RTBridge.LOGGER.info("[RTBridge] Opacity micromaps: not supported by {} (RTX 40 series or newer); cutout blocks use the shader alpha test",
                        physicalDevice.deviceName());
            } else {
                FeatureSet omm = new FeatureSet("RTBridge opacity micromaps", Set.of(OPACITY_MICROMAP_EXTENSION),
                        Set.of(new VulkanFeature(OPACITY_MICROMAP_FEATURES, "micromap")));
                if (omm.allFeaturesSupported(physicalDevice.vkPhysicalDevice())) {
                    result = result.composite(omm);
                    opacityMicromapsRequested = true;
                }
            }
            requested = true;
            RTBridge.LOGGER.info("[RTBridge] Enabling ray tracing: {}{}{}", extensions, positionFetch ? " + " + POSITION_FETCH_EXTENSION : "",
                    opacityMicromapsRequested ? " + " + OPACITY_MICROMAP_EXTENSION : "");
            return result;
        } catch (Throwable t) {
            RTBridge.LOGGER.error("[RTBridge] Ray tracing disabled: could not prepare device features", t);
            requested = false;
            return original;
        }
    }

    public static void onDeviceCreated(VulkanDevice device) {
        if (!requested) return;
        try {
            instance = new RayTracing(device);
            RTBridge.LOGGER.info("[RTBridge] Ray tracing ready (scratch alignment {}, triangle positions in shaders: {})",
                    instance.scratchAlignment, positionFetch);
        } catch (Throwable t) {
            RTBridge.LOGGER.error("[RTBridge] Ray tracing disabled: init failed", t);
            instance = null;
        }
    }

    public static void onDeviceClosing() {
        RayTracing rt = instance;
        instance = null;
        if (rt == null) return;
        try {
            vkDeviceWaitIdle(rt.vk);
            rt.destroy();
        } catch (Throwable t) {
            RTBridge.LOGGER.error("[RTBridge] Ray tracing shutdown failed", t);
        }
    }

    /**
     * A new Iris pipeline is about to be created for another dimension. Minecraft destroys the old pipeline's targets
     * (shadow maps, colortex...) two submits late, so for a moment both pipelines exist; with the old dimension's RT
     * scene and Distant Horizons BLASes on top, a 12 GB card runs out and the new targets land in system memory (every
     * pass slow until a shader reload). So first: submit what this frame recorded so far, wait for it, and run
     * Minecraft's pending destructions and the RT memory of the old dimension right away.
     */
    public static void onDimensionChange() {
        RayTracing rt = active();
        if (rt == null) return;
        rt.guard(() -> {
            var encoder = (com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder) rt.device.createCommandEncoder();
            var access = (VulkanCommandEncoderAccessor) encoder;
            encoder.submit();
            long submitted = access.rtBridge$currentSubmitIndex() - 1;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                org.lwjgl.vulkan.VkSemaphoreWaitInfo wait = org.lwjgl.vulkan.VkSemaphoreWaitInfo.calloc(stack).sType$Default()
                        .semaphoreCount(1).pSemaphores(stack.longs(access.rtBridge$submitSemaphore())).pValues(stack.longs(submitted));
                check(org.lwjgl.vulkan.VK12.vkWaitSemaphores(rt.vk, wait, 5_000_000_000L), "vkWaitSemaphores");
            }
            access.rtBridge$destroyQueue().close(); // everything queued is from finished submits now
            HashCache.requestClear();
            long before = rt.scene.gpuBytes();
            rt.scene.freeForDimensionChange();
            while (!rt.retired.isEmpty()) rt.retired.pollFirst().release().run();
            for (ArrayDeque<Buffer> free : rt.pool.values()) for (Buffer b : free) rt.destroyBuffer(b);
            rt.pool.clear();
            rt.pooledSince.clear();
            RTBridge.LOGGER.info("[RTBridge] Dimension change: old pipeline's targets destroyed now, ray tracing scene of the old dimension freed ({} MB)",
                    before / (1024 * 1024));
        });
    }

    // ---- Sodium hooks (render thread) -----------------------------------------------------------------

    /** Sodium is about to upload a rebuilt section: solid + cutout vertex data, or none if the section is empty. */
    public static void onSectionMesh(int sx, int sy, int sz, java.nio.ByteBuffer[] meshes, int[] vertexCounts) {
        RayTracing rt = active();
        if (rt != null) rt.guard(() -> rt.scene.updateSection(sx, sy, sz, meshes, vertexCounts));
    }

    public static void onSectionRemoved(int sx, int sy, int sz) {
        RayTracing rt = active();
        if (rt != null) rt.guard(() -> rt.scene.removeSection(sx, sy, sz));
    }

    /** Sodium's renderer was torn down (world left, renderer reloaded). */
    public static void onAllSectionsRemoved() {
        RayTracing rt = active();
        if (rt != null) rt.guard(rt.scene::clear);
    }

    // ---- frame hooks ----------------------------------------------------------------------------------

    /**
     * After every Iris deferred/composite pass: the patched pack's deferred3 (writes colortex5, 7, 12) is followed by
     * the ray traced shadow pass, which needs this frame's scene, so the scene is brought up to date here first.
     */
    public static void afterCompositePass(net.irisshaders.iris.targets.RenderTargets targets,
                                          java.util.List<com.mojang.renderpearl.api.textures.GpuTextureView> outputs, String programName) {
        RayTracing rt = active();
        if (rt == null || outputs == null) return;
        // The patched pack's passes, by program name and outputs (Iris hands the outputs over in index order).
        if ("deferred".equals(programName) && !rt.giPassFailed && DlssFrame.matchesAnyOrder(targets, outputs, RtGiPass.PASS_OUTPUTS)) {
            rt.guard(() -> {
                GpuProfiler.mark("RT scene update (BLAS builds, TLAS)");
                if (!rt.updatedThisFrame) rt.update();
                GpuProfiler.mark("RT GI rays");
                try {
                    if (rt.giPass == null) rt.giPass = new RtGiPass(rt, RtGiPass.MODE_GI);
                } catch (RuntimeException e) {
                    rt.giPassFailed = true; // the pack's deferred1 falls back to its voxel walk
                    RTBridge.LOGGER.error("[RTBridge] Ray traced GI unavailable", e);
                    return;
                }
                rt.giPass.run(rt.commandBuffer(), rt.scene, hitBuffers(targets, outputs), targets.getDepthTexture(),
                        targets.getDepthTexture(), targets.getDepthTextureNoHand(), DlssFrame.recentlyEvaluated());
            });
            return;
        }
        if ("composite".equals(programName) && !rt.reflectionPassFailed
                && DlssFrame.matchesAnyOrder(targets, outputs, RtGiPass.REFLECTION_PASS_OUTPUTS)) {
            rt.guard(() -> {
                if (!rt.updatedThisFrame) rt.update();
                GpuProfiler.mark("RT reflection rays");
                try {
                    if (rt.reflectionPass == null) rt.reflectionPass = new RtGiPass(rt, RtGiPass.MODE_REFLECTIONS);
                } catch (RuntimeException e) {
                    rt.reflectionPassFailed = true; // the pack's composite1 falls back to its voxel walk
                    RTBridge.LOGGER.error("[RTBridge] Ray traced reflections unavailable", e);
                    return;
                }
                // (after water and glass: the hand test compares the pre-translucent depth, which has the hand)
                rt.reflectionPass.run(rt.commandBuffer(), rt.scene, hitBuffers(targets, outputs), targets.getDepthTexture(),
                        targets.getDepthTextureNoTranslucents(), targets.getDepthTextureNoHand(), DlssFrame.recentlyEvaluated());
            });
            return;
        }
        if ("deferred1".equals(programName) && !rt.cachePassFailed
                && DlssFrame.matchesAnyOrder(targets, outputs, RtGiPass.CACHE_PASS_OUTPUTS)) {
            rt.guard(() -> {
                if (!rt.updatedThisFrame) rt.update();
                GpuProfiler.mark("RT light cache rays");
                try {
                    if (rt.cachePass == null) rt.cachePass = new RtGiPass(rt, RtGiPass.MODE_LIGHT_CACHE);
                } catch (RuntimeException e) {
                    rt.cachePassFailed = true; // deferred2 falls back to its voxel walk
                    RTBridge.LOGGER.error("[RTBridge] Ray traced light cache unavailable", e);
                    return;
                }
                rt.cachePass.run(rt.commandBuffer(), rt.scene, hitBuffers(targets, outputs), targets.getDepthTexture(),
                        targets.getDepthTexture(), targets.getDepthTextureNoHand(), DlssFrame.recentlyEvaluated());
            });
            return;
        }
        if ("composite4".equals(programName) && DlssFrame.matchesAnyOrder(targets, outputs, RtShadowPass.GODRAY_PASS_OUTPUTS)) {
            com.mojang.renderpearl.api.textures.GpuTextureView view12 = null;
            for (var view : outputs) if (DlssFrame.colortexIndexOf(targets, view) == 12) view12 = view;
            final com.mojang.renderpearl.api.textures.GpuTextureView out12 = view12;
            if (!rt.godrayPassFailed) rt.guard(() -> {
                if (!rt.updatedThisFrame) rt.update();
                GpuProfiler.mark("RT god rays");
                try {
                    if (rt.godrayPass == null) rt.godrayPass = new RtShadowPass(rt, true);
                } catch (RuntimeException e) {
                    rt.godrayPassFailed = true; // composite5 falls back to the shadow map
                    RTBridge.LOGGER.error("[RTBridge] Ray traced god rays unavailable", e);
                    return;
                }
                rt.godrayPass.run(rt.commandBuffer(), rt.scene, out12, targets.getDepthTexture(), targets.getDepthTextureNoHand(), DlssFrame.recentlyEvaluated());
            });
            if (!rt.rainPassFailed) rt.guard(() -> {
                if (!rt.updatedThisFrame) rt.update();
                GpuProfiler.mark("RT rain");
                try {
                    if (rt.rainPass == null) rt.rainPass = new RtRainPass(rt);
                } catch (RuntimeException e) {
                    rt.rainPassFailed = true; // composite5 draws no rain
                    RTBridge.LOGGER.error("[RTBridge] Ray traced rain unavailable", e);
                    return;
                }
                rt.rainPass.run(rt.commandBuffer(), rt.scene, out12, targets.getDepthTexture(), targets.getDepthTextureNoTranslucents(), DlssFrame.recentlyEvaluated());
            });
            if (!rt.litHazePassFailed) rt.guard(() -> {
                if (!rt.updatedThisFrame) rt.update();
                GpuProfiler.mark("RT lit haze");
                try {
                    if (rt.litHazePass == null) rt.litHazePass = new RtGiPass(rt, RtGiPass.MODE_LIT_HAZE);
                } catch (RuntimeException e) {
                    rt.litHazePassFailed = true; // composite5's fog without the lights' glow
                    RTBridge.LOGGER.error("[RTBridge] Ray traced lit haze unavailable", e);
                    return;
                }
                rt.litHazePass.runLitHaze(rt.commandBuffer(), rt.scene, out12, targets.getDepthTexture(), DlssFrame.recentlyEvaluated());
            });
            return;
        }
        if (rt.shadowPassFailed || outputs.size() != RtShadowPass.PASS_OUTPUTS.length) return;
        if (!DlssFrame.matches(targets, outputs, RtShadowPass.PASS_OUTPUTS)) return;
        rt.guard(() -> {
            GpuProfiler.mark("RT scene update (BLAS builds, TLAS)");
            if (!rt.updatedThisFrame) rt.update();
            if (!skyDimension()) return; // Nether / End: no sun to trace
            GpuProfiler.mark("RT sun shadow rays");
            try {
                if (rt.shadowPass == null) rt.shadowPass = new RtShadowPass(rt, false);
            } catch (RuntimeException e) {
                rt.shadowPassFailed = true; // keep the scene and debug view; the pack uses its shadow map
                RTBridge.LOGGER.error("[RTBridge] Ray traced shadows unavailable", e);
                return;
            }
            rt.shadowPass.run(rt.commandBuffer(), rt.scene, outputs.get(2), targets.getDepthTexture(), targets.getDepthTextureNoHand(), DlssFrame.recentlyEvaluated());
        });
    }

    /** Shader pack's final pass done (world rendered, HUD not yet): update the scene, draw the debug view. */
    public static void afterFinalPass() {
        RayTracing rt = active();
        if (rt == null) return;
        rt.guard(() -> {
            if (!rt.updatedThisFrame) rt.update();
            if (DlssConfig.instance().rayTracing == 2) {
                if (rt.debugView == null) rt.debugView = new RtDebugView(rt);
                rt.debugView.draw(rt.commandBuffer(), rt.scene);
            }
            if (DlssConfig.instance().rayTracing == 3 && rt.shadowPass != null) rt.shadowPass.drawDebug(rt.commandBuffer());
        });
    }

    /** End of frame (before the swapchain blit): keeps the scene current when no shader pack is drawing. */
    public static void endOfFrame() {
        RayTracing rt = active();
        if (rt == null) return;
        rt.guard(() -> {
            if (!rt.updatedThisFrame) rt.update();
            rt.updatedThisFrame = false;
        });
        DlssConfig config = DlssConfig.instance();
        if (config.logTiming) rt.scene.logStats();
    }

    /**
     * The ray traced sun shadows ran in the last frames, so the pack (RT_SHADOWS) doesn't need the shadow map's
     * pre-translucent depth copy (shadowtex1) this frame: its distant-terrain fallback skips the lookup when it sees
     * the RT pass's -2 marker.
     */
    public static boolean shadowsReplaceShadowMap() {
        RayTracing rt = active();
        if (rt == null || rt.shadowPass == null || rt.shadowPassFailed) return false;
        int frame = net.irisshaders.iris.uniforms.SystemTimeUniforms.COUNTER.getAsInt();
        return ranRecently(frame, rt.shadowPass.lastRunFrame);
    }

    /**
     * {@code last} (an Iris frame counter value) is this frame or one of the two before it. Iris restarts its counter
     * at 0 on every shader pack load, so a value from before the reload lies AHEAD of the counter: that never counts
     * (otherwise switching from the RTBridge pack to another pack kept its shadow pass reduced for as long as the
     * previous session had run).
     */
    static boolean ranRecently(int frame, int last) {
        int d = frame - last;
        return d >= 0 && d <= 2;
    }

    /** colortex12, 13, 14, 15 among a pass's outputs, in that order. */
    private static java.util.List<com.mojang.renderpearl.api.textures.GpuTextureView> hitBuffers(
            net.irisshaders.iris.targets.RenderTargets targets, java.util.List<com.mojang.renderpearl.api.textures.GpuTextureView> outputs) {
        com.mojang.renderpearl.api.textures.GpuTextureView[] views = new com.mojang.renderpearl.api.textures.GpuTextureView[4];
        for (com.mojang.renderpearl.api.textures.GpuTextureView view : outputs) {
            int index = DlssFrame.colortexIndexOf(targets, view);
            if (index >= 12 && index <= 15) views[index - 12] = view;
        }
        for (var v : views) if (v == null) throw new IllegalStateException("pass without colortex12-15");
        return java.util.List.of(views);
    }

    /** The ray tracing device features were requested at startup (the RT passes may run this session). */
    public static boolean requestedAtStartup() {
        return requested;
    }

    /**
     * Every pack effect that read the shadow pass's terrain (sun shadows, GI, light cache, reflections, god rays) ran on
     * the RT cores in the last frames: the shadow pass only needs Distant Horizons' terrain. If any of them stops (an
     * option switched off, a pass failing), the full shadow pass is back within two frames.
     */
    public static boolean replacesShadowPass() {
        RayTracing rt = active();
        if (rt == null || rt.giPass == null || rt.reflectionPass == null || rt.cachePass == null) return false;
        int frame = net.irisshaders.iris.uniforms.SystemTimeUniforms.COUNTER.getAsInt();
        // no sky (Nether, End): the pack has no sun shadows or god rays there (those passes may not even exist)
        boolean sky = skyDimension();
        if (sky && (rt.shadowPass == null || rt.godrayPass == null)) return false;
        boolean all = (!sky || ranRecently(frame, rt.shadowPass.lastRunFrame)) && ranRecently(frame, rt.giPass.lastRunFrame)
                && ranRecently(frame, rt.reflectionPass.lastRunFrame) && ranRecently(frame, rt.cachePass.lastRunFrame)
                && (!sky || ranRecently(frame, rt.godrayPass.lastRunFrame));
        if (all != rt.loggedShadowSkip) {
            rt.loggedShadowSkip = all;
            RTBridge.LOGGER.info(all ? "[RTBridge] All shadow-map effects run on the RT cores: shadow pass reduced to Distant Horizons terrain"
                    : "[RTBridge] Not all RT passes running: full shadow pass");
        }
        return all;
    }

    /** The current dimension has a sky (sun / moon light): false in the Nether and the End. */
    static boolean skyDimension() {
        net.minecraft.client.multiplayer.ClientLevel level = net.minecraft.client.Minecraft.getInstance().level;
        return level == null || level.dimensionType().hasSkyLight();
    }

    /** Ray tracing is switched on and has not failed (the pack's RT options are compiled in only then). */
    public static boolean enabledForPack() {
        RayTracing rt = instance;
        return DlssConfig.instance().rayTracing != 0 && (rt == null || !rt.failed);
    }

    /** Ray tracing is running (cheap check for hooks). */
    public static boolean isActive() {
        return active() != null;
    }

    private static RayTracing active() {
        RayTracing rt = instance;
        return rt != null && !rt.failed && DlssConfig.instance().rayTracing != 0 ? rt : null;
    }

    private void update() {
        long t = CpuTimer.start();
        releaseRetired();
        trimPool();
        CpuTimer.add(CpuTimer.RT_RELEASE, t);
        CpuTimer.subtract(CpuTimer.RT_PASSES, t);
        t = CpuTimer.start();
        scene.frame(commandBuffer());
        CpuTimer.subtract(CpuTimer.RT_PASSES, t);
        updatedThisFrame = true;
    }

    private void guard(Runnable body) {
        long started = CpuTimer.start();
        try {
            body.run();
            CpuTimer.add(CpuTimer.RT_PASSES, started); // (minus the scene update, counted on its own: see update())
        } catch (Throwable t) {
            failed = true;
            RTBridge.LOGGER.error("[RTBridge] Ray tracing stopped after an error (restart the game to retry)", t);
        }
    }

    // ---- resources -------------------------------------------------------------------------------------

    VkCommandBuffer commandBuffer() {
        return ((VulkanCommandEncoderAccessor) device.createCommandEncoder()).rtBridge$commandBuffer();
    }

    /** Submit index of the frame being recorded: its work is done once the submit semaphore reaches this value. */
    long currentSubmitIndex() {
        return ((VulkanCommandEncoderAccessor) device.createCommandEncoder()).rtBridge$currentSubmitIndex();
    }

    private long completedSubmitIndex() {
        long semaphore = ((VulkanCommandEncoderAccessor) device.createCommandEncoder()).rtBridge$submitSemaphore();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer value = stack.mallocLong(1);
            check(vkGetSemaphoreCounterValue(vk, semaphore, value), "vkGetSemaphoreCounterValue");
            return value.get(0);
        }
    }

    /** Release once the GPU has finished the frame currently being recorded. */
    void retire(Runnable release) {
        retired.add(new Retired(currentSubmitIndex(), release));
    }

    void retire(Buffer buffer) {
        if (buffer != null) retire(() -> destroyBuffer(buffer));
    }

    private void releaseRetired() {
        if (retired.isEmpty()) return;
        long done = completedSubmitIndex();
        while (!retired.isEmpty() && retired.peekFirst().submitIndex() <= done) retired.pollFirst().release().run();
    }

    Buffer createBuffer(long size, int usage, boolean hostVisible) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferCreateInfo bi = VkBufferCreateInfo.calloc(stack).sType$Default()
                    .size(Math.max(size, 16)).usage(usage | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT).sharingMode(VK_SHARING_MODE_EXCLUSIVE);
            VmaAllocationCreateInfo ai = VmaAllocationCreateInfo.calloc(stack)
                    .usage(hostVisible ? VMA_MEMORY_USAGE_AUTO : VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE)
                    .flags(hostVisible ? VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT | VMA_ALLOCATION_CREATE_MAPPED_BIT : 0);
            LongBuffer pBuffer = stack.mallocLong(1);
            PointerBuffer pAllocation = stack.mallocPointer(1);
            VmaAllocationInfo info = VmaAllocationInfo.calloc(stack);
            check(vmaCreateBuffer(vma, bi, ai, pBuffer, pAllocation, info), "vmaCreateBuffer");
            long buffer = pBuffer.get(0);
            long address = vkGetBufferDeviceAddress(vk, VkBufferDeviceAddressInfo.calloc(stack).sType$Default().buffer(buffer));
            boolean deviceLocal = true;
            if (hostVisible) {
                java.nio.IntBuffer flags = stack.mallocInt(1);
                vmaGetAllocationMemoryProperties(vma, pAllocation.get(0), flags);
                deviceLocal = (flags.get(0) & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0;
                long[] bytes = (usage & VK_BUFFER_USAGE_STORAGE_BUFFER_BIT) != 0 ? hostStorageBytes : hostOtherBytes;
                bytes[deviceLocal ? 0 : 1] += size;
                if (!deviceLocal && loggedSystemMemory.add(usage))
                    RTBridge.LOGGER.info("[RTBridge] Ray tracing memory: host-written buffers with usage 0x{} are in system memory (first: {} KB)",
                            Integer.toHexString(usage), size / 1024);
            }
            return new Buffer(buffer, pAllocation.get(0), address, hostVisible ? info.pMappedData() : 0L, size,
                    usage | (hostVisible ? Integer.MIN_VALUE : 0), deviceLocal);
        }
    }

    /**
     * A short-lived buffer from the pool (at least {@code size} bytes; hand it back with {@link #recycle}). Sizes are
     * rounded up to a power of two so buffers whose size changes a little from frame to frame can be reused.
     */
    Buffer pooledBuffer(long size, int usage, boolean hostVisible) {
        int key = usage | (hostVisible ? Integer.MIN_VALUE : 0);
        ArrayDeque<Buffer> free = pool.get(key);
        if (free != null) {
            for (java.util.Iterator<Buffer> it = free.iterator(); it.hasNext(); ) {
                Buffer b = it.next();
                if (b.size() >= size && b.size() <= Math.max(size, POOL_MIN_SIZE) * 2) {
                    it.remove();
                    pooledSince.remove(b);
                    return b;
                }
            }
        }
        long rounded = Math.max(POOL_MIN_SIZE, Long.highestOneBit(Math.max(size, 1) - 1) << 1);
        return createBuffer(rounded, usage, hostVisible);
    }

    // ---- uploads into VRAM ---------------------------------------------------------------------------
    // Data shaders read on every ray hit (section / Distant Horizons quad records) lives in VRAM: without resizable BAR
    // the CPU can only write a ~256 MB window of it directly, and the rest of host-written memory is system memory
    // the GPU reads across PCIe. It is written into a staging chunk and copied in the frame's command buffer.

    private static final long STAGING_CHUNK = 8L << 20;
    private Buffer staging;
    private long stagingUsed, stagingSubmit = -1;
    private boolean uploadsRecorded;

    /** A buffer in VRAM (not host-visible), filled with {@link #upload}. */
    Buffer createDeviceBuffer(long size, int usage) {
        return createBuffer(size, usage | VK_BUFFER_USAGE_TRANSFER_DST_BIT, false);
    }

    /** Copies {@code bytes} from host memory {@code src} into {@code dst} at {@code dstOffset}, in this frame's command buffer. */
    void upload(VkCommandBuffer cb, Buffer dst, long dstOffset, long src, long bytes) {
        if (bytes <= 0) return;
        long submit = currentSubmitIndex();
        if (staging == null || stagingSubmit != submit || stagingUsed + bytes > staging.size()) {
            staging = pooledBuffer(Math.max(bytes, STAGING_CHUNK), VK_BUFFER_USAGE_TRANSFER_SRC_BIT, true);
            recycle(staging); // (back to the pool once this frame is done on the GPU; filled until then)
            stagingSubmit = submit;
            stagingUsed = 0;
        }
        long offset = stagingUsed;
        stagingUsed = (offset + bytes + 15) & ~15L;
        org.lwjgl.system.MemoryUtil.memCopy(src, staging.mapped() + offset, bytes);
        flush(staging);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            vkCmdCopyBuffer(cb, staging.handle(), dst.handle(),
                    org.lwjgl.vulkan.VkBufferCopy.calloc(1, stack).srcOffset(offset).dstOffset(dstOffset).size(bytes));
        }
        uploadsRecorded = true;
    }

    /** After the scene update: this frame's uploads -> the shaders that read them. */
    void finishUploads(VkCommandBuffer cb) {
        if (!uploadsRecorded) return;
        uploadsRecorded = false;
        RtScene.memoryBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
    }

    /** Back to the pool once the GPU has finished the frame being recorded. */
    void recycle(Buffer buffer) {
        if (buffer == null) return;
        retire(() -> {
            ArrayDeque<Buffer> free = pool.computeIfAbsent(buffer.usage(), k -> new ArrayDeque<>());
            free.addFirst(buffer);
            pooledSince.put(buffer, poolFrame);
            while (free.size() > POOL_PER_KIND) {
                Buffer old = free.pollLast();
                pooledSince.remove(old);
                destroyBuffer(old);
            }
        });
    }

    /** Free pooled buffers nobody has asked for in a while. */
    private void trimPool() {
        poolFrame++;
        if ((poolFrame & 63) != 0) return;
        for (ArrayDeque<Buffer> free : pool.values()) {
            free.removeIf(b -> {
                Long since = pooledSince.get(b);
                if (since == null || poolFrame - since < POOL_IDLE_FRAMES) return false;
                pooledSince.remove(b);
                destroyBuffer(b);
                return true;
            });
        }
    }

    void destroyBuffer(Buffer buffer) {
        if (buffer.mapped() != 0) {
            long[] bytes = (buffer.usage() & VK_BUFFER_USAGE_STORAGE_BUFFER_BIT) != 0 ? hostStorageBytes : hostOtherBytes;
            bytes[buffer.deviceLocal() ? 0 : 1] -= buffer.size();
        }
        vmaDestroyBuffer(vma, buffer.handle(), buffer.allocation());
    }

    /** Buffers written by the host need a flush when the memory type is not coherent. */
    void flush(Buffer buffer) {
        vmaFlushAllocation(vma, buffer.allocation(), 0, VK_WHOLE_SIZE);
    }

    // Image views of Iris's depth textures (main, no hand, no translucents) for the RT passes, by VkImage.
    // Keyed by the texture object, not its VkImage handle: after a shader pack reload a new texture can get the old
    // one's handle value, and a view of the freed image hung the GPU (reflection pass, no-translucents depth).
    private final java.util.Map<com.mojang.renderpearl.api.textures.GpuTexture, Long> depthViews = new java.util.IdentityHashMap<>();

    /** A depth-aspect view of a depth texture (kept until shutdown; a resize makes new textures, so new views). */
    long depthView(com.mojang.renderpearl.api.textures.GpuTexture texture) {
        com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture t = (com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture) texture;
        for (var it = depthViews.entrySet().iterator(); it.hasNext(); ) { // views of textures Iris has closed
            var e = it.next();
            if (e.getKey().isClosed()) {
                long old = e.getValue();
                retire(() -> org.lwjgl.vulkan.VK10.vkDestroyImageView(vk, old, null));
                it.remove();
            }
        }
        long image = t.vkImage();
        return depthViews.computeIfAbsent(texture, key -> {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                org.lwjgl.vulkan.VkImageViewCreateInfo vi = org.lwjgl.vulkan.VkImageViewCreateInfo.calloc(stack).sType$Default().image(image)
                        .viewType(VK_IMAGE_VIEW_TYPE_2D).format(com.mojang.renderpearl.backend.vulkan.VulkanConst.toVk(t.getFormat()))
                        .subresourceRange(r -> r.aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT).levelCount(1).layerCount(1));
                LongBuffer out = stack.mallocLong(1);
                check(org.lwjgl.vulkan.VK10.vkCreateImageView(vk, vi, null, out), "vkCreateImageView(depth)");
                return out.get(0);
            }
        });
    }

    private void destroy() {
        for (long view : depthViews.values()) org.lwjgl.vulkan.VK10.vkDestroyImageView(vk, view, null);
        depthViews.clear();
        if (debugView != null) debugView.destroy();
        if (shadowPass != null) shadowPass.destroy();
        if (giPass != null) giPass.destroy();
        if (reflectionPass != null) reflectionPass.destroy();
        if (cachePass != null) cachePass.destroy();
        if (godrayPass != null) godrayPass.destroy();
        if (rainPass != null) rainPass.destroy();
        if (litHazePass != null) litHazePass.destroy();
        scene.destroy();
        while (!retired.isEmpty()) retired.pollFirst().release().run();
        for (ArrayDeque<Buffer> free : pool.values()) for (Buffer b : free) destroyBuffer(b);
        pool.clear();
        pooledSince.clear();
        vmaDestroyAllocator(vma);
    }

    /** One line: where the host-written ray tracing buffers alive now are (see hostStorageBytes). */
    String memoryStats() {
        long mb = 1024 * 1024;
        return String.format("host-written buffers: records/storage %d MB in VRAM, %d MB in system memory; other %d MB in VRAM, %d MB in system memory",
                hostStorageBytes[0] / mb, hostStorageBytes[1] / mb, hostOtherBytes[0] / mb, hostOtherBytes[1] / mb);
    }

    /** Logs the device's memory heaps and whether the CPU can write VRAM directly (resizable BAR) and how much. */
    private void logMemoryHeaps(MemoryStack stack) {
        org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties mp = org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties.calloc(stack);
        vkGetPhysicalDeviceMemoryProperties(vk.getPhysicalDevice(), mp);
        StringBuilder b = new StringBuilder();
        long barHeap = -1;
        for (int i = 0; i < mp.memoryTypeCount(); i++) {
            int f = mp.memoryTypes(i).propertyFlags(), heap = mp.memoryTypes(i).heapIndex();
            int both = VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT | VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT;
            if ((f & both) == both) barHeap = Math.max(barHeap, mp.memoryHeaps(heap).size());
        }
        for (int h = 0; h < mp.memoryHeapCount(); h++)
            b.append(h > 0 ? ", " : "").append(mp.memoryHeaps(h).size() / (1024 * 1024)).append(" MB")
                    .append((mp.memoryHeaps(h).flags() & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) != 0 ? " (VRAM)" : "");
        RTBridge.LOGGER.info("[RTBridge] Ray tracing memory: heaps {}; CPU-writable VRAM: {}", b,
                barHeap < 0 ? "none" : barHeap / (1024 * 1024) + " MB heap" + (barHeap > 512L * 1024 * 1024 ? " (resizable BAR)" : " (small BAR window)"));
    }

    static void check(int result, String what) {
        if (result != VK_SUCCESS) throw new IllegalStateException(what + " failed: " + result);
    }
}
