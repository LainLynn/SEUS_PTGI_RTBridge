// ---------------------------------------------------------------------------------------------
// FSR 3.1 frame interpolation (AMD FidelityFX SDK 1.1.4: frame interpolation + optical flow components)
// Included into rtbridge.cpp so it shares the device, the FG input copies (depth, HUD-less) and helpers.
// Same call layout as dlss_fg_frame, so the mod's present thread works unchanged: the generated frame is
// written into the caller's image (handles[5..6]).
// ---------------------------------------------------------------------------------------------
#include <FidelityFX/host/ffx_frameinterpolation.h>
#include <FidelityFX/host/ffx_opticalflow.h>
#include <FidelityFX/host/backends/vk/ffx_vk.h>

namespace {
struct FsrFg {
    bool created = false;
    std::vector<uint8_t> scratch;
    FfxInterface iface{};
    // The contexts are large opaque blobs (~1 MB each): keep them on the heap.
    FfxFrameInterpolationContext *fi = nullptr;
    FfxOpticalflowContext *of = nullptr;
    bool fiCreated = false, ofCreated = false, sharedCreated = false;
    FfxUInt32 sharedId = 0;
    FfxResourceInternal ofVector{}, ofScd{}, dilatedDepth{}, dilatedMv{}, prevDepth{};
    bool ofVectorOk = false, ofScdOk = false, dilatedDepthOk = false, dilatedMvOk = false, prevDepthOk = false;
    unsigned dispW = 0, dispH = 0, renderW = 0, renderH = 0;
    VkFormat bbFmt = VK_FORMAT_UNDEFINED;
    bool inverted = false;
    uint64_t frameId = 0;
    std::chrono::steady_clock::time_point last;
    bool haveLast = false;
};
FsrFg &g_fsr = *new FsrFg();

void fsrDestroy() {
    FsrFg &F = g_fsr;
    if (!F.created) return;
    safeWaitIdle();
    auto destroyRes = [&](bool &ok, FfxResourceInternal &r) {
        if (ok) F.iface.fpDestroyResource(&F.iface, r, F.sharedId);
        ok = false;
    };
    if (F.sharedCreated) {
        destroyRes(F.ofVectorOk, F.ofVector);
        destroyRes(F.ofScdOk, F.ofScd);
        destroyRes(F.dilatedDepthOk, F.dilatedDepth);
        destroyRes(F.dilatedMvOk, F.dilatedMv);
        destroyRes(F.prevDepthOk, F.prevDepth);
    }
    if (F.fiCreated) ffxFrameInterpolationContextDestroy(F.fi);
    if (F.ofCreated) ffxOpticalflowContextDestroy(F.of);
    if (F.sharedCreated) F.iface.fpDestroyBackendContext(&F.iface, F.sharedId);
    F.fiCreated = F.ofCreated = F.sharedCreated = false;
    delete F.fi;
    delete F.of;
    F.fi = nullptr;
    F.of = nullptr;
    F.created = false;
    F.frameId = 0;
    F.haveLast = false;
}

#define FSR_CHECK(expr, what)                                                                                         \
    do {                                                                                                               \
        FfxErrorCode e_ = (expr);                                                                                      \
        if (e_ != FFX_OK) {                                                                                            \
            char b_[192];                                                                                              \
            std::snprintf(b_, sizeof(b_), "FSR: %s failed (FfxErrorCode 0x%x)", what, static_cast<unsigned>(e_));                                                                  \
            fsrDestroy();                                                                                              \
            return fail(b_);                                                                                           \
        }                                                                                                              \
    } while (0)

// The SDK looks some core-1.1 functions up by their extension alias (e.g. vkGetBufferMemoryRequirements2KHR), which
// returns null when the old extension is not enabled on the device; fall back to the core name.
PFN_vkVoidFunction VKAPI_PTR fsrDeviceProcAddr(VkDevice device, const char *name) {
    PFN_vkVoidFunction f = vkGetDeviceProcAddr(device, name);
    size_t n = std::strlen(name);
    if (!f && n > 3 && (std::strcmp(name + n - 3, "KHR") == 0 || std::strcmp(name + n - 3, "EXT") == 0)) {
        std::string core(name, n - 3);
        f = vkGetDeviceProcAddr(device, core.c_str());
    }
    return f;
}

int fsrEnsure(VkFormat bbFmt, unsigned dispW, unsigned dispH, unsigned renderW, unsigned renderH, bool inverted) {
    FsrFg &F = g_fsr;
    if (F.created && F.bbFmt == bbFmt && F.dispW == dispW && F.dispH == dispH && F.renderW == renderW && F.renderH == renderH &&
        F.inverted == inverted)
        return 0;
    fsrDestroy();

    const size_t maxContexts = 3; // frame interpolation, optical flow, shared resources
    const size_t scratchSize = ffxGetScratchMemorySizeVK(g_physicalDevice, maxContexts);
    F.scratch.assign(scratchSize + 64, 0);
    void *scratch = reinterpret_cast<void *>((reinterpret_cast<uintptr_t>(F.scratch.data()) + 63) & ~uintptr_t(63)); // 64-byte aligned
    VkDeviceContext dc{g_device, g_physicalDevice, fsrDeviceProcAddr};
    FSR_CHECK(ffxGetInterfaceVK(&F.iface, ffxGetDeviceVK(&dc), scratch, scratchSize, maxContexts), "backend init");
    F.created = true;

    FSR_CHECK(F.iface.fpCreateBackendContext(&F.iface, FFX_EFFECT_SHAREDRESOURCES, nullptr, &F.sharedId), "shared context");
    F.sharedCreated = true;

    F.of = new FfxOpticalflowContext();
    FfxOpticalflowContextDescription ofd{};
    ofd.backendInterface = F.iface;
    ofd.resolution = {dispW, dispH};
    FSR_CHECK(ffxOpticalflowContextCreate(F.of, &ofd), "optical flow context");
    F.ofCreated = true;

    F.fi = new FfxFrameInterpolationContext();
    FfxFrameInterpolationContextDescription fid{};
    fid.backendInterface = F.iface;
    fid.flags = inverted ? FFX_FRAMEINTERPOLATION_ENABLE_DEPTH_INVERTED : 0;
    fid.maxRenderSize = {renderW, renderH};
    fid.displaySize = {dispW, dispH};
    fid.backBufferFormat = ffxGetSurfaceFormatVK(bbFmt);
    fid.previousInterpolationSourceFormat = fid.backBufferFormat;
    FSR_CHECK(ffxFrameInterpolationContextCreate(F.fi, &fid), "frame interpolation context");
    F.fiCreated = true;

    FfxOpticalflowSharedResourceDescriptions ofr{};
    FSR_CHECK(ffxOpticalflowGetSharedResourceDescriptions(F.of, &ofr), "optical flow resource descriptions");
    FSR_CHECK(F.iface.fpCreateResource(&F.iface, &ofr.opticalFlowVector, F.sharedId, &F.ofVector), "optical flow vector");
    F.ofVectorOk = true;
    FSR_CHECK(F.iface.fpCreateResource(&F.iface, &ofr.opticalFlowSCD, F.sharedId, &F.ofScd), "scene change buffer");
    F.ofScdOk = true;

    FfxFrameInterpolationSharedResourceDescriptions fir{};
    FSR_CHECK(ffxFrameInterpolationGetSharedResourceDescriptions(F.fi, &fir), "interpolation resource descriptions");
    FSR_CHECK(F.iface.fpCreateResource(&F.iface, &fir.dilatedDepth, F.sharedId, &F.dilatedDepth), "dilated depth");
    F.dilatedDepthOk = true;
    FSR_CHECK(F.iface.fpCreateResource(&F.iface, &fir.dilatedMotionVectors, F.sharedId, &F.dilatedMv), "dilated motion vectors");
    F.dilatedMvOk = true;
    FSR_CHECK(F.iface.fpCreateResource(&F.iface, &fir.reconstructedPrevNearestDepth, F.sharedId, &F.prevDepth), "previous depth");
    F.prevDepthOk = true;

    F.bbFmt = bbFmt;
    F.dispW = dispW;
    F.dispH = dispH;
    F.renderW = renderW;
    F.renderH = renderH;
    F.inverted = inverted;
    F.frameId = 0;
    return 1;
}

// Wraps one of our images for the SDK. It is declared (and left) in UNORDERED_ACCESS = VK_IMAGE_LAYOUT_GENERAL,
// which is where all of Minecraft's images live.
FfxResource fsrImport(VkImage image, VkFormat format, unsigned w, unsigned h, VkImageUsageFlags vkUsage, FfxResourceUsage usage,
                      const wchar_t *name) {
    VkImageCreateInfo ci{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    ci.imageType = VK_IMAGE_TYPE_2D;
    ci.format = format;
    ci.extent = {w, h, 1};
    ci.mipLevels = 1;
    ci.arrayLayers = 1;
    ci.samples = VK_SAMPLE_COUNT_1_BIT;
    ci.usage = vkUsage;
    return ffxGetResourceVK(reinterpret_cast<void *>(image), ffxGetImageResourceDescriptionVK(image, ci, usage), name,
                            FFX_RESOURCE_STATE_UNORDERED_ACCESS);
}
} // namespace

// Same arguments as dlss_fg_frame (handles 0..6, ints 0..14, floats 0..83); the generated frame goes to handles[5..6].
// Returns 1 (success), 2 (contexts (re)created this call, frame generated) or an error (message in dlss_last_error).
EXPORT int fsr_fg_frame(const uint64_t *handles, const int32_t *ints, const float *floats) {
    return onBigStack([&]() -> int {
        if (!g_initialized) return fail("not initialised");
        if (!g_fgDepth.image) return fail("no FG depth captured yet");
        if (!handles[5] || !handles[6]) return fail("FSR frame generation needs an output image");
        VkCommandBuffer cb = reinterpret_cast<VkCommandBuffer>(handles[0]);
        const VkFormat bbFmt = static_cast<VkFormat>(ints[0]);
        const unsigned bbW = ints[1], bbH = ints[2];
        const unsigned renderW = ints[6], renderH = ints[7];
        const bool reset = ints[10] != 0, inverted = ints[11] != 0;
        const bool hudless = ints[13] && g_fgHudless.image;

        int created = fsrEnsure(bbFmt, bbW, bbH, renderW, renderH, inverted);
        if (created < 0) return created;
        FsrFg &F = g_fsr;

        auto now = std::chrono::steady_clock::now();
        float dtMs = F.haveLast ? std::chrono::duration<float, std::milli>(now - F.last).count() : 16.7f;
        F.last = now;
        F.haveLast = true;
        if (!(dtMs > 0.f) || dtMs > 1000.f) dtMs = 16.7f;

        // GPU timing (shared with the DLSS FG timer: only one of the two runs per frame)
        bool timing = true;
        if (!g_frame.fgTimingPool) {
            VkQueryPoolCreateInfo qci{VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO};
            qci.queryType = VK_QUERY_TYPE_TIMESTAMP;
            qci.queryCount = FrameState::TIMING_FRAMES * 2;
            timing = vkCreateQueryPool(g_device, &qci, nullptr, &g_frame.fgTimingPool) == VK_SUCCESS;
            if (g_frame.timestampPeriodNs == 0.f) {
                VkPhysicalDeviceProperties props;
                vkGetPhysicalDeviceProperties(g_physicalDevice, &props);
                g_frame.timestampPeriodNs = props.limits.timestampPeriod;
            }
        }
        const uint32_t slot = static_cast<uint32_t>(g_frame.fgTimingFrame % FrameState::TIMING_FRAMES);
        if (timing) {
            if (g_frame.fgTimingFrame >= FrameState::TIMING_FRAMES) {
                uint64_t data[4] = {};
                if (vkGetQueryPoolResults(g_device, g_frame.fgTimingPool, slot * 2, 2, sizeof(data), data, 2 * sizeof(uint64_t),
                                          VK_QUERY_RESULT_64_BIT | VK_QUERY_RESULT_WITH_AVAILABILITY_BIT) == VK_SUCCESS &&
                    data[1] && data[3] && data[2] >= data[0]) {
                    g_frame.fgTimingSumUs += (data[2] - data[0]) * g_frame.timestampPeriodNs / 1000.0;
                    g_frame.fgTimingCount++;
                }
            }
            vkCmdResetQueryPool(cb, g_frame.fgTimingPool, slot * 2, 2);
            vkCmdWriteTimestamp(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, g_frame.fgTimingPool, slot * 2);
        }
        barrierBeforeDlss(cb);

        const FfxCommandList cmd = ffxGetCommandListVK(cb);
        const VkImageUsageFlags sampled = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
        FfxResource depth = fsrImport(g_fgDepth.image, g_fgDepth.format, g_fgDepth.w, g_fgDepth.h,
                                      sampled | VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT, FFX_RESOURCE_USAGE_DEPTHTARGET, L"RTBridge_Depth");
        FfxResource mv = fsrImport(reinterpret_cast<VkImage>(handles[3]), static_cast<VkFormat>(ints[3]), ints[4], ints[5], sampled,
                                   FFX_RESOURCE_USAGE_READ_ONLY, L"RTBridge_MotionVectors");
        FfxResource backbuffer = fsrImport(reinterpret_cast<VkImage>(handles[1]), bbFmt, bbW, bbH, sampled, FFX_RESOURCE_USAGE_READ_ONLY,
                                           L"RTBridge_Backbuffer");
        FfxResource hud = hudless ? fsrImport(g_fgHudless.image, g_fgHudless.format, g_fgHudless.w, g_fgHudless.h, sampled,
                                              FFX_RESOURCE_USAGE_READ_ONLY, L"RTBridge_HudLess")
                                  : FfxResource{};
        FfxResource output = fsrImport(reinterpret_cast<VkImage>(handles[5]), bbFmt, bbW, bbH,
                                       VK_IMAGE_USAGE_STORAGE_BIT | sampled, FFX_RESOURCE_USAGE_UAV, L"RTBridge_Generated");
        FfxResource dilatedDepth = F.iface.fpGetResource(&F.iface, F.dilatedDepth);
        FfxResource dilatedMv = F.iface.fpGetResource(&F.iface, F.dilatedMv);
        FfxResource prevDepth = F.iface.fpGetResource(&F.iface, F.prevDepth);
        FfxResource ofVector = F.iface.fpGetResource(&F.iface, F.ofVector);
        FfxResource ofScd = F.iface.fpGetResource(&F.iface, F.ofScd);

        const float nearZ = floats[76], farZ = floats[77], fovY = floats[78];
        const bool resetHistory = reset || created == 1;

        // 1. Dilate depth/motion vectors and reconstruct the previous frame's depth (what the FSR upscaler would provide).
        FfxFrameInterpolationPrepareDescription prep{};
        prep.commandList = cmd;
        prep.renderSize = {renderW, renderH};
        prep.jitterOffset = {floats[80], floats[81]};
        prep.motionVectorScale = {floats[82], floats[83]};
        prep.frameTimeDelta = dtMs;
        prep.cameraNear = nearZ;
        prep.cameraFar = farZ;
        prep.viewSpaceToMetersFactor = 1.f; // one block = one metre
        prep.cameraFovAngleVertical = fovY;
        prep.depth = depth;
        prep.motionVectors = mv;
        prep.frameID = F.frameId;
        prep.dilatedDepth = dilatedDepth;
        prep.dilatedMotionVectors = dilatedMv;
        prep.reconstructedPrevDepth = prevDepth;
        for (int i = 0; i < 3; ++i) {
            prep.cameraPosition[i] = floats[64 + i];
            prep.cameraUp[i] = floats[67 + i];
            prep.cameraRight[i] = floats[70 + i];
            prep.cameraForward[i] = floats[73 + i];
        }
        FSR_CHECK(ffxFrameInterpolationPrepare(F.fi, &prep), "prepare");

        // 2. Optical flow on the (HUD-less) frame: catches motion the game's vectors miss (shadows, reflections, the HUD).
        FfxOpticalflowDispatchDescription ofDesc{};
        ofDesc.commandList = cmd;
        ofDesc.color = hudless ? hud : backbuffer;
        ofDesc.opticalFlowVector = ofVector;
        ofDesc.opticalFlowSCD = ofScd;
        ofDesc.reset = resetHistory;
        ofDesc.backbufferTransferFunction = FFX_BACKBUFFER_TRANSFER_FUNCTION_SRGB;
        ofDesc.minMaxLuminance = {0.f, 1.f};
        FSR_CHECK(ffxOpticalflowContextDispatch(F.of, &ofDesc), "optical flow");

        // 3. Interpolate between the previous and this frame.
        FfxFrameInterpolationDispatchDescription fiDesc{};
        fiDesc.commandList = cmd;
        fiDesc.displaySize = {bbW, bbH};
        fiDesc.renderSize = {renderW, renderH};
        fiDesc.currentBackBuffer = backbuffer;
        fiDesc.currentBackBuffer_HUDLess = hud;
        fiDesc.output = output;
        fiDesc.interpolationRect = {0, 0, static_cast<int32_t>(bbW), static_cast<int32_t>(bbH)};
        fiDesc.opticalFlowVector = ofVector;
        fiDesc.opticalFlowSceneChangeDetection = ofScd;
        fiDesc.opticalFlowBufferSize = {ofVector.description.width, ofVector.description.height};
        fiDesc.opticalFlowScale = {1.f / bbW, 1.f / bbH};
        fiDesc.opticalFlowBlockSize = 8;
        fiDesc.cameraNear = nearZ;
        fiDesc.cameraFar = farZ;
        fiDesc.cameraFovAngleVertical = fovY;
        fiDesc.viewSpaceToMetersFactor = 1.f;
        fiDesc.frameTimeDelta = dtMs;
        fiDesc.reset = resetHistory;
        fiDesc.backBufferTransferFunction = FFX_BACKBUFFER_TRANSFER_FUNCTION_SRGB;
        fiDesc.minMaxLuminance[0] = 0.f;
        fiDesc.minMaxLuminance[1] = 1.f;
        fiDesc.frameID = F.frameId;
        fiDesc.dilatedDepth = dilatedDepth;
        fiDesc.dilatedMotionVectors = dilatedMv;
        fiDesc.reconstructedPrevDepth = prevDepth;
        FSR_CHECK(ffxFrameInterpolationDispatch(F.fi, &fiDesc), "interpolation");
        F.frameId++;

        barrierAfterDlss(cb);
        if (timing) {
            vkCmdWriteTimestamp(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, g_frame.fgTimingPool, slot * 2 + 1);
            g_frame.fgTimingFrame++;
        }
        return created == 1 ? 2 : 1;
    });
}
