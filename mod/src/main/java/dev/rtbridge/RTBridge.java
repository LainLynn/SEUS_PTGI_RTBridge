package dev.rtbridge;

import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct;
import it.unimi.dsi.fastutil.ints.Int2IntMap;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import net.fabricmc.loader.api.FabricLoader;
import net.irisshaders.iris.targets.RenderTarget;
import net.irisshaders.iris.targets.RenderTargets;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkExtensionProperties;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDevicePresentIdFeaturesKHR;
import org.lwjgl.vulkan.VkQueueFamilyProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Milestone 1: get DLSS's Vulkan requirements into Minecraft's device and initialise NGX.
 * Every entry point is fail-safe: on any error DLSS is disabled and the game continues normally.
 */
public final class RTBridge {
    public static final Logger LOGGER = LoggerFactory.getLogger("RTBridge");
    private static final String BUFFER_DEVICE_ADDRESS_EXT = "VK_KHR_buffer_device_address";

    private static NativeBridge bridge;
    private static boolean loadAttempted;
    private static boolean initialized;
    private static DlssFrame frame;
    private static FrameGen frameGen;

    private RTBridge() {}

    /** gameDir/rtbridge/ holds the native bridge (librtbridge.so / rtbridge.dll), ngx/ (DLSS runtime libraries) and data/ (NGX logs). */
    static Path baseDir() {
        return FabricLoader.getInstance().getGameDir().resolve("rtbridge");
    }

    private static NativeBridge bridge() {
        if (loadAttempted) return bridge;
        loadAttempted = true;
        try {
            Path base = baseDir();
            Path lib = base.resolve(System.mapLibraryName("rtbridge")); // librtbridge.so or rtbridge.dll
            Path snippets = base.resolve("ngx");
            Path data = base.resolve("data");
            if (!Files.isRegularFile(lib)) {
                LOGGER.warn("[RTBridge] DLSS disabled: native bridge not found at {}", lib);
                return null;
            }
            Files.createDirectories(data);
            NativeBridge b = new NativeBridge(lib);
            b.configure(data, snippets, false);
            bridge = b;
            LOGGER.info("[RTBridge] Loaded DLSS bridge from {} (snippets: {})", lib, snippets);
        } catch (Throwable t) {
            LOGGER.error("[RTBridge] DLSS disabled: failed to load native bridge", t);
        }
        return bridge;
    }

    /** Called just before vkCreateDevice: add the extensions + features DLSS needs (when the GPU has them). */
    public static FeatureSet extendDeviceFeatures(FeatureSet original, VulkanPhysicalDevice physicalDevice) {
        NativeBridge b = bridge();
        if (b == null) return original;
        try {
            VkPhysicalDevice vkPd = physicalDevice.vkPhysicalDevice();
            long instance = vkPd.getInstance().address();
            long pd = vkPd.address();

            int[] req = b.featureRequirements(instance, pd, NativeBridge.FEATURE_SUPER_SAMPLING);
            if (req[0] != NativeBridge.NGX_SUCCESS || req[1] != 0) {
                LOGGER.warn("[RTBridge] DLSS not supported on {} (result=0x{}, supportBits={})",
                        physicalDevice.deviceName(), Integer.toHexString(req[0]), req[1]);
                return original;
            }

            Set<String> wanted = new LinkedHashSet<>();
            for (int feature : new int[]{NativeBridge.FEATURE_SUPER_SAMPLING, NativeBridge.FEATURE_RAY_RECONSTRUCTION}) {
                NativeBridge.ExtensionResult r = b.deviceExtensions(instance, pd, feature);
                if (r.result() == NativeBridge.NGX_SUCCESS) wanted.addAll(r.extensions());
                else LOGGER.warn("[RTBridge] Device extension query for feature {} failed: 0x{}", feature, Integer.toHexString(r.result()));
            }

            Set<String> enable = new LinkedHashSet<>();
            for (String ext : wanted) {
                if (physicalDevice.hasDeviceExtension(ext)) enable.add(ext);
                else LOGGER.warn("[RTBridge] GPU lacks DLSS device extension {}", ext);
            }
            if (enable.size() != wanted.size()) {
                LOGGER.warn("[RTBridge] DLSS disabled: missing device extensions");
                return original;
            }

            Set<VulkanFeature> features = new LinkedHashSet<>();
            if (enable.contains(BUFFER_DEVICE_ADDRESS_EXT)) {
                features.add(new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "bufferDeviceAddress"));
            }
            // Reflex: VK_NV_low_latency2 needs present IDs.
            if (physicalDevice.hasDeviceExtension("VK_NV_low_latency2") && physicalDevice.hasDeviceExtension("VK_KHR_present_id")) {
                try { // isolated: a failure here must not cost the DLSS extensions
                    VulkanFeature presentId = new VulkanFeature(new VulkanPNextStruct(
                            VkPhysicalDevicePresentIdFeaturesKHR.class), "presentId");
                    enable.add("VK_NV_low_latency2");
                    enable.add("VK_KHR_present_id");
                    features.add(presentId);
                    Reflex.available = true;
                } catch (Throwable t) {
                    LOGGER.warn("[RTBridge] Reflex unavailable: {}", t.toString());
                }
            }
            // HDR output: the display's brightness metadata for the HDR10 swapchain (optional)
            if (Hdr.requested() && physicalDevice.hasDeviceExtension(Hdr.METADATA_EXT)) {
                enable.add(Hdr.METADATA_EXT);
                Hdr.metadataExtension = true;
            }
            LOGGER.info("[RTBridge] Enabling DLSS device extensions {} and features {}", enable,
                    features.stream().map(VulkanFeature::name).toList());
            return original.composite(new FeatureSet("RTBridge", Set.copyOf(enable), Set.copyOf(features)));
        } catch (Throwable t) {
            LOGGER.error("[RTBridge] DLSS disabled: failed while preparing device extensions", t);
            return original;
        }
    }

    /** Called after Minecraft's VulkanDevice is constructed. */
    public static void onDeviceCreated(VulkanDevice device, VulkanPhysicalDevice physicalDevice) {
        NativeBridge b = bridge();
        if (b == null) return;
        try {
            NativeBridge.ExtensionResult instExts = b.instanceExtensions(NativeBridge.FEATURE_SUPER_SAMPLING);
            Set<String> enabledInst = device.instance().getEnabledExtensions();
            for (String ext : instExts.extensions()) {
                if (!enabledInst.contains(ext)) {
                    LOGGER.warn("[RTBridge] DLSS instance extension {} not explicitly enabled (Minecraft enabled: {})", ext, enabledInst);
                }
            }

            long instance = device.instance().vkInstance().address();
            long pd = physicalDevice.vkPhysicalDevice().address();
            long dev = device.vkDevice().address();
            int r = b.init(instance, pd, dev);
            if (r != NativeBridge.NGX_SUCCESS) {
                LOGGER.error("[RTBridge] NGX init failed: 0x{} (see {})", Integer.toHexString(r), baseDir().resolve("data"));
                return;
            }
            initialized = true;
            b.setMainQueue(device.graphicsQueue().vkQueue().address());
            DlssConfig config = DlssConfig.instance();
            frameGen = new FrameGen(b, device, config);
            Reflex.init(device, config);
            FrameWarp.init(b, config);
            frame = new DlssFrame(b, device, config, frameGen);

            int[] caps = b.queryCaps();
            int[] fg = b.queryFgCaps();
            frameGen.supported = fg[1] == 1;
            LOGGER.info("[RTBridge] DLSS Frame Generation: {} (needs driver update: {}, init 0x{}); FSR 3.1 frame generation: available{}",
                    fg[1] == 1 ? "AVAILABLE" : "unavailable", fg[2] == 1, Integer.toHexString(fg[4]),
                    fg[1] == 1 ? "" : " (used when frameGeneration=on)");
            LOGGER.info("[RTBridge] NGX initialised on {} | DLSS Super Resolution: {} (needs driver update: {}, init 0x{}) | Ray Reconstruction: {} (init 0x{})",
                    physicalDevice.deviceName(),
                    caps[1] == 1 ? "AVAILABLE" : "unavailable", caps[2] == 1, Integer.toHexString(caps[5]),
                    caps[6] == 1 ? "AVAILABLE" : "unavailable", Integer.toHexString(caps[7]));
        } catch (Throwable t) {
            LOGGER.error("[RTBridge] DLSS disabled: init failed", t);
        }
    }

    public static void onDeviceClosing(VulkanDevice device) {
        if (!initialized || bridge == null) return;
        try {
            FrameWarp.stop();
            frame = null;
            frameGen = null;
            bridge.shutdown(device.vkDevice().address());
            initialized = false;
            LOGGER.info("[RTBridge] NGX shut down");
        } catch (Throwable t) {
            LOGGER.error("[RTBridge] NGX shutdown failed", t);
        }
    }

    /** Hook from Iris's composite loop (see CompositeRendererMixin). */
    public static void afterCompositePass(RenderTargets targets, List<GpuTextureView> outputs, String programName) {
        RayTracing.afterCompositePass(targets, outputs, programName);
        Hdr.afterCompositePass(targets, outputs, programName);
        DlssFrame f = frame;
        if (f != null) f.afterPass(targets, outputs);
    }

    /** Hook from RenderTargetsMixin: give the DLSS result buffer storage usage at creation time. */
    public static void onRenderTargetCreated(int index, RenderTarget target) {
        if (!initialized || target == null) return;
        // colortex12 = DLSS result; 13-15 (+12) = ray traced GI hit data, written by the RT cores
        if (index != DlssFrame.RESULT_COLORTEX && !(index >= 13 && index <= 15 && RayTracing.requestedAtStartup())) return;
        try {
            target.enableStorage();
            LOGGER.info("[RTBridge] colortex{} created with storage usage (DLSS writes into it directly)", index);
        } catch (Throwable t) {
            LOGGER.warn("[RTBridge] Could not enable storage on colortex{}; DLSS will use a copy instead: {}", index, t.toString());
        }
    }

    /** Hook: Iris final pass finished (world done, HUD not drawn yet). */
    public static void afterFinalPass() {
        FrameGen f = frameGen;
        if (f != null) f.afterFinalPass(); // (the whole picture)
        FrameWarp.crop();
        Hdr.afterFinalPass();
    }

    // Extra queue (graphics family) reserved at device creation for the Frame Generation present thread.
    private static int presentQueueFamily = -1, presentQueueIndex = -1;

    public static int presentQueueFamily() {
        return presentQueueFamily;
    }

    public static int presentQueueIndex() {
        return presentQueueIndex;
    }

    /** Hook (device creation): ask for one more queue in the graphics family for the present thread. */
    public static Int2IntMap extendQueues(VulkanPhysicalDevice physicalDevice,
                                                                   Int2IntMap queues) {
        if (bridge() == null) return queues;
        try {
            int family = physicalDevice.graphicsQueueFamilyAndIndex().leftInt();
            try (MemoryStack stack = MemoryStack.stackPush()) {
                IntBuffer count = stack.ints(0);
                VK10.vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice.vkPhysicalDevice(), count, null);
                VkQueueFamilyProperties.Buffer props = VkQueueFamilyProperties.calloc(count.get(0), stack);
                VK10.vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice.vkPhysicalDevice(), count, props);
                int used = queues.get(family), max = props.get(family).queueCount();
                if (used >= max) {
                    LOGGER.warn("[RTBridge] No spare queue in family {} ({} of {} used); Frame Generation present thread unavailable", family, used, max);
                    return queues;
                }
                Int2IntMap extended = new Int2IntOpenHashMap(queues);
                extended.put(family, used + 1);
                presentQueueFamily = family;
                presentQueueIndex = used;
                LOGGER.info("[RTBridge] Reserved queue {} of family {} for Frame Generation presenting", used, family);
                return extended;
            }
        } catch (Throwable t) {
            LOGGER.error("[RTBridge] Could not reserve a present queue", t);
            return queues;
        }
    }

    /** Hook (Minecraft.renderFrame, instead of acquire): true if the FG present thread presents this frame. */
    public static boolean fgBeginFrame() {
        FrameGen f = frameGen;
        return f != null && f.beginFrame();
    }

    public static boolean fgPresentingThisFrame() {
        FrameGen f = frameGen;
        return f != null && f.presentingThisFrame();
    }

    public static void fgHandoff(GpuTextureView source) {
        FrameGen f = frameGen;
        if (f != null) f.handoff(source);
    }

    public static void fgQueuePresent() {
        FrameGen f = frameGen;
        if (f != null) f.queuePresent();
    }

    /** Hook (VulkanGpuSurface.configure/close): drain the present thread before the swapchain changes. */
    public static void beforeSwapchainChange() {
        FrameGen f = frameGen;
        if (f != null) f.beforeSwapchainChange();
    }

    /** Hook (Minecraft.renderFrame): Minecraft blits and presents this frame itself. */
    public static void fgSkipFrame() {
        FrameGen f = frameGen;
        if (f != null) f.skipFrame();
    }

    // ---- HDR output (Hdr) ----------------------------------------------------------------------------------------

    /** Instance creation: SDL's instance extensions, plus VK_EXT_swapchain_colorspace for HDR (if supported). */
    public static PointerBuffer hdrInstanceExtensions(PointerBuffer sdl) {
        if (sdl == null || !Hdr.requested()) return sdl;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer n = stack.mallocInt(1);
            VK10.vkEnumerateInstanceExtensionProperties((ByteBuffer) null, n, null);
            VkExtensionProperties.Buffer props = VkExtensionProperties.malloc(n.get(0), stack);
            VK10.vkEnumerateInstanceExtensionProperties((ByteBuffer) null, n, props);
            boolean supported = false;
            for (VkExtensionProperties p : props) if (Hdr.COLORSPACE_EXT.equals(p.extensionNameString())) supported = true;
            if (!supported) {
                LOGGER.warn("[RTBridge] HDR: the Vulkan instance does not support {}", Hdr.COLORSPACE_EXT);
                return sdl;
            }
            int count = sdl.remaining();
            for (int i = 0; i < count; i++) if (Hdr.COLORSPACE_EXT.equals(MemoryUtil.memUTF8(sdl.get(sdl.position() + i)))) return sdl;
            // kept for the instance's lifetime (Minecraft reads the names right away; a few bytes, allocated once)
            PointerBuffer out = MemoryUtil.memAllocPointer(count + 1);
            for (int i = 0; i < count; i++) out.put(i, sdl.get(sdl.position() + i));
            out.put(count, MemoryUtil.memAddress(MemoryUtil.memUTF8(Hdr.COLORSPACE_EXT)));
            LOGGER.info("[RTBridge] HDR: enabling instance extension {}", Hdr.COLORSPACE_EXT);
            return out;
        } catch (Throwable t) {
            LOGGER.error("[RTBridge] HDR: could not add the instance extension", t);
            return sdl;
        }
    }

    public static void hdrOnDeviceCreated(VulkanDevice device) {
        try {
            Hdr.onDeviceCreated(device);
        } catch (Throwable t) {
            LOGGER.error("[RTBridge] HDR setup failed", t);
        }
    }

    public static void hdrOnDeviceClosing() {
        try {
            Hdr.destroy();
            Overscan.destroy();
        } catch (Throwable t) {
            LOGGER.warn("[RTBridge] HDR cleanup failed: {}", t.toString());
        }
    }

    /** Hook (Minecraft.renderFrame, the swapchain blit): with an HDR swapchain, the PQ encoded frame to blit instead. */
    public static GpuTextureView hdrCompose(CommandEncoder encoder, GpuTextureView source) {
        if (!Hdr.active()) return source;
        GpuTextureView out = Hdr.compose(encoder, source);
        FrameGen f = frameGen;
        if (out != source && f != null && f.presentingThisFrame()) f.captureHudless(Hdr.hudlessOutput());
        return out;
    }

    /** rtFireflyClamp for the pack (RTBRIDGE_FIREFLY_CLAMP; 0 = off). */
    public static float fireflyClamp() {
        return DlssConfig.instance().rtFireflyClamp;
    }

    public static boolean reflexAvailable() {
        return Reflex.available;
    }

    public static boolean isInitialized() {
        return initialized;
    }
}
