// Frame Warp (what NVIDIA calls Reflex 2): just before a finished frame is presented, turn it to where the mouse
// points by then. NVIDIA's own runtime (nvngx_latewarp) only exists as a Windows DLL, so this is our own warp: a
// compute pass on the present thread's queue (shader: FrameWarp.java), plus a mouse reader that does not depend on
// the render thread. Included by rtbridge.cpp before the present thread.
//
// Only the view's rotation is updated: a pure rotation about the camera moves every pixel independently of its
// depth (one 3x3 matrix for the whole picture), so nothing but the picture's edge and the background behind the held
// item has to be filled in.

// ---------------------------------------------------------------------------------------------
// The mouse
// ---------------------------------------------------------------------------------------------
namespace {

// Everything the mouse has moved so far, in the device's counts. Fed by the Wayland thread below, or by the game's
// own mouse events where that is not available (then only as fresh as the game's last poll).
struct MouseTotal {
    std::mutex m;
    double x = 0.0, y = 0.0;
    std::chrono::steady_clock::time_point last{};
    uint64_t events = 0;
    // The latest events: when the device reported them (microseconds, its own clock) and the total after each.
    struct Event {
        uint64_t us;
        double x, y;
    };
    static constexpr uint64_t KEPT = 1024;
    Event ring[KEPT] = {};
    void add(double dx, double dy, uint64_t us) {
        std::lock_guard<std::mutex> lock(m);
        x += dx;
        y += dy;
        last = std::chrono::steady_clock::now();
        ring[events % KEPT] = {us, x, y};
        events++;
    }
    // Where the total will be in `aheadMs`, if the mouse keeps the speed of its last few milliseconds. (m is held)
    void predict(double aheadMs, double *out) const {
        out[0] = x;
        out[1] = y;
        if (events < 2) return;
        constexpr double WINDOW_MS = 8.0;
        const Event &newest = ring[(events - 1) % KEPT];
        const uint64_t reach = events < KEPT ? events : KEPT;
        auto back = [&](uint64_t i) { return ring[(events - 1 - i) % KEPT]; };
        auto age = [&](uint64_t i) { return static_cast<double>(newest.us - back(i).us) / 1000.0; };
        // Stopped: nothing for longer than the window, or than the usual gap between a slow mouse's reports.
        const double quiet = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - last).count();
        const double gap = age(1);
        if (quiet > (gap < 25.0 && gap * 1.5 > WINDOW_MS ? gap * 1.5 : WINDOW_MS)) return;
        uint64_t i = 1;
        while (i + 1 < reach && age(i) < WINDOW_MS - 0.5) ++i;
        double span = age(i);
        if (span > 4.0 * WINDOW_MS) { // the window reaches back over a rest: only what came after it
            if (i > 1) --i;
            span = WINDOW_MS;
        }
        if (span < 0.5) return;
        const Event &from = ring[(events - 1 - i) % KEPT];
        out[0] += (newest.x - from.x) / span * aheadMs;
        out[1] += (newest.y - from.y) / span * aheadMs;
    }
};
// How long it takes from a frame's camera to the warp of its real picture (ms, smoothed; 0: not known yet).
std::atomic<double> g_warpReachMs{0.0};
MouseTotal &g_mouse = *new MouseTotal();

#ifndef _WIN32
// Relative mouse motion straight from the compositor: our own event queue on SDL's wl_display connection, with our
// own wl_pointer and zwp_relative_pointer_v1. The compositor sends the same motion to every relative pointer of the
// focused client, and libwayland lets several threads read one connection, each dispatching its own queue.
// (libwayland-client is the copy SDL has loaded; the few declarations needed are its stable ABI.)
struct WlInterface;
struct WlMessage {
    const char *name, *signature;
    const WlInterface **types;
};
struct WlInterface {
    const char *name;
    int version, methodCount;
    const WlMessage *methods;
    int eventCount;
    const WlMessage *events;
};

struct WaylandMouse {
    void *lib = nullptr;
    void *display = nullptr, *queue = nullptr;
    void *registry = nullptr, *seat = nullptr, *pointer = nullptr, *manager = nullptr, *relative = nullptr;
    int wake[2] = {-1, -1};
    std::thread thread;
    bool running = false;

    void *(*createQueue)(void *) = nullptr;
    void (*destroyQueue)(void *) = nullptr;
    void *(*createWrapper)(void *) = nullptr;
    void (*destroyWrapper)(void *) = nullptr;
    void (*setQueue)(void *, void *) = nullptr;
    void *(*construct)(void *, uint32_t, const WlInterface *, ...) = nullptr;
    void *(*constructVersioned)(void *, uint32_t, const WlInterface *, uint32_t, ...) = nullptr;
    void (*marshal)(void *, uint32_t, ...) = nullptr;
    int (*addListener)(void *, void (**)(void), void *) = nullptr;
    void (*destroyProxy)(void *) = nullptr;
    int (*roundtrip)(void *, void *) = nullptr;
    int (*prepareRead)(void *, void *) = nullptr;
    void (*cancelRead)(void *) = nullptr;
    int (*readEvents)(void *) = nullptr;
    int (*dispatchPending)(void *, void *) = nullptr;
    int (*flush)(void *) = nullptr;
    int (*getFd)(void *) = nullptr;
    const WlInterface *registryIface = nullptr, *seatIface = nullptr, *pointerIface = nullptr;
};
WaylandMouse &g_wl = *new WaylandMouse();

extern const WlInterface g_relativePointerIface;
const WlInterface *g_noTypes[8] = {};
const WlInterface *g_getRelativeTypes[2] = {&g_relativePointerIface, nullptr /* wl_pointer, set at start */};
const WlMessage g_managerMethods[2] = {{"destroy", "", g_noTypes}, {"get_relative_pointer", "no", g_getRelativeTypes}};
const WlInterface g_managerIface = {"zwp_relative_pointer_manager_v1", 1, 2, g_managerMethods, 0, nullptr};
const WlMessage g_relativeMethods[1] = {{"destroy", "", g_noTypes}};
const WlMessage g_relativeEvents[1] = {{"relative_motion", "uuffff", g_noTypes}};
const WlInterface g_relativePointerIface = {"zwp_relative_pointer_v1", 1, 1, g_relativeMethods, 1, g_relativeEvents};

void wlIgnore() {}
void wlGlobal(void *, void *registry, uint32_t name, const char *iface, uint32_t) {
    WaylandMouse &W = g_wl;
    if (!W.seat && !std::strcmp(iface, "wl_seat"))
        W.seat = W.constructVersioned(registry, 0 /* bind */, W.seatIface, 1, name, W.seatIface->name, 1u, nullptr);
    else if (!W.manager && !std::strcmp(iface, g_managerIface.name))
        W.manager = W.constructVersioned(registry, 0, &g_managerIface, 1, name, g_managerIface.name, 1u, nullptr);
}
void wlGlobalRemove(void *, void *, uint32_t) {}
// wl_fixed_t: 24.8. The unaccelerated motion, as SDL reports it in relative mode.
void wlRelativeMotion(void *, void *, uint32_t usHigh, uint32_t usLow, int32_t, int32_t, int32_t dx, int32_t dy) {
    g_mouse.add(dx / 256.0, dy / 256.0, (static_cast<uint64_t>(usHigh) << 32) | usLow);
}
using WlFn = void (*)(void);
WlFn g_registryListener[2] = {reinterpret_cast<WlFn>(wlGlobal), reinterpret_cast<WlFn>(wlGlobalRemove)};
WlFn g_relativeListener[1] = {reinterpret_cast<WlFn>(wlRelativeMotion)};

void wlThreadMain() {
    WaylandMouse &W = g_wl;
    pollfd fds[2] = {{W.getFd(W.display), POLLIN, 0}, {W.wake[0], POLLIN, 0}};
    for (;;) {
        while (W.prepareRead(W.display, W.queue) != 0)
            if (W.dispatchPending(W.display, W.queue) < 0) return;
        W.flush(W.display);
        const int n = poll(fds, 2, -1);
        const bool stop = fds[1].revents != 0 || (n < 0 && errno != EINTR);
        if (stop || n <= 0 || !(fds[0].revents & POLLIN)) {
            W.cancelRead(W.display);
            if (stop || (fds[0].revents & (POLLERR | POLLHUP))) return; // (the connection died: the game is going down)
            continue;
        }
        if (W.readEvents(W.display) < 0) return;
        if (W.dispatchPending(W.display, W.queue) < 0) return;
    }
}

void wlRelease() {
    WaylandMouse &W = g_wl;
    if (W.relative) { W.marshal(W.relative, 0 /* destroy */); W.destroyProxy(W.relative); }
    if (W.manager) { W.marshal(W.manager, 0 /* destroy */); W.destroyProxy(W.manager); }
    if (W.pointer) W.destroyProxy(W.pointer);
    if (W.seat) W.destroyProxy(W.seat);
    if (W.registry) W.destroyProxy(W.registry);
    if (W.queue) { W.flush(W.display); W.destroyQueue(W.queue); }
    for (int &fd : W.wake) { if (fd >= 0) close(fd); fd = -1; }
    W.relative = W.manager = W.pointer = W.seat = W.registry = W.queue = W.display = nullptr;
}

bool wlStart(void *display) {
    WaylandMouse &W = g_wl;
    if (W.running) return true;
    if (!W.lib) W.lib = dlopen("libwayland-client.so.0", RTLD_NOW | RTLD_LOCAL);
    if (!W.lib) return false;
    bool ok = true;
    auto sym = [&](auto &fn, const char *name) {
        fn = reinterpret_cast<std::decay_t<decltype(fn)>>(dlsym(W.lib, name));
        if (!fn) ok = false;
    };
    sym(W.createQueue, "wl_display_create_queue");
    sym(W.destroyQueue, "wl_event_queue_destroy");
    sym(W.createWrapper, "wl_proxy_create_wrapper");
    sym(W.destroyWrapper, "wl_proxy_wrapper_destroy");
    sym(W.setQueue, "wl_proxy_set_queue");
    sym(W.construct, "wl_proxy_marshal_constructor");
    sym(W.constructVersioned, "wl_proxy_marshal_constructor_versioned");
    sym(W.marshal, "wl_proxy_marshal");
    sym(W.addListener, "wl_proxy_add_listener");
    sym(W.destroyProxy, "wl_proxy_destroy");
    sym(W.roundtrip, "wl_display_roundtrip_queue");
    sym(W.prepareRead, "wl_display_prepare_read_queue");
    sym(W.cancelRead, "wl_display_cancel_read");
    sym(W.readEvents, "wl_display_read_events");
    sym(W.dispatchPending, "wl_display_dispatch_queue_pending");
    sym(W.flush, "wl_display_flush");
    sym(W.getFd, "wl_display_get_fd");
    sym(W.registryIface, "wl_registry_interface");
    sym(W.seatIface, "wl_seat_interface");
    sym(W.pointerIface, "wl_pointer_interface");
    if (!ok) return false;
    g_getRelativeTypes[1] = W.pointerIface;

    W.display = display;
    W.queue = W.createQueue(display);
    void *wrapper = W.queue ? W.createWrapper(display) : nullptr;
    if (!wrapper) { wlRelease(); return false; }
    W.setQueue(wrapper, W.queue); // everything created from here on delivers to our queue
    W.registry = W.construct(wrapper, 1 /* get_registry */, W.registryIface, nullptr);
    W.destroyWrapper(wrapper);
    if (W.registry) W.addListener(W.registry, g_registryListener, nullptr);
    if (!W.registry || W.roundtrip(display, W.queue) < 0 || !W.seat || !W.manager) { wlRelease(); return false; }
    // (No listeners on the seat and the pointer: libwayland drops events nobody listens to.)
    W.pointer = W.construct(W.seat, 0 /* get_pointer */, W.pointerIface, nullptr);
    if (W.pointer) W.relative = W.construct(W.manager, 1 /* get_relative_pointer */, &g_relativePointerIface, nullptr, W.pointer);
    if (!W.relative || pipe2(W.wake, O_CLOEXEC) != 0) { wlRelease(); return false; }
    W.addListener(W.relative, g_relativeListener, nullptr);
    if (W.roundtrip(display, W.queue) < 0) { wlRelease(); return false; }
    W.thread = std::thread(wlThreadMain);
    W.running = true;
    return true;
}

void wlStop() {
    WaylandMouse &W = g_wl;
    if (!W.running) return;
    const char c = 1;
    if (write(W.wake[1], &c, 1) != 1) return; // (cannot happen on a fresh pipe; joining would hang)
    W.thread.join();
    W.running = false;
    wlRelease();
}
#endif

} // namespace

// Starts the late mouse reader. waylandDisplay: SDL's wl_display (0 elsewhere). Returns 1 if it runs; otherwise the
// game's own mouse events must be passed to dlss_fw_mouse_add.
EXPORT int dlss_fw_mouse_start(void *waylandDisplay) {
#ifndef _WIN32
    if (waylandDisplay && wlStart(waylandDisplay)) return 1;
#else
    (void) waylandDisplay;
#endif
    return 0;
}

// Must be called before the window (and with it the Wayland connection) goes away.
EXPORT void dlss_fw_mouse_stop() {
#ifndef _WIN32
    wlStop();
#endif
}

EXPORT void dlss_fw_mouse_add(double dx, double dy) {
    g_mouse.add(dx, dy, static_cast<uint64_t>(std::chrono::duration_cast<std::chrono::microseconds>(
                                    std::chrono::steady_clock::now().time_since_epoch()).count()));
}

// out: [0..1] the total expected in `aheadMs` (0: the total now)
EXPORT void dlss_fw_mouse_predict(double aheadMs, double *out) {
    std::lock_guard<std::mutex> lock(g_mouse.m);
    g_mouse.predict(aheadMs, out);
}

// out: [0] total x [1] total y [2] milliseconds since the last motion [3] g_warpReachMs
EXPORT void dlss_fw_mouse_total(double *out) {
    std::lock_guard<std::mutex> lock(g_mouse.m);
    out[0] = g_mouse.x;
    out[1] = g_mouse.y;
    out[2] = g_mouse.events
        ? std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - g_mouse.last).count() : 1e9;
    out[3] = g_warpReachMs.load();
}

// ---------------------------------------------------------------------------------------------
// The warp
// ---------------------------------------------------------------------------------------------
namespace {

struct Mat3 {
    double m[3][3]; // row, column
};

Mat3 mul(const Mat3 &a, const Mat3 &b) {
    Mat3 r{};
    for (int i = 0; i < 3; ++i)
        for (int j = 0; j < 3; ++j)
            for (int k = 0; k < 3; ++k) r.m[i][j] += a.m[i][k] * b.m[k][j];
    return r;
}

Mat3 transpose(const Mat3 &a) {
    Mat3 r;
    for (int i = 0; i < 3; ++i)
        for (int j = 0; j < 3; ++j) r.m[i][j] = a.m[j][i];
    return r;
}

bool invert(const Mat3 &a, Mat3 &out) {
    const auto &m = a.m;
    auto cof = [&](int r0, int r1, int c0, int c1) { return m[r0][c0] * m[r1][c1] - m[r0][c1] * m[r1][c0]; };
    const double det = m[0][0] * cof(1, 2, 1, 2) - m[0][1] * cof(1, 2, 0, 2) + m[0][2] * cof(1, 2, 0, 1);
    if (!(std::fabs(det) > 1e-12)) return false; // (also NaN)
    const double k = 1.0 / det;
    out.m[0][0] = cof(1, 2, 1, 2) * k;  out.m[0][1] = -cof(0, 2, 1, 2) * k; out.m[0][2] = cof(0, 1, 1, 2) * k;
    out.m[1][0] = -cof(1, 2, 0, 2) * k; out.m[1][1] = cof(0, 2, 0, 2) * k;  out.m[1][2] = -cof(0, 1, 0, 2) * k;
    out.m[2][0] = cof(1, 2, 0, 1) * k;  out.m[2][1] = -cof(0, 2, 0, 1) * k; out.m[2][2] = cof(0, 1, 0, 1) * k;
    return true;
}

// Minecraft's camera, view to world: rotationYXZ(pi - yaw, -pitch, 0).
Mat3 cameraRotation(double yawDeg, double pitchDeg) {
    const double rad = 3.14159265358979323846 / 180.0;
    const double a = 3.14159265358979323846 - yawDeg * rad, b = -pitchDeg * rad;
    const double ca = std::cos(a), sa = std::sin(a), cb = std::cos(b), sb = std::sin(b);
    return {{{ca, sa * sb, sa * cb}, {0.0, cb, -sb}, {-sa, ca * sb, ca * cb}}};
}

// How a frame was rendered (dlss_fw_capture's values).
struct WarpFrame {
    bool valid = false;
    Mat3 clip{};                    // world direction -> clip x, y, w (projection x view bob x camera rotation)
    double yaw = 0, pitch = 0;      // degrees, Minecraft's
    double prevYaw = 0, prevPitch = 0; // the frame before (for the generated frame, half way between the two)
    double mouseX = 0, mouseY = 0;  // the mouse total this camera already contains
    double degX = 0, degY = 0;      // degrees per count
    double shown = 1;               // part of the rendered picture that is shown (per axis)
    std::chrono::steady_clock::time_point sampled{};
};

struct WarpPush {
    float real[12];  // output NDC -> the real frame's NDC: three columns of a mat3 (std430: vec4 each)
    float gen[12];   // the same for the generated frame
    int32_t size[2];
    int32_t depthSize[2];
    int32_t isGen;
    float handDepth; // raw (reversed) depth above this is the held item
    float shown;
    float pad;
};
static_assert(sizeof(WarpPush) == 128, "matches the shader's push constants");

constexpr double WARP_MAX_DEGREES = 25.0;  // a faster turn than this per frame is followed only this far
constexpr double WARP_MIN_DEGREES = 0.002; // below this (a few hundredths of a pixel) the picture is left as it is

// The matrices to turn `f` (or its generated frame) to where the mouse total (x, y) points. False: nothing to do.
bool warpTarget(const WarpFrame &f, double x, double y, bool gen, WarpPush &push, double *degrees) {
    auto limit = [](double v) { return v > WARP_MAX_DEGREES ? WARP_MAX_DEGREES : v < -WARP_MAX_DEGREES ? -WARP_MAX_DEGREES : v; };
    const double yaw = f.yaw + limit((x - f.mouseX) * f.degX);
    double pitch = f.pitch + limit((y - f.mouseY) * f.degY);
    pitch = pitch > 90.0 ? 90.0 : pitch < -90.0 ? -90.0 : pitch;
    const double srcYaw = gen ? f.yaw - 0.5 * std::remainder(f.yaw - f.prevYaw, 360.0) : f.yaw;
    const double srcPitch = gen ? 0.5 * (f.pitch + f.prevPitch) : f.pitch;
    const double angle = std::hypot(yaw - srcYaw, pitch - srcPitch);
    if (degrees) *degrees = angle;
    // (with a hidden margin even a still picture goes through the warp: it crops it and adds the HUD)
    if (!(angle >= WARP_MIN_DEGREES) && !(f.shown < 1.0)) return false;
    Mat3 inv;
    if (!invert(f.clip, inv)) return false;
    // With A = f.clip, R = the frame's camera, T = the target camera, S = the picture's own camera (all view -> world):
    // output NDC -> direction in the target view -> the picture's NDC = A R S^T T R^T A^-1.
    const Mat3 r = cameraRotation(f.yaw, f.pitch), t = cameraRotation(yaw, pitch), s = cameraRotation(srcYaw, srcPitch);
    const Mat3 back = mul(mul(t, transpose(r)), inv);
    const Mat3 toReal = mul(f.clip, back), toGen = mul(mul(mul(f.clip, r), transpose(s)), back);
    push = WarpPush{};
    for (int c = 0; c < 3; ++c)
        for (int i = 0; i < 3; ++i) {
            push.real[c * 4 + i] = static_cast<float>(toReal.m[i][c]);
            push.gen[c * 4 + i] = static_cast<float>(toGen.m[i][c]);
        }
    push.isGen = gen ? 1 : 0;
    push.shown = static_cast<float>(f.shown);
    push.handDepth = 0.42f; // Iris squeezes the hand's reversed depth into 0.4375 .. 0.5625; the world stays below 0.42 beyond 0.12 blocks
    return true;
}

WarpFrame warpFrameFrom(const double *v) {
    WarpFrame f;
    for (int i = 0; i < 9; ++i) f.clip.m[i / 3][i % 3] = v[i];
    f.yaw = v[9];
    f.pitch = v[10];
    f.prevYaw = v[11];
    f.prevPitch = v[12];
    f.mouseX = v[13];
    f.mouseY = v[14];
    f.degX = v[15];
    f.degY = v[16];
    f.sampled = std::chrono::steady_clock::now() -
                std::chrono::duration_cast<std::chrono::steady_clock::duration>(std::chrono::duration<double, std::milli>(v[17]));
    f.shown = v[18];
    f.valid = true;
    return f;
}

struct WarpPipeline {
    std::vector<uint32_t> spirv;
    VkShaderModule module = VK_NULL_HANDLE;
    VkDescriptorSetLayout setLayout = VK_NULL_HANDLE;
    VkPipelineLayout layout = VK_NULL_HANDLE;
    VkPipeline pipeline = VK_NULL_HANDLE;
    VkSampler linear = VK_NULL_HANDLE, nearest = VK_NULL_HANDLE;
    PFN_vkCmdPushDescriptorSetKHR pushDescriptors = nullptr;
};
WarpPipeline g_warp;

void warpDestroyPipeline() {
    WarpPipeline &P = g_warp;
    if (P.pipeline) vkDestroyPipeline(g_device, P.pipeline, nullptr);
    if (P.layout) vkDestroyPipelineLayout(g_device, P.layout, nullptr);
    if (P.setLayout) vkDestroyDescriptorSetLayout(g_device, P.setLayout, nullptr);
    if (P.module) vkDestroyShaderModule(g_device, P.module, nullptr);
    if (P.linear) vkDestroySampler(g_device, P.linear, nullptr);
    if (P.nearest) vkDestroySampler(g_device, P.nearest, nullptr);
    std::vector<uint32_t> spirv = std::move(P.spirv);
    P = WarpPipeline{};
    P.spirv = std::move(spirv);
}

int warpEnsurePipeline() {
    WarpPipeline &P = g_warp;
    if (P.pipeline) return 0;
    if (P.spirv.empty()) return fail("Frame Warp: no shader");
    P.pushDescriptors = reinterpret_cast<PFN_vkCmdPushDescriptorSetKHR>(vkGetDeviceProcAddr(g_device, "vkCmdPushDescriptorSetKHR"));
    if (!P.pushDescriptors) return fail("Frame Warp: VK_KHR_push_descriptor is not enabled");
    VkShaderModuleCreateInfo mci{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO};
    mci.codeSize = P.spirv.size() * 4;
    mci.pCode = P.spirv.data();
    VkDescriptorSetLayoutBinding b[6] = {};
    for (uint32_t i = 0; i < 6; ++i) {
        b[i].binding = i;
        b[i].descriptorCount = 1;
        b[i].descriptorType = i == 4 ? VK_DESCRIPTOR_TYPE_STORAGE_IMAGE : VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        b[i].stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
    }
    VkDescriptorSetLayoutCreateInfo dci{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO};
    dci.flags = VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR;
    dci.bindingCount = 6;
    dci.pBindings = b;
    VkSamplerCreateInfo sci{VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO};
    sci.addressModeU = sci.addressModeV = sci.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    bool ok = vkCreateShaderModule(g_device, &mci, nullptr, &P.module) == VK_SUCCESS &&
              vkCreateDescriptorSetLayout(g_device, &dci, nullptr, &P.setLayout) == VK_SUCCESS &&
              vkCreateSampler(g_device, &sci, nullptr, &P.nearest) == VK_SUCCESS;
    sci.magFilter = sci.minFilter = VK_FILTER_LINEAR;
    ok = ok && vkCreateSampler(g_device, &sci, nullptr, &P.linear) == VK_SUCCESS;
    if (ok) {
        VkPushConstantRange range{VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(WarpPush)};
        VkPipelineLayoutCreateInfo lci{VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
        lci.setLayoutCount = 1;
        lci.pSetLayouts = &P.setLayout;
        lci.pushConstantRangeCount = 1;
        lci.pPushConstantRanges = &range;
        ok = vkCreatePipelineLayout(g_device, &lci, nullptr, &P.layout) == VK_SUCCESS;
    }
    if (ok) {
        VkComputePipelineCreateInfo cci{VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO};
        cci.stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
        cci.stage.stage = VK_SHADER_STAGE_COMPUTE_BIT;
        cci.stage.module = P.module;
        cci.stage.pName = "main";
        cci.layout = P.layout;
        ok = vkCreateComputePipelines(g_device, VK_NULL_HANDLE, 1, &cci, nullptr, &P.pipeline) == VK_SUCCESS;
    }
    if (!ok) {
        warpDestroyPipeline();
        return fail("Frame Warp: could not create the pipeline");
    }
    return 0;
}

// Records the warp into `out`, ready to be copied from. All images in GENERAL.
void warpRecord(VkCommandBuffer cb, VkImageView hudless, VkImageView real, VkImageView gen, VkImageView depth, VkImageView out, VkImageView cropped,
                WarpPush push, unsigned w, unsigned h, unsigned depthW, unsigned depthH) {
    const WarpPipeline &P = g_warp;
    push.size[0] = static_cast<int32_t>(w);
    push.size[1] = static_cast<int32_t>(h);
    push.depthSize[0] = static_cast<int32_t>(depthW);
    push.depthSize[1] = static_cast<int32_t>(depthH);
    // (The output may still be read by the previous present's copy on this queue.)
    VkMemoryBarrier mb{VK_STRUCTURE_TYPE_MEMORY_BARRIER};
    mb.srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT;
    mb.dstAccessMask = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT;
    vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, 1, &mb, 0, nullptr, 0, nullptr);
    const VkDescriptorImageInfo info[6] = {{P.linear, hudless, VK_IMAGE_LAYOUT_GENERAL}, {P.linear, real, VK_IMAGE_LAYOUT_GENERAL},
                                           {P.linear, gen, VK_IMAGE_LAYOUT_GENERAL}, {P.nearest, depth, VK_IMAGE_LAYOUT_GENERAL},
                                           {VK_NULL_HANDLE, out, VK_IMAGE_LAYOUT_GENERAL}, {P.linear, cropped, VK_IMAGE_LAYOUT_GENERAL}};
    VkWriteDescriptorSet writes[6] = {};
    for (uint32_t i = 0; i < 6; ++i) {
        writes[i].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
        writes[i].dstBinding = i;
        writes[i].descriptorCount = 1;
        writes[i].descriptorType = i == 4 ? VK_DESCRIPTOR_TYPE_STORAGE_IMAGE : VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        writes[i].pImageInfo = &info[i];
    }
    vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, P.pipeline);
    P.pushDescriptors(cb, VK_PIPELINE_BIND_POINT_COMPUTE, P.layout, 0, 6, writes);
    vkCmdPushConstants(cb, P.layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(push), &push);
    vkCmdDispatch(cb, (w + 7) / 8, (h + 7) / 8, 1);
    mb.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
    mb.dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
    vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 1, &mb, 0, nullptr, 0, nullptr);
}

} // namespace

// The warp shader (compiled by Java). Call once, before the first dlss_fw_capture.
EXPORT int dlss_fw_shader(const void *spirv, int bytes) {
    std::lock_guard<std::mutex> callLock(g_callMutex);
    g_warp.spirv.assign(static_cast<const uint32_t *>(spirv), static_cast<const uint32_t *>(spirv) + bytes / 4);
    return 1;
}

// Offline check (test/WarpTest.java): the push constants for a frame (the values of dlss_fw_capture) and mouse total.
EXPORT int dlss_fw_test_push(const double *frame, double x, double y, int gen, void *out) {
    WarpPush push{};
    if (!warpTarget(warpFrameFrom(frame), x, y, gen != 0, push, nullptr)) return 0;
    std::memcpy(out, &push, sizeof(push));
    return 1;
}
