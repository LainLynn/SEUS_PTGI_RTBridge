// Thin C ABI over the NVIDIA NGX (DLSS) SDK, called from Java via the FFM API: discovery, init and capability
// queries; per frame DLSS Super Resolution / Ray Reconstruction (dlss_evaluate_frame) and Frame Generation (DLSS or
// AMD FSR, fsr_fg.inc) with its own present thread, which also does Frame Warp (frame_warp.inc).

#ifdef _WIN32
#define NOMINMAX
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#endif
#include <vulkan/vulkan.h>
#include "nvsdk_ngx_vk.h"
#include "nvsdk_ngx_defs_dlssd.h"
#include "nvsdk_ngx_helpers.h"
#include "nvsdk_ngx_helpers_vk.h"
#include "nvsdk_ngx_params_dlssd.h"
#include "nvsdk_ngx_helpers_dlssd.h"
#include "nvsdk_ngx_helpers_dlssd_vk.h"
#include "nvsdk_ngx_helpers_dlssg_vk.h"

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cwchar>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <deque>
#include <thread>
#include <type_traits>
#include <functional>
#include <initializer_list>
#include <limits>
#include <mutex>
#include <string>
#include <vector>

#ifdef _WIN32
#define EXPORT extern "C" __declspec(dllexport)
#else
#include <cerrno>
#include <dlfcn.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <unistd.h>
#define EXPORT extern "C" __attribute__((visibility("default")))
#endif

namespace {

// Arbitrary project id for a custom engine (any stable UUID is accepted).
const char *PROJECT_ID = "6d1c8f3a-2b47-4e9a-9c51-7f0e3d2a8b64";
const char *ENGINE_VERSION = "26.3";

std::wstring g_appDataPath;
std::wstring g_snippetDir;
const wchar_t *g_pathList[1];
NVSDK_NGX_FeatureCommonInfo g_commonInfo{};
bool g_configured = false;
bool g_initialized = false;
VkDevice g_device = VK_NULL_HANDLE;
VkPhysicalDevice g_physicalDevice = VK_NULL_HANDLE;
std::string g_lastError;

// Minecraft's graphics queue. All of our recreated resources are only used on this queue (ring slots are only
// recreated once the present thread is done with them), so waiting for it is enough. A device-wide wait would need
// the FG present thread's queue to be externally synchronised as well, which can deadlock while a present blocks
// on the compositor (e.g. during a resize on Wayland).
VkQueue g_mainQueue = VK_NULL_HANDLE;
void safeWaitIdle() {
    if (g_mainQueue) vkQueueWaitIdle(g_mainQueue);
    else vkDeviceWaitIdle(g_device);
}

FILE *g_log = nullptr;
std::mutex g_logMutex;

// Java passes UTF-8 strings.
std::wstring widen(const char *s) {
    std::wstring out;
    if (!s) return out;
#ifdef _WIN32
    int n = MultiByteToWideChar(CP_UTF8, 0, s, -1, nullptr, 0);
    if (n > 0) {
        out.resize(static_cast<size_t>(n));
        MultiByteToWideChar(CP_UTF8, 0, s, -1, out.data(), n);
        out.resize(static_cast<size_t>(n - 1)); // drop the terminator MultiByteToWideChar counted
    }
    return out;
#else
    // UTF-8 -> UTF-32 (wchar_t) by hand: mbstowcs depends on the process locale, which may not be UTF-8.
    const unsigned char *p = reinterpret_cast<const unsigned char *>(s);
    while (*p) {
        unsigned c = *p, extra = c >= 0xF0 ? 3 : c >= 0xE0 ? 2 : c >= 0xC0 ? 1 : 0;
        unsigned cp = extra == 3 ? c & 0x07 : extra == 2 ? c & 0x0F : extra == 1 ? c & 0x1F : c;
        ++p;
        for (unsigned i = 0; i < extra && (*p & 0xC0) == 0x80; ++i) cp = (cp << 6) | (*p++ & 0x3F);
        out.push_back(static_cast<wchar_t>(cp));
    }
    return out;
#endif
}

void NVSDK_CONV ngxLogCallback(const char *message, NVSDK_NGX_Logging_Level, NVSDK_NGX_Feature) {
    std::lock_guard<std::mutex> lock(g_logMutex);
    if (g_log) {
        std::fputs(message, g_log);
        size_t n = std::strlen(message);
        if (n == 0 || message[n - 1] != '\n') std::fputc('\n', g_log);
        std::fflush(g_log);
    }
}

NVSDK_NGX_FeatureDiscoveryInfo makeDiscovery(NVSDK_NGX_Feature feature) {
    NVSDK_NGX_FeatureDiscoveryInfo info{};
    info.SDKVersion = NVSDK_NGX_Version_API;
    info.FeatureID = feature;
    info.Identifier.IdentifierType = NVSDK_NGX_Application_Identifier_Type_Project_Id;
    info.Identifier.v.ProjectDesc.ProjectId = PROJECT_ID;
    info.Identifier.v.ProjectDesc.EngineType = NVSDK_NGX_ENGINE_TYPE_CUSTOM;
    info.Identifier.v.ProjectDesc.EngineVersion = ENGINE_VERSION;
    info.ApplicationDataPath = g_appDataPath.c_str();
    info.FeatureInfo = &g_commonInfo;
    return info;
}

// Writes extension names, newline separated, into out. Returns bytes needed (excluding NUL).
int writeExtensions(uint32_t count, const VkExtensionProperties *props, char *out, int cap) {
    std::string joined;
    for (uint32_t i = 0; i < count; ++i) {
        if (i) joined.push_back('\n');
        joined += props[i].extensionName;
    }
    if (out && cap > 0) {
        size_t n = joined.size() < static_cast<size_t>(cap - 1) ? joined.size() : static_cast<size_t>(cap - 1);
        std::memcpy(out, joined.data(), n);
        out[n] = '\0';
    }
    return static_cast<int>(joined.size());
}

int getInt(NVSDK_NGX_Parameter *p, const char *name, int fallback) {
    int v = fallback;
    if (NVSDK_NGX_FAILED(NVSDK_NGX_Parameter_GetI(p, name, &v))) return fallback;
    return v;
}

// NGX needs >1 MB of stack (it overflows on the JVM main thread's 1 MB stack and crashes
// without a JVM error report). Every entry point therefore runs on one persistent worker thread
// with a 16 MB stack; the caller blocks until the job is done (so Vulkan command buffer access
// stays externally synchronised).
constexpr size_t NGX_STACK_SIZE = 16u * 1024u * 1024u;

struct Worker {
    std::mutex mutex;
    std::condition_variable cv;
    std::function<void()> *job = nullptr;
    bool done = false;
    bool started = false;
};
// Deliberately leaked: the worker thread waits on this condition variable forever, and destroying it
// at process exit (static destructors) would block in the condition variable's destructor and hang the game on quit.
Worker &g_worker = *new Worker();

void workerLoop() {
    std::unique_lock<std::mutex> lock(g_worker.mutex);
    for (;;) {
        g_worker.cv.wait(lock, [] { return g_worker.job != nullptr; });
        std::function<void()> *job = g_worker.job;
        lock.unlock();
        (*job)();
        lock.lock();
        g_worker.job = nullptr;
        g_worker.done = true;
        g_worker.cv.notify_all();
    }
}

// std::thread cannot set a stack size, hence the native thread APIs.
#ifdef _WIN32
DWORD WINAPI workerMain(LPVOID) {
    workerLoop();
    return 0;
}
#else
void *workerMain(void *) {
    workerLoop();
    return nullptr;
}
#endif

bool ensureWorker() {
    if (g_worker.started) return true;
#ifdef _WIN32
    HANDLE thread = CreateThread(nullptr, NGX_STACK_SIZE, workerMain, nullptr, STACK_SIZE_PARAM_IS_A_RESERVATION, nullptr);
    bool ok = thread != nullptr;
    if (ok) {
        CloseHandle(thread);
        g_worker.started = true;
    }
    return ok;
#else
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setstacksize(&attr, NGX_STACK_SIZE);
    pthread_t thread;
    bool ok = pthread_create(&thread, &attr, workerMain, nullptr) == 0;
    pthread_attr_destroy(&attr);
    if (ok) {
        pthread_detach(thread);
        g_worker.started = true;
    }
    return ok;
#endif
}

std::mutex &g_callMutex = *new std::mutex(); // one job at a time (leaked for the same reason)

template <typename F>
int onBigStack(F &&body) {
    std::lock_guard<std::mutex> callLock(g_callMutex);
    int result = static_cast<int>(NVSDK_NGX_Result_Fail);
    std::function<void()> fn = [&] { result = body(); };
    {
        std::unique_lock<std::mutex> lock(g_worker.mutex);
        if (!ensureWorker()) return result;
        g_worker.done = false;
        g_worker.job = &fn;
        g_worker.cv.notify_all();
        g_worker.cv.wait(lock, [] { return g_worker.done; });
    }
    return result;
}

} // namespace

// Must be called first. appDataPath: writable dir for NGX logs/cache. snippetDir: dir holding libnvidia-ngx-dlss*.so.
EXPORT int dlss_configure(const char *appDataPath, const char *snippetDir, int verboseLogging) {
    g_appDataPath = widen(appDataPath);
    g_snippetDir = widen(snippetDir);
    g_pathList[0] = g_snippetDir.c_str();

    g_commonInfo = NVSDK_NGX_FeatureCommonInfo{};
    g_commonInfo.PathListInfo.Path = g_pathList;
    g_commonInfo.PathListInfo.Length = 1;
    g_commonInfo.LoggingInfo.LoggingCallback = ngxLogCallback;
    g_commonInfo.LoggingInfo.MinimumLoggingLevel = verboseLogging ? NVSDK_NGX_LOGGING_LEVEL_VERBOSE : NVSDK_NGX_LOGGING_LEVEL_ON;
    g_commonInfo.LoggingInfo.DisableOtherLoggingSinks = false;

    if (!g_log) {
        std::string logPath = std::string(appDataPath) + "/ngx-bridge.log";
#ifdef _WIN32
        g_log = _wfopen(widen(logPath.c_str()).c_str(), L"w");
#else
        g_log = std::fopen(logPath.c_str(), "w");
#endif
    }
    g_configured = true;
    return 1;
}

// Instance extensions the given feature needs (1 = SuperSampling, 13 = RayReconstruction).
// Returns the NGX result; *outLen receives the length of the newline-separated list.
EXPORT int dlss_instance_extensions(int feature, char *out, int cap, int *outLen) {
    return onBigStack([&]() -> int {
        if (!g_configured) return static_cast<int>(NVSDK_NGX_Result_FAIL_NotInitialized);
        NVSDK_NGX_FeatureDiscoveryInfo info = makeDiscovery(static_cast<NVSDK_NGX_Feature>(feature));
        uint32_t count = 0;
        VkExtensionProperties *props = nullptr;
        NVSDK_NGX_Result r = NVSDK_NGX_VULKAN_GetFeatureInstanceExtensionRequirements(&info, &count, &props);
        int len = NVSDK_NGX_SUCCEED(r) ? writeExtensions(count, props, out, cap) : writeExtensions(0, nullptr, out, cap);
        if (outLen) *outLen = len;
        return static_cast<int>(r);
    });
}

// Device extensions the given feature needs on this physical device.
EXPORT int dlss_device_extensions(VkInstance instance, VkPhysicalDevice physicalDevice, int feature,
                                  char *out, int cap, int *outLen) {
    return onBigStack([&]() -> int {
        if (!g_configured) return static_cast<int>(NVSDK_NGX_Result_FAIL_NotInitialized);
        NVSDK_NGX_FeatureDiscoveryInfo info = makeDiscovery(static_cast<NVSDK_NGX_Feature>(feature));
        uint32_t count = 0;
        VkExtensionProperties *props = nullptr;
        NVSDK_NGX_Result r = NVSDK_NGX_VULKAN_GetFeatureDeviceExtensionRequirements(instance, physicalDevice, &info, &count, &props);
        int len = NVSDK_NGX_SUCCEED(r) ? writeExtensions(count, props, out, cap) : writeExtensions(0, nullptr, out, cap);
        if (outLen) *outLen = len;
        return static_cast<int>(r);
    });
}

// Whether the feature is supported on this GPU/driver/OS. *outSupportBits == 0 means supported.
EXPORT int dlss_feature_requirements(VkInstance instance, VkPhysicalDevice physicalDevice, int feature,
                                     int *outSupportBits, unsigned int *outMinArch) {
    return onBigStack([&]() -> int {
        if (!g_configured) return static_cast<int>(NVSDK_NGX_Result_FAIL_NotInitialized);
        NVSDK_NGX_FeatureDiscoveryInfo info = makeDiscovery(static_cast<NVSDK_NGX_Feature>(feature));
        NVSDK_NGX_FeatureRequirement req{};
        NVSDK_NGX_Result r = NVSDK_NGX_VULKAN_GetFeatureRequirements(instance, physicalDevice, &info, &req);
        if (outSupportBits) *outSupportBits = static_cast<int>(req.FeatureSupported);
        if (outMinArch) *outMinArch = req.MinHWArchitecture;
        return static_cast<int>(r);
    });
}

EXPORT int dlss_init(VkInstance instance, VkPhysicalDevice physicalDevice, VkDevice device) {
    return onBigStack([&]() -> int {
        if (!g_configured) return static_cast<int>(NVSDK_NGX_Result_FAIL_NotInitialized);
        if (g_initialized) return static_cast<int>(NVSDK_NGX_Result_Success);
        NVSDK_NGX_Result r = NVSDK_NGX_VULKAN_Init_with_ProjectID(
            PROJECT_ID, NVSDK_NGX_ENGINE_TYPE_CUSTOM, ENGINE_VERSION, g_appDataPath.c_str(),
            instance, physicalDevice, device, vkGetInstanceProcAddr, vkGetDeviceProcAddr,
            &g_commonInfo, NVSDK_NGX_Version_API);
        g_initialized = NVSDK_NGX_SUCCEED(r);
        if (g_initialized) {
            g_device = device;
            g_physicalDevice = physicalDevice;
        }
        return static_cast<int>(r);
    });
}

// Capability query after init. Out array layout (7 ints):
// [0] SS available, [1] SS needs updated driver, [2] SS min driver major, [3] SS min driver minor,
// [4] SS feature init result, [5] RR available, [6] RR feature init result
EXPORT int dlss_query_caps(int *out) {
    return onBigStack([&]() -> int {
        if (!g_initialized) return static_cast<int>(NVSDK_NGX_Result_FAIL_NotInitialized);
        NVSDK_NGX_Parameter *params = nullptr;
        NVSDK_NGX_Result r = NVSDK_NGX_VULKAN_GetCapabilityParameters(&params);
        if (NVSDK_NGX_FAILED(r) || !params) return static_cast<int>(r);
        out[0] = getInt(params, NVSDK_NGX_Parameter_SuperSampling_Available, 0);
        out[1] = getInt(params, NVSDK_NGX_Parameter_SuperSampling_NeedsUpdatedDriver, 0);
        out[2] = getInt(params, NVSDK_NGX_Parameter_SuperSampling_MinDriverVersionMajor, 0);
        out[3] = getInt(params, NVSDK_NGX_Parameter_SuperSampling_MinDriverVersionMinor, 0);
        out[4] = getInt(params, NVSDK_NGX_Parameter_SuperSampling_FeatureInitResult, 0);
        out[5] = getInt(params, NVSDK_NGX_Parameter_SuperSamplingDenoising_Available, 0);
        out[6] = getInt(params, NVSDK_NGX_Parameter_SuperSamplingDenoising_FeatureInitResult, 0);
        NVSDK_NGX_VULKAN_DestroyParameters(params);
        return static_cast<int>(r);
    });
}

// ---------------------------------------------------------------------------------------------
// Per-frame evaluation: Super Resolution / Ray Reconstruction
// ---------------------------------------------------------------------------------------------
namespace {

// Average GPU time of a block of commands: timestamps in a ring of frames, each read back when its slot comes round
// again (no waiting on the GPU).
struct GpuTimer {
    static constexpr uint32_t FRAMES = 8;
    VkQueryPool pool = VK_NULL_HANDLE;
    float periodNs = 0.f;
    uint64_t frame = 0;
    uint32_t slot = 0;
    bool started = false;
    double sumUs = 0.0;
    uint32_t count = 0;

    // Before the block: the result of the slot about to be reused, then the block's start time.
    void begin(VkCommandBuffer cb) {
        started = false;
        if (!pool) {
            VkQueryPoolCreateInfo qci{VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO};
            qci.queryType = VK_QUERY_TYPE_TIMESTAMP;
            qci.queryCount = FRAMES * 2;
            if (vkCreateQueryPool(g_device, &qci, nullptr, &pool) != VK_SUCCESS) {
                pool = VK_NULL_HANDLE;
                return;
            }
            VkPhysicalDeviceProperties props;
            vkGetPhysicalDeviceProperties(g_physicalDevice, &props);
            periodNs = props.limits.timestampPeriod;
        }
        slot = static_cast<uint32_t>(frame % FRAMES);
        if (frame >= FRAMES) {
            uint64_t data[4] = {};
            if (vkGetQueryPoolResults(g_device, pool, slot * 2, 2, sizeof(data), data, 2 * sizeof(uint64_t),
                                      VK_QUERY_RESULT_64_BIT | VK_QUERY_RESULT_WITH_AVAILABILITY_BIT) == VK_SUCCESS &&
                data[1] && data[3] && data[2] >= data[0]) {
                sumUs += (data[2] - data[0]) * periodNs / 1000.0;
                count++;
            }
        }
        vkCmdResetQueryPool(cb, pool, slot * 2, 2);
        vkCmdWriteTimestamp(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, pool, slot * 2);
        started = true;
    }

    // After the block (skipped when it failed: that slot then reads as unavailable).
    void end(VkCommandBuffer cb) {
        if (!started) return;
        vkCmdWriteTimestamp(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, pool, slot * 2 + 1);
        frame++;
        started = false;
    }

    // Average since the last call in microseconds (-1: no samples); starts a new average.
    float take() {
        if (count == 0) return -1.f;
        float avg = static_cast<float>(sumUs / count);
        sumUs = 0.0;
        count = 0;
        return avg;
    }

    void destroy() {
        if (pool) vkDestroyQueryPool(g_device, pool, nullptr);
        pool = VK_NULL_HANDLE;
        frame = 0;
        started = false;
    }
};

// What a Super Resolution / Ray Reconstruction feature was created with (a change recreates it).
struct FeatureKey {
    unsigned renderW = 0, renderH = 0, outW = 0, outH = 0;
    int quality = -1, flags = -1, preset = -1;
    bool operator==(const FeatureKey &o) const {
        return renderW == o.renderW && renderH == o.renderH && outW == o.outW && outH == o.outH && quality == o.quality &&
               flags == o.flags && preset == o.preset;
    }
};

struct FrameState {
    NVSDK_NGX_Parameter *params = nullptr;
    NVSDK_NGX_Handle *feature = nullptr;
    FeatureKey featKey;

    // Ray Reconstruction (DLSS-RR / "DLSSD") feature; only one of feature / rrFeature exists at a time.
    NVSDK_NGX_Handle *rrFeature = nullptr;
    FeatureKey rrKey;

    // Frame Generation (DLSS-FG / "DLSSG"): independent of SR/RR, runs at the end of the frame.
    NVSDK_NGX_Handle *fgFeature = nullptr;
    unsigned fgW = 0, fgH = 0, fgRenderW = 0, fgRenderH = 0;
    int fgFormat = -1;

    bool outNeedsTransition = false; // the DLSS output image (g_dlssOut) was (re)created

    VkImage depthViewImage = VK_NULL_HANDLE;
    VkFormat depthViewFormat = VK_FORMAT_UNDEFINED;
    VkImageView depthView = VK_NULL_HANDLE;

    GpuTimer timing;   // the DLSS block (barrier .. last barrier)
    GpuTimer fgTiming; // Frame Generation, DLSS or FSR (only one of them runs per frame)
};
FrameState g_frame;

// Image owned by the bridge (FG inputs/outputs). Created on demand, transitioned once to GENERAL.
struct OwnedImage {
    VkImage image = VK_NULL_HANDLE;
    VkDeviceMemory memory = VK_NULL_HANDLE;
    VkImageView view = VK_NULL_HANDLE;
    VkFormat format = VK_FORMAT_UNDEFINED;
    unsigned w = 0, h = 0;
};
OwnedImage g_fgDepth, g_fgHudless, g_fgInterp;
OwnedImage g_dlssOut; // what DLSS writes when the game's image lacks storage usage (then copied into it)

void destroyOwned(OwnedImage &im) {
    if (im.view) vkDestroyImageView(g_device, im.view, nullptr);
    if (im.image) vkDestroyImage(g_device, im.image, nullptr);
    if (im.memory) vkFreeMemory(g_device, im.memory, nullptr);
    im = OwnedImage{};
}

// Returns 1 if (re)created (caller must transition to GENERAL), 0 if reused, -1 on failure.
int ensureOwned(OwnedImage &im, VkFormat format, unsigned w, unsigned h, VkImageUsageFlags usage, VkImageAspectFlags aspect) {
    if (im.image && im.format == format && im.w == w && im.h == h) return 0;
    if (im.image) {
        safeWaitIdle();
        destroyOwned(im);
    }
    VkImageCreateInfo ici{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    ici.imageType = VK_IMAGE_TYPE_2D;
    ici.format = format;
    ici.extent = {w, h, 1};
    ici.mipLevels = 1;
    ici.arrayLayers = 1;
    ici.samples = VK_SAMPLE_COUNT_1_BIT;
    ici.tiling = VK_IMAGE_TILING_OPTIMAL;
    ici.usage = usage;
    if (vkCreateImage(g_device, &ici, nullptr, &im.image) != VK_SUCCESS) return -1;
    VkMemoryRequirements req;
    vkGetImageMemoryRequirements(g_device, im.image, &req);
    VkPhysicalDeviceMemoryProperties mp;
    vkGetPhysicalDeviceMemoryProperties(g_physicalDevice, &mp);
    uint32_t type = UINT32_MAX;
    for (uint32_t i = 0; i < mp.memoryTypeCount; ++i)
        if ((req.memoryTypeBits & (1u << i)) && (mp.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)) { type = i; break; }
    VkMemoryAllocateInfo mai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    mai.allocationSize = req.size;
    mai.memoryTypeIndex = type;
    if (type == UINT32_MAX || vkAllocateMemory(g_device, &mai, nullptr, &im.memory) != VK_SUCCESS) { destroyOwned(im); return -1; }
    vkBindImageMemory(g_device, im.image, im.memory, 0);
    VkImageViewCreateInfo vci{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
    vci.image = im.image;
    vci.viewType = VK_IMAGE_VIEW_TYPE_2D;
    vci.format = format;
    vci.subresourceRange = {aspect, 0, 1, 0, 1};
    if (vkCreateImageView(g_device, &vci, nullptr, &im.view) != VK_SUCCESS) { destroyOwned(im); return -1; }
    im.format = format;
    im.w = w;
    im.h = h;
    return 1;
}

void transitionToGeneral(VkCommandBuffer cb, VkImage image, VkImageAspectFlags aspect) {
    VkImageMemoryBarrier ib{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
    ib.dstAccessMask = VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT;
    ib.oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    ib.newLayout = VK_IMAGE_LAYOUT_GENERAL;
    ib.srcQueueFamilyIndex = ib.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    ib.image = image;
    ib.subresourceRange = {aspect, 0, 1, 0, 1};
    vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 0, nullptr, 0, nullptr, 1, &ib);
}

int fail(const std::string &msg, int code = static_cast<int>(NVSDK_NGX_Result_Fail)) {
    g_lastError = msg;
    return code;
}

void destroyDepthView() {
    if (g_frame.depthView) vkDestroyImageView(g_device, g_frame.depthView, nullptr);
    g_frame.depthView = VK_NULL_HANDLE;
    g_frame.depthViewImage = VK_NULL_HANDLE;
}

void releaseFeature() {
    if (g_frame.feature) NVSDK_NGX_VULKAN_ReleaseFeature(g_frame.feature);
    g_frame.feature = nullptr;
    g_frame.featKey = FeatureKey{};
}

void releaseFGFeature() {
    if (g_frame.fgFeature) NVSDK_NGX_VULKAN_ReleaseFeature(g_frame.fgFeature);
    g_frame.fgFeature = nullptr;
    g_frame.fgW = g_frame.fgH = g_frame.fgRenderW = g_frame.fgRenderH = 0;
    g_frame.fgFormat = -1;
}

void releaseRRFeature() {
    if (g_frame.rrFeature) NVSDK_NGX_VULKAN_ReleaseFeature(g_frame.rrFeature);
    g_frame.rrFeature = nullptr;
    g_frame.rrKey = FeatureKey{};
}

void fgpStopLocked();
void fsrDestroy(); // fsr_fg.inc
void warpDestroyPipeline(); // frame_warp.inc

void releaseAllFrameResources() {
    fgpStopLocked();
    if (g_device) safeWaitIdle();
    releaseFeature();
    releaseRRFeature();
    releaseFGFeature();
    destroyOwned(g_dlssOut);
    destroyDepthView();
    g_frame.timing.destroy();
    g_frame.fgTiming.destroy();
    destroyOwned(g_fgDepth);
    destroyOwned(g_fgHudless);
    destroyOwned(g_fgInterp);
    fsrDestroy();
    warpDestroyPipeline();
    if (g_frame.params) NVSDK_NGX_VULKAN_DestroyParameters(g_frame.params);
    g_frame.params = nullptr;
}

bool isDepthStencil(VkFormat f) {
    return f == VK_FORMAT_D16_UNORM_S8_UINT || f == VK_FORMAT_D24_UNORM_S8_UINT || f == VK_FORMAT_D32_SFLOAT_S8_UINT;
}

// The output image DLSS writes (game textures lack STORAGE usage). Same format as the copy destination.
int ensureOutput(VkFormat format, unsigned w, unsigned h) {
    if (g_dlssOut.image && g_dlssOut.format == format && g_dlssOut.w == w && g_dlssOut.h == h) return 0;
    VkFormatProperties fp;
    vkGetPhysicalDeviceFormatProperties(g_physicalDevice, format, &fp);
    if (!(fp.optimalTilingFeatures & VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT))
        return fail("output format " + std::to_string(format) + " does not support storage images");
    int c = ensureOwned(g_dlssOut, format, w, h, VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
                        VK_IMAGE_ASPECT_COLOR_BIT);
    if (c < 0) return fail("could not create the DLSS output image");
    if (c == 1) g_frame.outNeedsTransition = true;
    return 0;
}

// DLSS needs a depth-only view; Minecraft's view may include the stencil aspect.
int ensureDepthView(VkImage image, VkFormat format) {
    if (g_frame.depthView && g_frame.depthViewImage == image && g_frame.depthViewFormat == format) return 0;
    safeWaitIdle();
    destroyDepthView();
    VkImageViewCreateInfo vci{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
    vci.image = image;
    vci.viewType = VK_IMAGE_VIEW_TYPE_2D;
    vci.format = format;
    vci.subresourceRange = {VK_IMAGE_ASPECT_DEPTH_BIT, 0, 1, 0, 1};
    if (vkCreateImageView(g_device, &vci, nullptr, &g_frame.depthView) != VK_SUCCESS) return fail("vkCreateImageView(depth) failed");
    g_frame.depthViewImage = image;
    g_frame.depthViewFormat = format;
    return 0;
}

// Before DLSS: the pack's passes wrote colour/MV/mask as attachments and depth as a depth attachment.
void barrierBeforeDlss(VkCommandBuffer cb) {
    VkMemoryBarrier mb{VK_STRUCTURE_TYPE_MEMORY_BARRIER};
    mb.srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT |
                       VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT;
    mb.dstAccessMask = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT;
    vkCmdPipelineBarrier(cb,
                         VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT |
                             VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
                         VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 1, &mb, 0, nullptr, 0, nullptr);
}

// After DLSS: its compute (or our copy) wrote the result; the next pass samples it, Iris may mip it. The depth tests
// are in it too: after the Frame Generation depth copy, the HUD may draw into the depth we just read.
void barrierAfterDlss(VkCommandBuffer cb) {
    VkMemoryBarrier mb{VK_STRUCTURE_TYPE_MEMORY_BARRIER};
    mb.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT;
    mb.dstAccessMask = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT |
                       VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT |
                       VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
    vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
                         VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT |
                             VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT |
                             VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                         0, 1, &mb, 0, nullptr, 0, nullptr);
}

void fullBarrier(VkCommandBuffer cb) {
    VkMemoryBarrier mb{VK_STRUCTURE_TYPE_MEMORY_BARRIER};
    mb.srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT;
    mb.dstAccessMask = VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT;
    vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0,
                         1, &mb, 0, nullptr, 0, nullptr);
}

// The NGX parameter block all features share (0, or the NGX failure code).
int ensureParams() {
    if (g_frame.params) return 0;
    NVSDK_NGX_Result r = NVSDK_NGX_VULKAN_GetCapabilityParameters(&g_frame.params);
    return NVSDK_NGX_FAILED(r) ? fail("GetCapabilityParameters failed", static_cast<int>(r)) : 0;
}

// Model preset hint (0 = NVIDIA's default for the mode), applied to every mode so it holds whichever is used.
void setPresetHints(std::initializer_list<const char *> keys, int preset) {
    for (const char *key : keys) NVSDK_NGX_Parameter_SetUI(g_frame.params, key, static_cast<unsigned int>(preset));
}

// Super Resolution. Returns 0 (kept), 1 (created this frame) or the NGX failure code.
int ensureFeature(VkCommandBuffer cb, const FeatureKey &k) {
    if (int e = ensureParams()) return e;
    if (g_frame.feature && g_frame.featKey == k) return 0;
    if (g_frame.feature) {
        safeWaitIdle();
        releaseFeature();
    }
    setPresetHints({NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_DLAA, NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_Quality,
                    NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_Balanced, NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_Performance,
                    NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_UltraPerformance, NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_UltraQuality},
                   k.preset);
    NVSDK_NGX_DLSS_Create_Params cp{};
    cp.Feature.InWidth = k.renderW;
    cp.Feature.InHeight = k.renderH;
    cp.Feature.InTargetWidth = k.outW;
    cp.Feature.InTargetHeight = k.outH;
    cp.Feature.InPerfQualityValue = static_cast<NVSDK_NGX_PerfQuality_Value>(k.quality);
    cp.InFeatureCreateFlags = k.flags;
    NVSDK_NGX_Result r = NGX_VULKAN_CREATE_DLSS_EXT1(g_device, cb, 1, 1, &g_frame.feature, g_frame.params, &cp);
    if (NVSDK_NGX_FAILED(r)) {
        g_frame.feature = nullptr;
        return fail("DLSS feature creation failed (render " + std::to_string(k.renderW) + "x" + std::to_string(k.renderH) +
                    " -> " + std::to_string(k.outW) + "x" + std::to_string(k.outH) + ")", static_cast<int>(r));
    }
    g_frame.featKey = k;
    return 1;
}

// Ray Reconstruction (replaces Super Resolution). Same returns as ensureFeature.
int ensureRRFeature(VkCommandBuffer cb, const FeatureKey &k) {
    if (int e = ensureParams()) return e;
    if (g_frame.rrFeature && g_frame.rrKey == k) return 0;
    safeWaitIdle();
    releaseRRFeature();
    releaseFeature(); // SR and RR are mutually exclusive
    setPresetHints({NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_DLAA,
                    NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_Quality,
                    NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_Balanced,
                    NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_Performance,
                    NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_UltraPerformance,
                    NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_UltraQuality},
                   k.preset);
    NVSDK_NGX_DLSSD_Create_Params cp{};
    cp.InDenoiseMode = NVSDK_NGX_DLSS_Denoise_Mode_DLUnified;
    cp.InRoughnessMode = NVSDK_NGX_DLSS_Roughness_Mode_Packed; // roughness in normals.w
    cp.InUseHWDepth = NVSDK_NGX_DLSS_Depth_Type_HW;
    cp.InWidth = k.renderW;
    cp.InHeight = k.renderH;
    cp.InTargetWidth = k.outW;
    cp.InTargetHeight = k.outH;
    cp.InPerfQualityValue = static_cast<NVSDK_NGX_PerfQuality_Value>(k.quality);
    cp.InFeatureCreateFlags = k.flags;
    NVSDK_NGX_Result r = NGX_VULKAN_CREATE_DLSSD_EXT1(g_device, cb, 1, 1, &g_frame.rrFeature, g_frame.params, &cp);
    if (NVSDK_NGX_FAILED(r)) {
        g_frame.rrFeature = nullptr;
        return fail("Ray Reconstruction feature creation failed", static_cast<int>(r));
    }
    g_frame.rrKey = k;
    return 1;
}

VkImageSubresourceRange colorRange() { return {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}; }

} // namespace

// Records DLSS into the game's current command buffer, then copies the result into the destination image.
// handles: [0] cmdBuffer [1] colorImage [2] colorView [3] depthImage [4] mvImage [5] mvView [6] dstImage
//          [7] biasMaskImage [8] biasMaskView (0 = none)
//          [9] directOutImage [10] directOutView: if set (STORAGE-capable, dst size/format), DLSS writes there
//              and the copy into dstImage is skipped
//          Ray Reconstruction guides (ints[24] == 1): [11] diffuseAlbedoImage [12] view [13] specularAlbedoImage
//              [14] view [15] normalRoughnessImage [16] view (world-space normal, linear roughness in .w)
// ints:    [0] colorFmt [1] colorW [2] colorH [3] depthFmt [4] depthW [5] depthH [6] mvFmt [7] mvW [8] mvH
//          [9] dstFmt [10] dstW [11] dstH [12] renderW [13] renderH [14] baseX [15] baseY
//          [16] reset [17] perfQuality [18] createFlags [19] preset (0 default, 10 J, 11 K, 12 L, 13 M)
//          [20] biasMaskFmt [21] biasMaskW [22] biasMaskH [23] unused
//          [24] mode (0 = Super Resolution, 1 = Ray Reconstruction)
//          [25..27] diffuseAlbedo fmt/w/h [28..30] specularAlbedo fmt/w/h [31..33] normalRoughness fmt/w/h
// floats:  [0] jitterX [1] jitterY [2] mvScaleX [3] mvScaleY
// Returns NGX_Result_Success (1) on success; 2 when the feature was (re)created this frame.
EXPORT int dlss_evaluate_frame(const uint64_t *handles, const int32_t *ints, const float *floats) {
    return onBigStack([&]() -> int {
        if (!g_initialized) return fail("NGX not initialised", static_cast<int>(NVSDK_NGX_Result_FAIL_NotInitialized));
        VkCommandBuffer cb = reinterpret_cast<VkCommandBuffer>(handles[0]);
        VkImage colorImage = reinterpret_cast<VkImage>(handles[1]);
        VkImageView colorView = reinterpret_cast<VkImageView>(handles[2]);
        VkImage depthImage = reinterpret_cast<VkImage>(handles[3]);
        VkImage mvImage = reinterpret_cast<VkImage>(handles[4]);
        VkImageView mvView = reinterpret_cast<VkImageView>(handles[5]);
        VkImage dstImage = reinterpret_cast<VkImage>(handles[6]);

        const VkFormat colorFmt = static_cast<VkFormat>(ints[0]), depthFmt = static_cast<VkFormat>(ints[3]),
                       mvFmt = static_cast<VkFormat>(ints[6]), dstFmt = static_cast<VkFormat>(ints[9]);
        const unsigned colorW = ints[1], colorH = ints[2], depthW = ints[4], depthH = ints[5], mvW = ints[7], mvH = ints[8];
        const unsigned dstW = ints[10], dstH = ints[11], renderW = ints[12], renderH = ints[13];
        const unsigned baseX = ints[14], baseY = ints[15];

        if (isDepthStencil(depthFmt) || depthFmt == VK_FORMAT_D32_SFLOAT || depthFmt == VK_FORMAT_D16_UNORM ||
            depthFmt == VK_FORMAT_X8_D24_UNORM_PACK32) {
            if (ensureDepthView(depthImage, depthFmt) != 0) return static_cast<int>(NVSDK_NGX_Result_Fail);
        } else {
            return fail("unexpected depth format " + std::to_string(depthFmt));
        }
        const bool direct = handles[9] != 0 && handles[10] != 0;
        if (!direct && ensureOutput(dstFmt, dstW, dstH) != 0) return static_cast<int>(NVSDK_NGX_Result_Fail);
        const VkImage outImage = direct ? reinterpret_cast<VkImage>(handles[9]) : g_dlssOut.image;
        const VkImageView outView = direct ? reinterpret_cast<VkImageView>(handles[10]) : g_dlssOut.view;

        const bool rr = ints[24] == 1;
        const FeatureKey key{renderW, renderH, dstW, dstH, ints[17], ints[18], ints[19]};
        int created;
        if (rr) {
            created = ensureRRFeature(cb, key);
        } else {
            if (g_frame.rrFeature) {
                safeWaitIdle();
                releaseRRFeature();
            }
            created = ensureFeature(cb, key);
        }
        if (created != 0 && created != 1) return created; // NGX failure code

        g_frame.timing.begin(cb);
        barrierBeforeDlss(cb);
        if (!direct && g_frame.outNeedsTransition) {
            transitionToGeneral(cb, g_dlssOut.image, VK_IMAGE_ASPECT_COLOR_BIT);
            g_frame.outNeedsTransition = false;
        }

        NVSDK_NGX_Resource_VK color = NVSDK_NGX_Create_ImageView_Resource_VK(colorView, colorImage, colorRange(), colorFmt, colorW, colorH, false);
        NVSDK_NGX_Resource_VK depth = NVSDK_NGX_Create_ImageView_Resource_VK(
            g_frame.depthView, depthImage, {VK_IMAGE_ASPECT_DEPTH_BIT, 0, 1, 0, 1}, depthFmt, depthW, depthH, false);
        NVSDK_NGX_Resource_VK mv = NVSDK_NGX_Create_ImageView_Resource_VK(mvView, mvImage, colorRange(), mvFmt, mvW, mvH, false);
        NVSDK_NGX_Resource_VK out = NVSDK_NGX_Create_ImageView_Resource_VK(outView, outImage, colorRange(), dstFmt, dstW, dstH, true);
        NVSDK_NGX_Resource_VK biasMask{};
        const bool hasBiasMask = handles[7] != 0 && handles[8] != 0;
        if (hasBiasMask)
            biasMask = NVSDK_NGX_Create_ImageView_Resource_VK(reinterpret_cast<VkImageView>(handles[8]), reinterpret_cast<VkImage>(handles[7]),
                                                              colorRange(), static_cast<VkFormat>(ints[20]), ints[21], ints[22], false);

        if (rr) {
            auto guide = [&](int hi, int ii) {
                return NVSDK_NGX_Create_ImageView_Resource_VK(reinterpret_cast<VkImageView>(handles[hi + 1]),
                                                              reinterpret_cast<VkImage>(handles[hi]), colorRange(),
                                                              static_cast<VkFormat>(ints[ii]), ints[ii + 1], ints[ii + 2], false);
            };
            if (!handles[11] || !handles[13] || !handles[15]) return fail("Ray Reconstruction guide buffers missing");
            NVSDK_NGX_Resource_VK diffuseAlbedo = guide(11, 25), specularAlbedo = guide(13, 28), normals = guide(15, 31);
            NVSDK_NGX_VK_DLSSD_Eval_Params rp{};
            rp.pInColor = &color;
            rp.pInOutput = &out;
            rp.pInDepth = &depth;
            rp.pInMotionVectors = &mv;
            rp.pInDiffuseAlbedo = &diffuseAlbedo;
            rp.pInSpecularAlbedo = &specularAlbedo;
            rp.pInNormals = &normals;
            rp.pInRoughness = &normals; // packed: read from normals.w
            rp.InJitterOffsetX = floats[0];
            rp.InJitterOffsetY = floats[1];
            rp.InMVScaleX = floats[2];
            rp.InMVScaleY = floats[3];
            rp.InRenderSubrectDimensions = {renderW, renderH};
            rp.InColorSubrectBase = rp.InDepthSubrectBase = rp.InMVSubrectBase = {baseX, baseY};
            rp.InDiffuseAlbedoSubrectBase = rp.InSpecularAlbedoSubrectBase = {baseX, baseY};
            rp.InNormalsSubrectBase = rp.InRoughnessSubrectBase = {baseX, baseY};
            if (hasBiasMask) {
                rp.pInBiasCurrentColorMask = &biasMask;
                rp.InBiasCurrentColorSubrectBase = {baseX, baseY};
            }
            rp.InReset = (ints[16] || created == 1) ? 1 : 0;
            rp.InPreExposure = 1.0f;
            rp.InExposureScale = 1.0f;
            NVSDK_NGX_Result rr_r = NGX_VULKAN_EVALUATE_DLSSD_EXT(cb, g_frame.rrFeature, g_frame.params, &rp);
            if (NVSDK_NGX_FAILED(rr_r)) return fail("Ray Reconstruction evaluate failed", static_cast<int>(rr_r));
        } else {
            NVSDK_NGX_VK_DLSS_Eval_Params ep{};
            ep.Feature.pInColor = &color;
            ep.Feature.pInOutput = &out;
            ep.pInDepth = &depth;
            ep.pInMotionVectors = &mv;
            ep.InJitterOffsetX = floats[0];
            ep.InJitterOffsetY = floats[1];
            ep.InMVScaleX = floats[2];
            ep.InMVScaleY = floats[3];
            ep.InRenderSubrectDimensions = {renderW, renderH};
            ep.InColorSubrectBase = {baseX, baseY};
            ep.InDepthSubrectBase = {baseX, baseY};
            ep.InMVSubrectBase = {baseX, baseY};
            if (hasBiasMask) {
                ep.pInBiasCurrentColorMask = &biasMask;
                ep.InBiasCurrentColorSubrectBase = {baseX, baseY};
            }
            ep.InReset = (ints[16] || created == 1) ? 1 : 0;
            ep.InPreExposure = 1.0f;
            ep.InExposureScale = 1.0f;
            NVSDK_NGX_Result r = NGX_VULKAN_EVALUATE_DLSS_EXT(cb, g_frame.feature, g_frame.params, &ep);
            if (NVSDK_NGX_FAILED(r)) return fail("DLSS evaluate failed", static_cast<int>(r));
        }

        if (!direct) {
            VkMemoryBarrier mb{VK_STRUCTURE_TYPE_MEMORY_BARRIER};
            mb.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
            mb.dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 1, &mb, 0, nullptr, 0, nullptr);
            VkImageCopy region{};
            region.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
            region.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
            region.extent = {dstW, dstH, 1};
            vkCmdCopyImage(cb, g_dlssOut.image, VK_IMAGE_LAYOUT_GENERAL, dstImage, VK_IMAGE_LAYOUT_GENERAL, 1, &region);
        }
        barrierAfterDlss(cb);
        g_frame.timing.end(cb);
        return created == 1 ? 2 : static_cast<int>(NVSDK_NGX_Result_Success);
    });
}

// Average GPU time (microseconds) of the DLSS block since the last call; -1 if no samples yet. Resets the average.
EXPORT float dlss_read_gpu_time_us() {
    std::lock_guard<std::mutex> callLock(g_callMutex);
    return g_frame.timing.take();
}

// ---------------------------------------------------------------------------------------------
// Frame Generation
// ---------------------------------------------------------------------------------------------

// FG capability query after init. out (4 ints): [0] available [1] needs updated driver [2] min driver major
// [3] feature init result
EXPORT int dlss_query_fg_caps(int *out) {
    return onBigStack([&]() -> int {
        if (!g_initialized) return static_cast<int>(NVSDK_NGX_Result_FAIL_NotInitialized);
        NVSDK_NGX_Parameter *params = nullptr;
        NVSDK_NGX_Result r = NVSDK_NGX_VULKAN_GetCapabilityParameters(&params);
        if (NVSDK_NGX_FAILED(r) || !params) return static_cast<int>(r);
        out[0] = getInt(params, NVSDK_NGX_Parameter_FrameGeneration_Available, 0);
        out[1] = getInt(params, NVSDK_NGX_Parameter_FrameGeneration_NeedsUpdatedDriver, 0);
        out[2] = getInt(params, NVSDK_NGX_Parameter_FrameGeneration_MinDriverVersionMajor, 0);
        out[3] = getInt(params, NVSDK_NGX_Parameter_FrameGeneration_FeatureInitResult, 0);
        NVSDK_NGX_VULKAN_DestroyParameters(params);
        return static_cast<int>(r);
    });
}

// DLSS Frame Generation (from dlss_fg_frame): the frame between the previous and the current backbuffer into outInterp
// (STORAGE-capable, backbuffer size/format). All images are expected in VK_IMAGE_LAYOUT_GENERAL. depthBaseZero: the depth
// is our own render-size copy (base 0), the motion vectors keep their subrect base.
// handles: [0] cmdBuffer [1] backbufferImage [2] backbufferView [3] depthImage [4] mvImage [5] mvView
//          [6] outInterpImage [7] outInterpView [8] hudlessImage [9] hudlessView (0 = none)
//          [10] outRealImage [11] outRealView (0 = none)
// ints:    [0] backbufferFmt [1] backbufferW [2] backbufferH [3] depthFmt [4] depthW [5] depthH
//          [6] mvFmt [7] mvW [8] mvH [9] outInterpFmt [10] hudlessFmt [11] renderW [12] renderH
//          [13] subrectBaseX [14] subrectBaseY (depth + MV) [15] reset [16] depthInverted [17] colorHDR
//          [18] outRealFmt
// floats:  [0..15] cameraViewToClip [16..31] clipToCameraView [32..47] clipToPrevClip [48..63] prevClipToClip
//          (row-major) [64..66] cameraPos [67..69] up [70..72] right [73..75] fwd [76] near [77] far
//          [78] fovRadians [79] aspect [80] jitterX [81] jitterY [82] mvScaleX [83] mvScaleY
// Returns 1 on success, 2 when the feature was (re)created this call.
namespace {
int fgEvaluateImpl(const uint64_t *handles, const int32_t *ints, const float *floats, bool depthBaseZero) {
    if (!g_initialized) return fail("NGX not initialised", static_cast<int>(NVSDK_NGX_Result_FAIL_NotInitialized));
    VkCommandBuffer cb = reinterpret_cast<VkCommandBuffer>(handles[0]);
    const VkFormat bbFmt = static_cast<VkFormat>(ints[0]), depthFmt = static_cast<VkFormat>(ints[3]),
                   mvFmt = static_cast<VkFormat>(ints[6]), outFmt = static_cast<VkFormat>(ints[9]);
    const unsigned bbW = ints[1], bbH = ints[2], renderW = ints[11], renderH = ints[12];
    const VkImage depthImage = reinterpret_cast<VkImage>(handles[3]);
    // Our own depth copy already has a depth-only view; don't thrash the shared (DLSS) depth-view cache.
    const bool ownDepth = g_fgDepth.image && depthImage == g_fgDepth.image;
    if (!ownDepth && ensureDepthView(depthImage, depthFmt) != 0) return static_cast<int>(NVSDK_NGX_Result_Fail);
    const VkImageView depthView = ownDepth ? g_fgDepth.view : g_frame.depthView;

    if (int e = ensureParams()) return e;
    int created = 0;
    if (!g_frame.fgFeature || g_frame.fgW != bbW || g_frame.fgH != bbH || g_frame.fgFormat != ints[0] ||
        g_frame.fgRenderW != renderW || g_frame.fgRenderH != renderH) {
        if (g_frame.fgFeature) {
            safeWaitIdle();
            releaseFGFeature();
        }
        NVSDK_NGX_DLSSG_Create_Params cp{};
        cp.Width = bbW;
        cp.Height = bbH;
        cp.NativeBackbufferFormat = static_cast<unsigned int>(bbFmt);
        cp.RenderWidth = renderW;
        cp.RenderHeight = renderH;
        cp.DynamicResolutionScaling = false;
        NVSDK_NGX_Result r = NGX_VK_CREATE_DLSSG(cb, 1, 1, &g_frame.fgFeature, g_frame.params, &cp);
        if (NVSDK_NGX_FAILED(r)) {
            g_frame.fgFeature = nullptr;
            return fail("Frame Generation feature creation failed", static_cast<int>(r));
        }
        g_frame.fgW = bbW;
        g_frame.fgH = bbH;
        g_frame.fgFormat = ints[0];
        g_frame.fgRenderW = renderW;
        g_frame.fgRenderH = renderH;
        created = 1;
    }

    auto view = [&](int hi, VkFormat fmt, unsigned w, unsigned h, bool rw) {
        return NVSDK_NGX_Create_ImageView_Resource_VK(reinterpret_cast<VkImageView>(handles[hi + 1]),
                                                      reinterpret_cast<VkImage>(handles[hi]), colorRange(), fmt, w, h, rw);
    };
    NVSDK_NGX_Resource_VK backbuffer = view(1, bbFmt, bbW, bbH, false);
    NVSDK_NGX_Resource_VK depth = NVSDK_NGX_Create_ImageView_Resource_VK(
        depthView, depthImage, {VK_IMAGE_ASPECT_DEPTH_BIT, 0, 1, 0, 1}, depthFmt, ints[4], ints[5], false);
    NVSDK_NGX_Resource_VK mv = view(4, mvFmt, ints[7], ints[8], false);
    NVSDK_NGX_Resource_VK outInterp = view(6, outFmt, bbW, bbH, true);
    NVSDK_NGX_Resource_VK hudless{}, outReal{};
    const bool hasHudless = handles[8] && handles[9], hasOutReal = handles[10] && handles[11];
    if (hasHudless) hudless = view(8, static_cast<VkFormat>(ints[10]), bbW, bbH, false);
    if (hasOutReal) outReal = view(10, static_cast<VkFormat>(ints[18]), bbW, bbH, true);

    NVSDK_NGX_VK_DLSSG_Eval_Params ep{};
    ep.pBackbuffer = &backbuffer;
    ep.pDepth = &depth;
    ep.pMVecs = &mv;
    ep.pHudless = hasHudless ? &hudless : nullptr;
    ep.pOutputInterpFrame = &outInterp;
    ep.pOutputRealFrame = hasOutReal ? &outReal : nullptr;

    NVSDK_NGX_DLSSG_Opt_Eval_Params op{};
    std::memcpy(op.cameraViewToClip, floats + 0, sizeof(op.cameraViewToClip));
    std::memcpy(op.clipToCameraView, floats + 16, sizeof(op.clipToCameraView));
    std::memcpy(op.clipToPrevClip, floats + 32, sizeof(op.clipToPrevClip));
    std::memcpy(op.prevClipToClip, floats + 48, sizeof(op.prevClipToClip));
    for (int i = 0; i < 4; ++i)
        for (int j = 0; j < 4; ++j) op.clipToLensClip[i][j] = i == j ? 1.f : 0.f;
    std::memcpy(op.cameraPos, floats + 64, sizeof(op.cameraPos));
    std::memcpy(op.cameraUp, floats + 67, sizeof(op.cameraUp));
    std::memcpy(op.cameraRight, floats + 70, sizeof(op.cameraRight));
    std::memcpy(op.cameraFwd, floats + 73, sizeof(op.cameraFwd));
    op.cameraNear = floats[76];
    op.cameraFar = floats[77];
    op.cameraFOV = floats[78];
    op.cameraAspectRatio = floats[79];
    op.jitterOffset[0] = floats[80];
    op.jitterOffset[1] = floats[81];
    // floats[82..83] scale the motion vectors to render pixels, the same as for DLSS-SR/RR and FSR. The SDK header
    // speaks of "[-1, 1] range", but dividing by the render size makes DLSS-FG see (almost) no motion: it then relies on
    // its optical flow alone, which mismatches repeating patterns (fences, bars). Measured with native/test/fg_fence_test.c.
    op.mvecScale[0] = floats[82];
    op.mvecScale[1] = floats[83];
    op.colorBuffersHDR = ints[17] != 0;
    op.depthInverted = ints[16] != 0;
    op.cameraMotionIncluded = true;
    // The value that marks an invalid (unwritten) motion vector. Left at 0 by op{}, every motionless pixel counted
    // as invalid. Streamline's default: a value our motion vectors never take.
    op.motionVectorsInvalidValue = std::numeric_limits<float>::max();
    op.reset = ints[15] != 0 || created;
    op.mvecsSubrectBase = {static_cast<unsigned>(ints[13]), static_cast<unsigned>(ints[14])};
    op.mvecsSubrectSize = {renderW, renderH};
    op.depthSubrectBase = depthBaseZero ? NVSDK_NGX_Coordinates{0, 0} : op.mvecsSubrectBase;
    op.depthSubrectSize = op.mvecsSubrectSize;
    op.backbufferSubrectSize = {bbW, bbH};
    op.outputInterpSubrectSize = {bbW, bbH};
    if (hasHudless) op.hudLessSubrectSize = {bbW, bbH};
    if (hasOutReal) op.outputRealSubrectSize = {bbW, bbH};

    barrierBeforeDlss(cb);
    NVSDK_NGX_Result r = NGX_VK_EVALUATE_DLSSG(cb, g_frame.fgFeature, g_frame.params, &ep, &op);
    if (NVSDK_NGX_FAILED(r)) return fail("Frame Generation evaluate failed", static_cast<int>(r));
    barrierAfterDlss(cb);
    return created ? 2 : static_cast<int>(NVSDK_NGX_Result_Success);
}
} // namespace

// During the DLSS pass: copy the render-resolution depth region (Minecraft may reuse depth for the HUD).
// (No NGX calls: runs on the caller's thread, only serialised with the other entry points.)
EXPORT int dlss_fg_capture_depth(VkCommandBuffer cb, VkImage depthImage, int format, int renderW, int renderH, int baseX, int baseY) {
    std::lock_guard<std::mutex> callLock(g_callMutex);
    if (!g_initialized) return static_cast<int>(NVSDK_NGX_Result_FAIL_NotInitialized);
    const VkFormat fmt = static_cast<VkFormat>(format);
    int c = ensureOwned(g_fgDepth, fmt, renderW, renderH,
                        VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_SAMPLED_BIT |
                            VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT,
                        VK_IMAGE_ASPECT_DEPTH_BIT);
    if (c < 0) return fail("could not create FG depth copy");
    if (c == 1) transitionToGeneral(cb, g_fgDepth.image, VK_IMAGE_ASPECT_DEPTH_BIT);
    barrierBeforeDlss(cb);
    VkImageCopy region{};
    region.srcSubresource = {VK_IMAGE_ASPECT_DEPTH_BIT, 0, 0, 1};
    region.dstSubresource = {VK_IMAGE_ASPECT_DEPTH_BIT, 0, 0, 1};
    region.srcOffset = {baseX, baseY, 0};
    region.extent = {static_cast<unsigned>(renderW), static_cast<unsigned>(renderH), 1};
    vkCmdCopyImage(cb, depthImage, VK_IMAGE_LAYOUT_GENERAL, g_fgDepth.image, VK_IMAGE_LAYOUT_GENERAL, 1, &region);
    barrierAfterDlss(cb);
    return static_cast<int>(NVSDK_NGX_Result_Success);
}

// After the shader pack's final pass, before the HUD: keep a HUD-less copy of the frame.
// (No NGX calls: runs on the caller's thread, only serialised with the other entry points.)
EXPORT int dlss_fg_capture_hudless(VkCommandBuffer cb, VkImage src, int format, int w, int h) {
    std::lock_guard<std::mutex> callLock(g_callMutex);
    if (!g_initialized) return static_cast<int>(NVSDK_NGX_Result_FAIL_NotInitialized);
    int c = ensureOwned(g_fgHudless, static_cast<VkFormat>(format), w, h,
                        VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
                        VK_IMAGE_ASPECT_COLOR_BIT);
    if (c < 0) return fail("could not create FG HUD-less copy");
    if (c == 1) transitionToGeneral(cb, g_fgHudless.image, VK_IMAGE_ASPECT_COLOR_BIT);
    barrierBeforeDlss(cb);
    VkImageCopy region{};
    region.srcSubresource = region.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    region.extent = {static_cast<unsigned>(w), static_cast<unsigned>(h), 1};
    vkCmdCopyImage(cb, src, VK_IMAGE_LAYOUT_GENERAL, g_fgHudless.image, VK_IMAGE_LAYOUT_GENERAL, 1, &region);
    barrierAfterDlss(cb);
    return static_cast<int>(NVSDK_NGX_Result_Success);
}

// At the swapchain blit: generate the in-between frame from the previous and this backbuffer.
// handles: [0] cmdBuffer [1] backbufferImage [2] backbufferView [3] mvImage [4] mvView
//          [5] outputImage [6] outputView: optional caller-owned STORAGE image (backbuffer size/format) to
//              receive the generated frame; if 0, an internal image is used
// ints:    [0] backbufferFmt [1] backbufferW [2] backbufferH [3] mvFmt [4] mvW [5] mvH [6] renderW [7] renderH
//          [8] mvBaseX [9] mvBaseY [10] reset [11] depthInverted [12] show (copy generated frame over the backbuffer)
//          [13] useHudless [14] the HUD-less picture is the backbuffer too (Frame Warp's hidden margin)
// floats:  as fgEvaluateImpl (84 values)
EXPORT int dlss_fg_frame(const uint64_t *handles, const int32_t *ints, const float *floats) {
    return onBigStack([&]() -> int {
        if (!g_initialized) return static_cast<int>(NVSDK_NGX_Result_FAIL_NotInitialized);
        if (!g_fgDepth.image) return fail("no FG depth captured yet");
        VkCommandBuffer cb = reinterpret_cast<VkCommandBuffer>(handles[0]);
        const VkFormat bbFmt = static_cast<VkFormat>(ints[0]);
        const unsigned bbW = ints[1], bbH = ints[2];
        const bool external = handles[5] && handles[6];
        if (!external) {
            int c = ensureOwned(g_fgInterp, bbFmt, bbW, bbH,
                                VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
                                VK_IMAGE_ASPECT_COLOR_BIT);
            if (c < 0) return fail("could not create FG output image (format may not support storage)");
            if (c == 1) transitionToGeneral(cb, g_fgInterp.image, VK_IMAGE_ASPECT_COLOR_BIT);
        }
        const uint64_t outImage = external ? handles[5] : reinterpret_cast<uint64_t>(g_fgInterp.image);
        const uint64_t outView = external ? handles[6] : reinterpret_cast<uint64_t>(g_fgInterp.view);

        g_frame.fgTiming.begin(cb); // (FG + the optional copy)

        const bool wide = ints[14] && g_fgHudless.image;
        uint64_t h[12] = {handles[0], wide ? reinterpret_cast<uint64_t>(g_fgHudless.image) : handles[1],
                          wide ? reinterpret_cast<uint64_t>(g_fgHudless.view) : handles[2], reinterpret_cast<uint64_t>(g_fgDepth.image), handles[3], handles[4],
                          outImage, outView,
                          ints[13] && g_fgHudless.image ? reinterpret_cast<uint64_t>(g_fgHudless.image) : 0,
                          ints[13] && g_fgHudless.image ? reinterpret_cast<uint64_t>(g_fgHudless.view) : 0, 0, 0};
        int32_t in[19] = {ints[0], ints[1], ints[2], static_cast<int32_t>(g_fgDepth.format), static_cast<int32_t>(g_fgDepth.w),
                          static_cast<int32_t>(g_fgDepth.h), ints[3], ints[4], ints[5], ints[0],
                          static_cast<int32_t>(g_fgHudless.format), ints[6], ints[7], ints[8], ints[9], ints[10], ints[11], 0, 0};
        // Depth was copied to its own render-size image (base 0); MVs keep their subrect base.
        int r = fgEvaluateImpl(h, in, floats, true);
        if (r != 1 && r != 2) return r;

        if (ints[12] && !external) {
            VkMemoryBarrier mb{VK_STRUCTURE_TYPE_MEMORY_BARRIER};
            mb.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
            mb.dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 1, &mb, 0, nullptr, 0, nullptr);
            VkImageCopy region{};
            region.srcSubresource = region.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
            region.extent = {bbW, bbH, 1};
            vkCmdCopyImage(cb, g_fgInterp.image, VK_IMAGE_LAYOUT_GENERAL, reinterpret_cast<VkImage>(handles[1]),
                           VK_IMAGE_LAYOUT_GENERAL, 1, &region);
            barrierAfterDlss(cb);
        }
        g_frame.fgTiming.end(cb);
        return r;
    });
}

#include "fsr_fg.inc"
#include "frame_warp.inc"

// ---------------------------------------------------------------------------------------------
// Frame Generation present thread (stage 4)
// The render thread copies each finished real frame into a ring slot (and FG writes the generated frame
// next to it) inside Minecraft's command buffer, then queues the slot. This thread, on its own queue, waits
// GPU-side for Minecraft's timeline semaphore, presents the generated frame, waits half a frame interval,
// then presents the real frame. Swapchain waits never block the render thread.
// With Frame Warp it also runs without Frame Generation (real frames only): each picture is held until the GPU has
// finished it, then turned to the mouse's newest position and presented.
// ---------------------------------------------------------------------------------------------
namespace {
struct FgpJob {
    uint64_t presentId; // Reflex: real frame's present ID (generated frame uses presentId - 1); 0 = none
    int slot;
    VkSemaphore timeline;
    uint64_t value;
    bool hasGen;
    bool warp; // Fgp::warp[slot] and its images are filled in
    VkSwapchainKHR swapchain;
    uint32_t w, h;
    std::chrono::steady_clock::time_point queued; // handed over (just after Minecraft's submit)
};

struct Fgp {
    static constexpr int SLOTS = 3;
    static constexpr uint32_t RING = 6;
    bool started = false;
    std::thread thread;
    std::mutex m;
    std::condition_variable cv;
    std::deque<FgpJob> jobs;
    bool stop = false;
    bool busy = false;
    VkQueue queue = VK_NULL_HANDLE;
    uint32_t family = 0;
    VkCommandPool pool = VK_NULL_HANDLE;
    VkCommandBuffer cbs[RING] = {};
    VkFence fences[RING] = {};
    VkSemaphore acquired[RING] = {};
    uint64_t submits = 0;
    VkSwapchainKHR swapchain = VK_NULL_HANDLE;
    std::vector<VkImage> images;
    std::vector<VkSemaphore> done;
    OwnedImage real[SLOTS], gen[SLOTS];
    bool slotBusy[SLOTS] = {};
    // Frame Warp: what each slot's frame was rendered with, its picture without the HUD and its depth; the output
    // (one is enough: only this thread's queue uses it, one present after the other).
    WarpFrame warp[SLOTS];
    OwnedImage hudless[SLOTS], depth[SLOTS], cropped[SLOTS], warpOut; // cropped: only with a hidden margin
    GpuTimer warpTiming; // (under m)
    uint64_t warped = 0; // statistics since the last dlss_fw_stats, under m
    double warpDegrees = 0, warpNewerMs = 0;
    int nextSlot = 0;
    std::atomic<int> lastError{0};
    // Set when the current swapchain reports out-of-date/suboptimal/timeout: further frames for it are dropped
    // immediately (no acquire/present that could block) until Minecraft recreates it (dlss_fgp_invalidate_swapchain).
    bool swapchainBroken = false;
    std::atomic<uint64_t> presented{0}, skippedGen{0}, dropped{0};
    // Reflex (VK_NV_low_latency2): our present queue is an out-of-band present queue.
    PFN_vkSetLatencyMarkerNV setLatencyMarker = nullptr;
    double intervalMs = 16.0;
    // Pacing statistics since the last dlss_fgp_stats, under m: pairs shown, GPU done after the hand-off, generated -> real
    uint64_t pairs = 0;
    double gpuDoneMs = 0, gapMs = 0;
    // evenness: how far the time between two pictures is from half the frame interval
    uint64_t gaps = 0, gapsOff = 0;
    double gapOffMs = 0;
    int outliers = 0;
    std::chrono::steady_clock::time_point lastQueued;
    bool haveLastQueued = false;
};
Fgp &g_fgp = *new Fgp();

void fgpDestroySwapchainState() {
    for (VkSemaphore s : g_fgp.done) vkDestroySemaphore(g_device, s, nullptr);
    g_fgp.done.clear();
    g_fgp.images.clear();
    g_fgp.swapchain = VK_NULL_HANDLE;
}

// Waits until the GPU has finished the frame (its real and its generated picture).
bool fgpWaitGpu(const FgpJob &job) {
    VkSemaphoreWaitInfo wi{VK_STRUCTURE_TYPE_SEMAPHORE_WAIT_INFO};
    wi.semaphoreCount = 1;
    wi.pSemaphores = &job.timeline;
    wi.pValues = &job.value;
    return vkWaitSemaphores(g_device, &wi, 250000000ull /* 250 ms */) == VK_SUCCESS;
}

// Frame Warp, on the present thread once the swapchain image is there: wait for the GPU to finish the frame (sampling
// the mouse any earlier would only make it older), then work out the turn. False: present the picture as it is.
bool fgpWarpTarget(const FgpJob &job, bool real, WarpPush &push) {
    Fgp &F = g_fgp;
    if (!fgpWaitGpu(job)) return false;
    const WarpFrame &f = F.warp[job.slot];
    double x, y;
    {
        std::lock_guard<std::mutex> lock(g_mouse.m);
        x = g_mouse.x;
        y = g_mouse.y;
    }
    if (real) {
        const double ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - f.sampled).count();
        const double before = g_warpReachMs.load();
        if (ms < 120.0) g_warpReachMs = before == 0.0 ? ms : before + (ms - before) * 0.05;
    }
    double degrees = 0;
    if (!warpTarget(f, x, y, !real, push, &degrees)) return false;
    if (degrees < WARP_MIN_DEGREES) return true; // (cropped only: not a turn to count)
    std::lock_guard<std::mutex> lock(F.m);
    F.warped++;
    F.warpDegrees += degrees;
    F.warpNewerMs += std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - f.sampled).count();
    return true;
}

// Presents one image; returns the fence of its submission (or VK_NULL_HANDLE on failure, error in lastError).
VkFence fgpPresent(const FgpJob &job, VkImage src, uint32_t srcW, uint32_t srcH, uint64_t presentId, bool real) {
    Fgp &F = g_fgp;
    if (F.swapchainBroken) {
        F.dropped++;
        return VK_NULL_HANDLE;
    }
    if (F.swapchain != job.swapchain) {
        vkQueueWaitIdle(F.queue); // only this thread uses F.queue
        fgpDestroySwapchainState();
        uint32_t n = 0;
        if (vkGetSwapchainImagesKHR(g_device, job.swapchain, &n, nullptr) != VK_SUCCESS || n == 0) {
            F.lastError = VK_ERROR_OUT_OF_DATE_KHR;
            return VK_NULL_HANDLE;
        }
        F.images.resize(n);
        vkGetSwapchainImagesKHR(g_device, job.swapchain, &n, F.images.data());
        VkSemaphoreCreateInfo sci{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
        F.done.resize(n);
        for (uint32_t i = 0; i < n; ++i) vkCreateSemaphore(g_device, &sci, nullptr, &F.done[i]);
        F.swapchain = job.swapchain;
    }
    const uint32_t r = static_cast<uint32_t>(F.submits % Fgp::RING);
    vkWaitForFences(g_device, 1, &F.fences[r], VK_TRUE, UINT64_MAX);
    uint32_t index = 0;
    VkResult ar = vkAcquireNextImageKHR(g_device, job.swapchain, 100000000ull /* 100 ms */, F.acquired[r], VK_NULL_HANDLE, &index);
    if (ar != VK_SUCCESS && ar != VK_SUBOPTIMAL_KHR) {
        F.lastError = ar == VK_TIMEOUT || ar == VK_NOT_READY ? VK_SUBOPTIMAL_KHR : ar; // ask Minecraft to recreate it
        F.swapchainBroken = true;
        return VK_NULL_HANDLE;
    }
    WarpPush push;
    const bool warp = job.warp && fgpWarpTarget(job, real, push);
    // (a generated frame with a hidden margin cannot be shown as it is)
    if (!warp && !real && job.warp && F.warp[job.slot].shown < 1.0) src = F.real[job.slot].image;
    vkResetFences(g_device, 1, &F.fences[r]);
    VkCommandBuffer cb = F.cbs[r];
    vkResetCommandBuffer(cb, 0);
    VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    vkBeginCommandBuffer(cb, &bi);
    if (warp) {
        const int s = job.slot;
        std::lock_guard<std::mutex> lock(F.m);
        F.warpTiming.begin(cb);
        // (without Frame Generation the gen image is never written; the shader does not read it then)
        warpRecord(cb, F.hudless[s].view, F.real[s].view, F.gen[s].view, F.depth[s].view, F.warpOut.view,
                   F.warp[s].shown < 1.0 ? F.cropped[s].view : F.hudless[s].view, push, srcW, srcH,
                   F.depth[s].w, F.depth[s].h);
        F.warpTiming.end(cb);
        src = F.warpOut.image;
    }
    VkImageMemoryBarrier toDst{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
    toDst.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    toDst.oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    toDst.newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    toDst.srcQueueFamilyIndex = toDst.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    toDst.image = F.images[index];
    toDst.subresourceRange = colorRange();
    VkMemoryBarrier srcReady{VK_STRUCTURE_TYPE_MEMORY_BARRIER};
    srcReady.srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT;
    srcReady.dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
    vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 1, &srcReady, 0, nullptr, 1, &toDst);
    VkImageBlit blit{};
    blit.srcSubresource = blit.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    const int32_t w = static_cast<int32_t>(srcW < job.w ? srcW : job.w), h = static_cast<int32_t>(srcH < job.h ? srcH : job.h);
    blit.srcOffsets[1] = {w, h, 1};
    blit.dstOffsets[0] = {0, h, 0}; // vertical flip, like Minecraft's own swapchain blit
    blit.dstOffsets[1] = {w, 0, 1};
    vkCmdBlitImage(cb, src, VK_IMAGE_LAYOUT_GENERAL, F.images[index], VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &blit, VK_FILTER_NEAREST);
    VkImageMemoryBarrier toPresent = toDst;
    toPresent.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    toPresent.dstAccessMask = 0;
    toPresent.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    toPresent.newLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
    vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0, 0, nullptr, 0, nullptr, 1, &toPresent);
    vkEndCommandBuffer(cb);

    // Wait for the swapchain image and (GPU-side) for Minecraft's frame submission via its timeline semaphore.
    VkSemaphore waits[2] = {F.acquired[r], job.timeline};
    const uint64_t waitValues[2] = {0, job.value};
    const VkPipelineStageFlags stages[2] = {VK_PIPELINE_STAGE_TRANSFER_BIT,
                                            VK_PIPELINE_STAGE_TRANSFER_BIT | (warp ? VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT : 0u)};
    const uint64_t signalValue = 0;
    VkTimelineSemaphoreSubmitInfo tsi{VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO};
    tsi.waitSemaphoreValueCount = 2;
    tsi.pWaitSemaphoreValues = waitValues;
    tsi.signalSemaphoreValueCount = 1;
    tsi.pSignalSemaphoreValues = &signalValue;
    VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    si.pNext = &tsi;
    si.waitSemaphoreCount = 2;
    si.pWaitSemaphores = waits;
    si.pWaitDstStageMask = stages;
    si.commandBufferCount = 1;
    si.pCommandBuffers = &cb;
    si.signalSemaphoreCount = 1;
    si.pSignalSemaphores = &F.done[index];
    VkPresentIdKHR pid{VK_STRUCTURE_TYPE_PRESENT_ID_KHR};
    pid.swapchainCount = 1;
    pid.pPresentIds = &presentId;
    VkPresentInfoKHR pi{VK_STRUCTURE_TYPE_PRESENT_INFO_KHR};
    if (presentId) pi.pNext = &pid;
    pi.waitSemaphoreCount = 1;
    pi.pWaitSemaphores = &F.done[index];
    pi.swapchainCount = 1;
    pi.pSwapchains = &job.swapchain;
    pi.pImageIndices = &index;
    // F.queue is used by this thread only: no lock, so a present blocked on the compositor stalls nobody else.
    VkSetLatencyMarkerInfoNV marker{VK_STRUCTURE_TYPE_SET_LATENCY_MARKER_INFO_NV};
    marker.presentID = job.presentId;
    const bool markers = real && job.presentId && F.setLatencyMarker;
    VkResult sr = vkQueueSubmit(F.queue, 1, &si, F.fences[r]);
    if (markers) {
        marker.marker = VK_LATENCY_MARKER_OUT_OF_BAND_PRESENT_START_NV;
        F.setLatencyMarker(g_device, job.swapchain, &marker);
    }
    VkResult pr = sr == VK_SUCCESS ? vkQueuePresentKHR(F.queue, &pi) : sr;
    if (markers) {
        marker.marker = VK_LATENCY_MARKER_OUT_OF_BAND_PRESENT_END_NV;
        F.setLatencyMarker(g_device, job.swapchain, &marker);
    }
    F.submits++;
    if (sr != VK_SUCCESS) {
        F.lastError = sr;
        return VK_NULL_HANDLE;
    }
    if (pr != VK_SUCCESS) {
        F.lastError = pr;            // includes VK_SUBOPTIMAL_KHR: Minecraft recreates the swapchain next frame
        F.swapchainBroken = true;    // until then, don't keep presenting to it
    }
    if (ar == VK_SUBOPTIMAL_KHR) {
        F.lastError = VK_SUBOPTIMAL_KHR;
        F.swapchainBroken = true;
    }
    F.presented++;
    return F.fences[r];
}

void fgpThreadMain() {
    Fgp &F = g_fgp;
    auto lastPresent = std::chrono::steady_clock::now();
    for (;;) {
        FgpJob job;
        bool backlog;
        double intervalMs;
        {
            std::unique_lock<std::mutex> lock(F.m);
            F.cv.wait(lock, [] { return g_fgp.stop || !g_fgp.jobs.empty(); });
            if (F.stop && F.jobs.empty()) return;
            job = F.jobs.front();
            F.jobs.pop_front();
            backlog = !F.jobs.empty();
            intervalMs = F.intervalMs;
            F.busy = true;
        }
        VkFence last = VK_NULL_HANDLE;
        auto countGap = [&] {
            const auto now = std::chrono::steady_clock::now();
            const double gap = std::chrono::duration<double, std::milli>(now - lastPresent).count();
            lastPresent = now;
            if (!job.hasGen || gap > 200.0) return; // paused, minimised, just started
            const double off = std::abs(gap - intervalMs * 0.5);
            std::lock_guard<std::mutex> lock(F.m);
            F.gaps++;
            F.gapOffMs += off;
            if (off > intervalMs * 0.25) F.gapsOff++;
        };
        if (job.hasGen && !backlog) {
            // Pacing: the real frame goes out half a (rendered) frame interval after the generated one. Counted from
            // when the GPU has finished both: the hand-off comes right after the submit, a whole GPU frame earlier,
            // and with a GPU frame longer than half the interval both pictures went out together.
            fgpWaitGpu(job);
            const auto t0 = std::chrono::steady_clock::now();
            last = fgpPresent(job, F.gen[job.slot].image, F.gen[job.slot].w, F.gen[job.slot].h,
                              job.presentId ? job.presentId - 1 : 0, false);
            if (last) {
                countGap();
                std::this_thread::sleep_until(t0 + std::chrono::microseconds(static_cast<int64_t>(intervalMs * 500.0)));
                const std::chrono::duration<double, std::milli> done = t0 - job.queued, gap = std::chrono::steady_clock::now() - t0;
                std::lock_guard<std::mutex> lock(F.m);
                F.pairs++;
                F.gpuDoneMs += done.count();
                F.gapMs += gap.count();
            }
        } else if (job.hasGen) {
            F.skippedGen++;
        }
        VkFence realFence = fgpPresent(job, F.real[job.slot].image, F.real[job.slot].w, F.real[job.slot].h, job.presentId, true);
        if (realFence) {
            last = realFence;
            countGap();
        }
        if (last) vkWaitForFences(g_device, 1, &last, VK_TRUE, UINT64_MAX); // slot images no longer read
        {
            std::lock_guard<std::mutex> lock(F.m);
            F.slotBusy[job.slot] = false;
            F.busy = !F.jobs.empty();
        }
        F.cv.notify_all();
    }
}

void fgpStopLocked() {
    Fgp &F = g_fgp;
    if (!F.started) return;
    {
        std::lock_guard<std::mutex> lock(F.m);
        F.stop = true;
    }
    F.cv.notify_all();
    if (F.thread.joinable()) F.thread.join();
    vkQueueWaitIdle(F.queue);
    fgpDestroySwapchainState();
    for (uint32_t i = 0; i < Fgp::RING; ++i) {
        if (F.fences[i]) vkDestroyFence(g_device, F.fences[i], nullptr);
        if (F.acquired[i]) vkDestroySemaphore(g_device, F.acquired[i], nullptr);
        F.fences[i] = VK_NULL_HANDLE;
        F.acquired[i] = VK_NULL_HANDLE;
    }
    if (F.pool) vkDestroyCommandPool(g_device, F.pool, nullptr);
    F.pool = VK_NULL_HANDLE;
    for (int i = 0; i < Fgp::SLOTS; ++i) {
        destroyOwned(F.real[i]);
        destroyOwned(F.gen[i]);
        destroyOwned(F.hudless[i]);
        destroyOwned(F.depth[i]);
        destroyOwned(F.cropped[i]);
        F.warp[i] = WarpFrame{};
        F.slotBusy[i] = false;
    }
    destroyOwned(F.warpOut);
    F.warpTiming.destroy();
    F.jobs.clear();
    F.stop = false;
    F.busy = false;
    F.started = false;
    F.haveLastQueued = false;
}
} // namespace

// Minecraft's graphics queue (see safeWaitIdle).
EXPORT void dlss_set_main_queue(VkQueue queue) {
    g_mainQueue = queue;
}

// Starts the present thread on queue (family, index). Returns 1 on success.
// lowLatency: the device has VK_NV_low_latency2 enabled; the queue is then declared an out-of-band present queue.
EXPORT int dlss_fgp_start(uint32_t family, uint32_t index, int lowLatency) {
    std::lock_guard<std::mutex> callLock(g_callMutex);
    Fgp &F = g_fgp;
    if (!g_initialized) return 0;
    if (F.started) return 1;
    vkGetDeviceQueue(g_device, family, index, &F.queue);
    if (!F.queue) return fail("present queue not available", 0);
    F.family = family;
    VkCommandPoolCreateInfo pci{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    pci.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    pci.queueFamilyIndex = family;
    if (vkCreateCommandPool(g_device, &pci, nullptr, &F.pool) != VK_SUCCESS) return fail("present command pool", 0);
    VkCommandBufferAllocateInfo cai{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    cai.commandPool = F.pool;
    cai.commandBufferCount = Fgp::RING;
    vkAllocateCommandBuffers(g_device, &cai, F.cbs);
    VkFenceCreateInfo fci{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    fci.flags = VK_FENCE_CREATE_SIGNALED_BIT;
    VkSemaphoreCreateInfo sci{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    for (uint32_t i = 0; i < Fgp::RING; ++i) {
        vkCreateFence(g_device, &fci, nullptr, &F.fences[i]);
        vkCreateSemaphore(g_device, &sci, nullptr, &F.acquired[i]);
    }
    if (lowLatency) {
        auto notifyOob = reinterpret_cast<PFN_vkQueueNotifyOutOfBandNV>(vkGetDeviceProcAddr(g_device, "vkQueueNotifyOutOfBandNV"));
        F.setLatencyMarker = reinterpret_cast<PFN_vkSetLatencyMarkerNV>(vkGetDeviceProcAddr(g_device, "vkSetLatencyMarkerNV"));
        if (notifyOob) {
            VkOutOfBandQueueTypeInfoNV oob{VK_STRUCTURE_TYPE_OUT_OF_BAND_QUEUE_TYPE_INFO_NV};
            oob.queueType = VK_OUT_OF_BAND_QUEUE_TYPE_PRESENT_NV;
            notifyOob(F.queue, &oob);
        }
    }
    F.stop = false;
    F.thread = std::thread(fgpThreadMain);
    F.started = true;
    return 1;
}

EXPORT void dlss_fgp_stop() {
    std::lock_guard<std::mutex> callLock(g_callMutex);
    fgpStopLocked();
}

// Waits until all queued frames are presented (before Minecraft touches the swapchain itself).
EXPORT int dlss_fgp_drain(int timeoutMs) {
    Fgp &F = g_fgp;
    if (!F.started) return 1;
    std::unique_lock<std::mutex> lock(F.m);
    return F.cv.wait_for(lock, std::chrono::milliseconds(timeoutMs), [] { return g_fgp.jobs.empty() && !g_fgp.busy; }) ? 1 : 0;
}

// Render thread, inside Minecraft's command buffer: reserve a ring slot, copy the real frame into it and make
// sure its generated-frame image exists. Returns the slot (or -1); out[0..1] = generated image / view.
EXPORT int dlss_fgp_prepare(VkCommandBuffer cb, VkImage src, int format, int w, int h, uint64_t *out) {
    std::lock_guard<std::mutex> callLock(g_callMutex);
    Fgp &F = g_fgp;
    if (!F.started) return -1;
    const int slot = F.nextSlot;
    {
        std::unique_lock<std::mutex> lock(F.m);
        if (!F.cv.wait_for(lock, std::chrono::milliseconds(500), [slot] { return !g_fgp.slotBusy[slot]; })) return -1;
    }
    const VkFormat fmt = static_cast<VkFormat>(format);
    int c1 = ensureOwned(F.real[slot], fmt, w, h,
                         VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, VK_IMAGE_ASPECT_COLOR_BIT);
    int c2 = ensureOwned(F.gen[slot], fmt, w, h,
                         VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, VK_IMAGE_ASPECT_COLOR_BIT);
    if (c1 < 0 || c2 < 0) return fail("could not create frame ring images", -1);
    if (c1 == 1) transitionToGeneral(cb, F.real[slot].image, VK_IMAGE_ASPECT_COLOR_BIT);
    if (c2 == 1) transitionToGeneral(cb, F.gen[slot].image, VK_IMAGE_ASPECT_COLOR_BIT);
    barrierBeforeDlss(cb);
    VkImageCopy region{};
    region.srcSubresource = region.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    region.extent = {static_cast<unsigned>(w), static_cast<unsigned>(h), 1};
    vkCmdCopyImage(cb, src, VK_IMAGE_LAYOUT_GENERAL, F.real[slot].image, VK_IMAGE_LAYOUT_GENERAL, 1, &region);
    barrierAfterDlss(cb);
    {
        std::lock_guard<std::mutex> lock(F.m);
        F.slotBusy[slot] = true;
    }
    F.warp[slot].valid = false;
    F.nextSlot = (slot + 1) % Fgp::SLOTS;
    out[0] = reinterpret_cast<uint64_t>(F.gen[slot].image);
    out[1] = reinterpret_cast<uint64_t>(F.gen[slot].view);
    return slot;
}

// Render thread, after dlss_fgp_prepare (same command buffer): keep what Frame Warp needs of this frame in its slot.
// Needs this frame's dlss_fg_capture_depth and dlss_fg_capture_hudless.
// v: [0..8] world direction -> clip x, y, w (row-major) [9] yaw [10] pitch [11] previous yaw [12] previous pitch
//    [13..14] the mouse total the camera contains [15..16] degrees per count (yaw, pitch) [17] age of that input (ms)
//    [18] part of the rendered picture that is shown, per axis (below 1: it has a hidden margin)
// cropped: with a margin, the picture as shown but before the HUD (same size and format as the one dlss_fgp_prepare got)
EXPORT int dlss_fw_capture(VkCommandBuffer cb, int slot, const double *v, VkImage cropped, int croppedFormat) {
    std::lock_guard<std::mutex> callLock(g_callMutex);
    Fgp &F = g_fgp;
    if (!F.started || slot < 0 || slot >= Fgp::SLOTS) return 0;
    const OwnedImage &real = F.real[slot];
    if (!g_fgDepth.image || !g_fgHudless.image || g_fgHudless.w != real.w || g_fgHudless.h != real.h)
        return fail("Frame Warp: no matching HUD-less picture", 0);
    if (warpEnsurePipeline() != 0) return 0;
    if (F.warpOut.image && (F.warpOut.w != real.w || F.warpOut.h != real.h)) {
        // Resized: the output is shared by all slots, so the present thread has to be done with it first.
        std::unique_lock<std::mutex> lock(F.m);
        if (!F.cv.wait_for(lock, std::chrono::milliseconds(500), [] { return g_fgp.jobs.empty() && !g_fgp.busy; }))
            return fail("Frame Warp: present thread busy", 0);
    }
    const VkImageUsageFlags copyUsage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
    const int c1 = ensureOwned(F.hudless[slot], g_fgHudless.format, real.w, real.h, copyUsage, VK_IMAGE_ASPECT_COLOR_BIT);
    const int c2 = ensureOwned(F.depth[slot], g_fgDepth.format, g_fgDepth.w, g_fgDepth.h, copyUsage, VK_IMAGE_ASPECT_DEPTH_BIT);
    const int c3 = ensureOwned(F.warpOut, VK_FORMAT_R16G16B16A16_SFLOAT, real.w, real.h,
                               VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT, VK_IMAGE_ASPECT_COLOR_BIT);
    const bool wide = v[18] < 1.0;
    if (wide && !cropped) return fail("Frame Warp: no cropped picture", 0);
    const int c4 = wide ? ensureOwned(F.cropped[slot], static_cast<VkFormat>(croppedFormat), real.w, real.h, copyUsage, VK_IMAGE_ASPECT_COLOR_BIT) : 0;
    if (c1 < 0 || c2 < 0 || c3 < 0 || c4 < 0) return fail("Frame Warp: could not create its images", 0);
    if (c4 == 1) transitionToGeneral(cb, F.cropped[slot].image, VK_IMAGE_ASPECT_COLOR_BIT);
    if (c1 == 1) transitionToGeneral(cb, F.hudless[slot].image, VK_IMAGE_ASPECT_COLOR_BIT);
    if (c2 == 1) transitionToGeneral(cb, F.depth[slot].image, VK_IMAGE_ASPECT_DEPTH_BIT);
    if (c3 == 1) transitionToGeneral(cb, F.warpOut.image, VK_IMAGE_ASPECT_COLOR_BIT);
    barrierBeforeDlss(cb);
    VkImageCopy region{};
    region.srcSubresource = region.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    region.extent = {real.w, real.h, 1};
    vkCmdCopyImage(cb, g_fgHudless.image, VK_IMAGE_LAYOUT_GENERAL, F.hudless[slot].image, VK_IMAGE_LAYOUT_GENERAL, 1, &region);
    if (wide) vkCmdCopyImage(cb, cropped, VK_IMAGE_LAYOUT_GENERAL, F.cropped[slot].image, VK_IMAGE_LAYOUT_GENERAL, 1, &region);
    region.srcSubresource = region.dstSubresource = {VK_IMAGE_ASPECT_DEPTH_BIT, 0, 0, 1};
    region.extent = {g_fgDepth.w, g_fgDepth.h, 1};
    vkCmdCopyImage(cb, g_fgDepth.image, VK_IMAGE_LAYOUT_GENERAL, F.depth[slot].image, VK_IMAGE_LAYOUT_GENERAL, 1, &region);
    barrierAfterDlss(cb);
    F.warp[slot] = warpFrameFrom(v);
    return 1;
}

// out, over the presents since the last call: [0] pictures warped [1] average turn (degrees) [2] how much newer the
// mouse input was than the game's (ms, average) [3] GPU time per warp (ms, -1: none)
EXPORT void dlss_fw_stats(double *out) {
    Fgp &F = g_fgp;
    std::lock_guard<std::mutex> lock(F.m);
    const double n = F.warped ? static_cast<double>(F.warped) : 1.0;
    out[0] = static_cast<double>(F.warped);
    out[1] = F.warpDegrees / n;
    out[2] = F.warpNewerMs / n;
    const float us = F.warpTiming.take();
    out[3] = us < 0 ? -1.0 : us / 1000.0;
    F.warped = 0;
    F.warpDegrees = F.warpNewerMs = 0;
}

// Render thread, after Minecraft's submit: hand the slot to the present thread.
EXPORT int dlss_fgp_queue(int slot, uint64_t timeline, uint64_t value, int hasGen, uint64_t swapchain, int w, int h,
                          uint64_t presentId) {
    Fgp &F = g_fgp;
    if (!F.started || slot < 0) return 0;
    const auto now = std::chrono::steady_clock::now();
    {
        std::lock_guard<std::mutex> lock(F.m);
        if (F.haveLastQueued) {
            // Frame interval for pacing (EMA). One-off long frames (menus, loading hitches) are ignored so the
            // pacing doesn't stretch afterwards; a sustained change is accepted after a few frames.
            const double ms = std::chrono::duration<double, std::milli>(now - F.lastQueued).count();
            const bool outlier = ms > F.intervalMs * 2.5;
            F.outliers = outlier ? F.outliers + 1 : 0;
            if (ms > 0 && ms < 250 && (!outlier || F.outliers > 8)) F.intervalMs = F.intervalMs * 0.9 + ms * 0.1;
        }
        F.lastQueued = now;
        F.haveLastQueued = true;
        F.jobs.push_back(FgpJob{presentId, slot, reinterpret_cast<VkSemaphore>(timeline), value, hasGen != 0, F.warp[slot].valid,
                                reinterpret_cast<VkSwapchainKHR>(swapchain), static_cast<uint32_t>(w), static_cast<uint32_t>(h), now});
    }
    F.cv.notify_all();
    return 1;
}

// Called (render thread) before Minecraft recreates/destroys the swapchain, after dlss_fgp_drain: forget the
// swapchain images. A recreated swapchain can get the same handle value, so the handle alone can't detect it.
EXPORT int dlss_fgp_invalidate_swapchain() {
    Fgp &F = g_fgp;
    if (!F.started) return 1;
    std::lock_guard<std::mutex> lock(F.m);
    if (!F.jobs.empty() || F.busy) return 0; // still presenting: caller must drain first
    vkQueueWaitIdle(F.queue);                // thread is idle (waiting on F.cv), so the queue is ours here
    fgpDestroySwapchainState();
    F.swapchainBroken = false;
    return 1;
}

// Returns and clears the last present-thread VkResult error (0 = none).
EXPORT int dlss_fgp_take_error() {
    return g_fgp.lastError.exchange(0);
}

// out: [0] frames presented [1] generated frames skipped (catch-up) [2] interval (microseconds)
// Averages since the last call (microseconds): [3] the GPU finished a frame after its hand-off [4] generated -> real frame
// [5] how far the time between two pictures was from half the interval [6] per mille of them off by over half of that
EXPORT void dlss_fgp_stats(uint64_t *out) {
    out[0] = g_fgp.presented.load();
    out[1] = g_fgp.skippedGen.load();
    std::lock_guard<std::mutex> lock(g_fgp.m); // (intervalMs is updated by dlss_fgp_queue under it)
    out[2] = static_cast<uint64_t>(g_fgp.intervalMs * 1000.0);
    const double n = g_fgp.pairs ? static_cast<double>(g_fgp.pairs) : 1.0;
    out[3] = static_cast<uint64_t>(g_fgp.gpuDoneMs / n * 1000.0);
    out[4] = static_cast<uint64_t>(g_fgp.gapMs / n * 1000.0);
    g_fgp.pairs = 0;
    g_fgp.gpuDoneMs = g_fgp.gapMs = 0;
    const double g = g_fgp.gaps ? static_cast<double>(g_fgp.gaps) : 1.0;
    out[5] = static_cast<uint64_t>(g_fgp.gapOffMs / g * 1000.0);
    out[6] = static_cast<uint64_t>(static_cast<double>(g_fgp.gapsOff) / g * 1000.0);
    g_fgp.gaps = g_fgp.gapsOff = 0;
    g_fgp.gapOffMs = 0;
}

EXPORT float dlss_read_fg_gpu_time_us() {
    std::lock_guard<std::mutex> callLock(g_callMutex);
    return g_frame.fgTiming.take();
}

// Copies the last error message into buf (NUL-terminated). Returns its length.
EXPORT int dlss_last_error(char *buf, int cap) {
    if (buf && cap > 0) {
        size_t n = g_lastError.size() < static_cast<size_t>(cap - 1) ? g_lastError.size() : static_cast<size_t>(cap - 1);
        std::memcpy(buf, g_lastError.data(), n);
        buf[n] = '\0';
    }
    return static_cast<int>(g_lastError.size());
}

// Drops the DLSS feature and output image (e.g. when the shader pack is reloaded). Safe to call any time.
EXPORT int dlss_release_frame_resources() {
    return onBigStack([&]() -> int {
        if (!g_initialized) return static_cast<int>(NVSDK_NGX_Result_Success);
        releaseAllFrameResources();
        return static_cast<int>(NVSDK_NGX_Result_Success);
    });
}

EXPORT int dlss_shutdown(VkDevice device) {
    return onBigStack([&]() -> int {
        if (!g_initialized) return static_cast<int>(NVSDK_NGX_Result_Success);
        releaseAllFrameResources();
        NVSDK_NGX_Result r = NVSDK_NGX_VULKAN_Shutdown1(device);
        g_initialized = false;
        g_device = VK_NULL_HANDLE;
        return static_cast<int>(r);
    });
}
