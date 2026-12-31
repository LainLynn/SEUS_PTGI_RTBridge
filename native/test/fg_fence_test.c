#define _GNU_SOURCE
// Frame Generation picture check: strafing past a see-through fence (repeating pattern) in front of sky and a wall, with
// correct depth, motion vectors and camera matrices. Compares the generated frame with the true in-between frame.
// The default run (no VX/VY) fails when the motion vectors do not reach the algorithm (wrong scale, sign, layout).
// Usage: run_fg_fence_test.sh; environment: FSR=1, OUTW/OUTH, VX/VY (blocks per frame), DIST, PITCH, HASH=1 (random bars),
// DUMP=<prefix> (writes <prefix>_gen.ppm and _truth.ppm)
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <vulkan/vulkan.h>

int dlss_configure(const char *, const char *, int);
int dlss_instance_extensions(int, char *, int, int *);
int dlss_device_extensions(VkInstance, VkPhysicalDevice, int, char *, int, int *);
int dlss_init(VkInstance, VkPhysicalDevice, VkDevice);
int dlss_query_fg_caps(int *);
int dlss_last_error(char *, int);
int dlss_fg_capture_depth(VkCommandBuffer, VkImage, int, int, int, int, int);
int dlss_fg_capture_hudless(VkCommandBuffer, VkImage, int, int, int);
int dlss_fg_frame(const uint64_t *, const int32_t *, const float *);
int dlss_shutdown(VkDevice);
int fsr_fg_frame(const uint64_t *, const int32_t *, const float *);

#define MAX_EXT 64
static const char *g_ext[MAX_EXT];
static int g_extCount = 0;
static char g_extStore[MAX_EXT][VK_MAX_EXTENSION_NAME_SIZE];

static void add_exts(char *buf) {
    for (char *tok = strtok(buf, "\n"); tok; tok = strtok(NULL, "\n")) {
        int dup = 0;
        for (int i = 0; i < g_extCount; i++)
            if (!strcmp(g_ext[i], tok))
                dup = 1;
        if (!dup && g_extCount < MAX_EXT) {
            strncpy(g_extStore[g_extCount], tok, VK_MAX_EXTENSION_NAME_SIZE - 1);
            g_ext[g_extCount] = g_extStore[g_extCount];
            g_extCount++;
        }
    }
}

typedef struct {
    VkImage img;
    VkImageView view;
    VkDeviceMemory mem;
    VkFormat fmt;
} Img;

static uint32_t mem_type(VkPhysicalDevice pd, uint32_t bits, VkMemoryPropertyFlags want) {
    VkPhysicalDeviceMemoryProperties mp;
    vkGetPhysicalDeviceMemoryProperties(pd, &mp);
    for (uint32_t i = 0; i < mp.memoryTypeCount; i++)
        if ((bits & (1u << i)) && (mp.memoryTypes[i].propertyFlags & want) == want)
            return i;
    return 0;
}

static Img make(VkPhysicalDevice pd, VkDevice dev, VkFormat fmt, uint32_t w, uint32_t h, VkImageUsageFlags usage,
                VkImageAspectFlags aspect) {
    Img o = {0};
    o.fmt = fmt;
    VkImageCreateInfo ici = {VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    ici.imageType = VK_IMAGE_TYPE_2D;
    ici.format = fmt;
    ici.extent = (VkExtent3D){w, h, 1};
    ici.mipLevels = 1;
    ici.arrayLayers = 1;
    ici.samples = VK_SAMPLE_COUNT_1_BIT;
    ici.tiling = VK_IMAGE_TILING_OPTIMAL;
    ici.usage = usage;
    vkCreateImage(dev, &ici, NULL, &o.img);
    VkMemoryRequirements req;
    vkGetImageMemoryRequirements(dev, o.img, &req);
    VkMemoryAllocateInfo mai = {VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    mai.allocationSize = req.size;
    mai.memoryTypeIndex = mem_type(pd, req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    vkAllocateMemory(dev, &mai, NULL, &o.mem);
    vkBindImageMemory(dev, o.img, o.mem, 0);
    VkImageViewCreateInfo vci = {VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
    vci.image = o.img;
    vci.viewType = VK_IMAGE_VIEW_TYPE_2D;
    vci.format = fmt;
    vci.subresourceRange = (VkImageSubresourceRange){aspect, 0, 1, 0, 1};
    vkCreateImageView(dev, &vci, NULL, &o.view);
    return o;
}

static void to_general(VkCommandBuffer cb, Img *im, VkImageAspectFlags aspect) {
    VkImageMemoryBarrier b = {VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
    b.dstAccessMask = VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT;
    b.oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    b.newLayout = VK_IMAGE_LAYOUT_GENERAL;
    b.srcQueueFamilyIndex = b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    b.image = im->img;
    b.subresourceRange = (VkImageSubresourceRange){aspect, 0, 1, 0, 1};
    vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 0, NULL, 0, NULL, 1, &b);
}

static void barrier(VkCommandBuffer cb) {
    VkMemoryBarrier mb = {VK_STRUCTURE_TYPE_MEMORY_BARRIER};
    mb.srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT;
    mb.dstAccessMask = VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT;
    vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 1, &mb, 0, NULL, 0, NULL);
}

#define _GNU_SOURCE
#include <dlfcn.h>
#include <execinfo.h>
#include <signal.h>
#include <ucontext.h>
#include <unistd.h>
static void on_segv(int sig, siginfo_t *si, void *uc_) {
    ucontext_t *uc = uc_;
    uintptr_t *sp = (uintptr_t *)uc->uc_mcontext.gregs[REG_RSP];
    {
        Dl_info d;
        void *pc = (void *)uc->uc_mcontext.gregs[REG_RIP];
        if (dladdr(pc, &d) && d.dli_fname)
            fprintf(stderr, "SEGV at %s+0x%lx addr=%p\n", d.dli_fname, (unsigned long)((uintptr_t)pc - (uintptr_t)d.dli_fbase),
                    si->si_addr);
        else
            fprintf(stderr, "SEGV at pc=%p addr=%p\n", pc, si->si_addr);
    }
    for (int i = 0; i < 24; i++) {
        Dl_info d;
        if (dladdr((void *)sp[i], &d) && d.dli_fname)
            fprintf(stderr, "  [rsp+%d] %p %s+0x%lx\n", i * 8, (void *)sp[i], d.dli_fname,
                    (unsigned long)(sp[i] - (uintptr_t)d.dli_fbase));
    }
    _exit(128 + sig);
}

typedef struct {
    double m[16];
} M; // column-major like JOML
static M mul(M a, M b) {
    M r;
    for (int c = 0; c < 4; c++)
        for (int i = 0; i < 4; i++) {
            double s = 0;
            for (int k = 0; k < 4; k++)
                s += a.m[k * 4 + i] * b.m[c * 4 + k];
            r.m[c * 4 + i] = s;
        }
    return r;
}
static M ident(void) {
    M r = {{1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1}};
    return r;
}
static M inv(M a) {
    double x[4][8];
    for (int i = 0; i < 4; i++)
        for (int j = 0; j < 4; j++) {
            x[i][j] = a.m[j * 4 + i];
            x[i][j + 4] = i == j;
        }
    for (int c = 0; c < 4; c++) {
        int p = c;
        for (int i = c; i < 4; i++)
            if (fabs(x[i][c]) > fabs(x[p][c]))
                p = i;
        for (int j = 0; j < 8; j++) {
            double t = x[c][j];
            x[c][j] = x[p][j];
            x[p][j] = t;
        }
        double d = x[c][c];
        for (int j = 0; j < 8; j++)
            x[c][j] /= d;
        for (int i = 0; i < 4; i++)
            if (i != c) {
                double f = x[i][c];
                for (int j = 0; j < 8; j++)
                    x[i][j] -= f * x[c][j];
            }
    }
    M r;
    for (int i = 0; i < 4; i++)
        for (int j = 0; j < 4; j++)
            r.m[j * 4 + i] = x[i][j + 4];
    return r;
}
static void put(float *o, M a) {
    for (int i = 0; i < 16; i++)
        o[i] = (float)a.m[i];
}
static float halton(int i, int b) {
    float f = 1, r = 0;
    while (i > 0) {
        f /= b;
        r += f * (i % b);
        i /= b;
    }
    return r;
}
static int HASH;
static double pitch, TX, TY, FENCE;
// scene: ray from cam (x,y,0), NDC (nx,ny up) -> colour (linear) and forward distance (1e9 = sky)
static double fr(double a) { return a - floor(a); }
static double scene(double cx, double cy, double nx, double ny, float *c) {
    double dx = nx * TX, dy = ny * TY, dz = -1, cp = cos(pitch), sp = sin(pitch);
    double wx = dx, wy = dy * cp - dz * sp * 1.0, wz = dy * sp + dz * cp; // tilt up
    if (wz < -1e-6) {
        double t = FENCE / -wz, x = cx + wx * t, y = cy + wy * t;
        if (y > 3 && y < 5) {
            double u = fr(x * 4 + (fr(y * 2) < .5 ? 0 : .5)), v = fr(y * 2);
            if (u < .38 || v < .16) {
                double s = .35 + .5 * (u < .2);
                if (HASH) {
                    double h = fr(sin(floor(x * 4 + (fr(y * 2) < .5 ? 0 : .5)) * 12.9898 + floor(y * 2) * 78.233) * 43758.5453);
                    s = .05 + .9 * h;
                }
                c[0] = c[1] = c[2] = s;
                return t;
            }
        }
        t = 30 / -wz;
        x = cx + wx * t;
        y = cy + wy * t;
        if (x > 0 && y < 14) {
            double b = (HASH ? .4 * fr(sin(floor(x * 2) * 7.13 + floor(y * 2) * 13.7) * 4375.85) : 0) + .35 +
                       .2 * ((fr(x) < .08) || (fr(y) < .08) ? -1 : 0) + .05 * sin(floor(x) * 7 + floor(y) * 13);
            c[0] = b;
            c[1] = b * .9;
            c[2] = b * .6;
            return t;
        }
    }
    c[0] = .12;
    c[1] = .25;
    c[2] = .5 + .1 * ny;
    return 1e9;
}
static uint16_t half(float f) {
    union {
        float f;
        uint32_t u;
    } v = {f};
    int e = ((v.u >> 23) & 255) - 112;
    if (e <= 0)
        return 0;
    return (uint16_t)(((v.u >> 16) & 0x8000) | (e << 10) | ((v.u >> 13) & 1023));
}
static float unhalf(uint16_t h) {
    int e = (h >> 10) & 31;
    if (!e)
        return 0;
    return ldexpf(1.f + (h & 1023) / 1024.f, e - 15) * ((h & 0x8000) ? -1 : 1);
}
static uint16_t halfs(float f) {
    uint16_t h = half(fabsf(f));
    return f < 0 ? h | 0x8000 : h;
}
static float pq(float l) {
    float y = powf(l * 200.f / 10000.f, .1593017578f);
    return powf((.8359375f + 18.8515625f * y) / (1 + 18.6875f * y), 78.84375f);
}
int main(int argc, char **argv) {
    {
        struct sigaction sa = {0};
        sa.sa_sigaction = on_segv;
        sa.sa_flags = SA_SIGINFO;
        sigaction(SIGSEGV, &sa, NULL);
    }
    if (argc < 3) {
        fprintf(stderr, "usage: %s <appdata> <snippets>\n", argv[0]);
        return 2;
    }
    const uint32_t W = getenv("OUTW") ? atoi(getenv("OUTW")) : 2560, H = getenv("OUTH") ? atoi(getenv("OUTH")) : 1440;
    const uint32_t RW = W / 2, RH = H / 2;
    dlss_configure(argv[1], argv[2], 0);

    char buf[4096];
    int len;
    dlss_instance_extensions(11, buf, sizeof buf, &len);
    printf("FG instance extensions: %s\n", buf[0] ? buf : "(none)");
    add_exts(buf);
    const char *dbg = "VK_EXT_debug_utils";
    int hasDbg = 0;
    for (int i = 0; i < g_extCount; i++)
        if (!strcmp(g_ext[i], dbg))
            hasDbg = 1;
    if (!hasDbg)
        g_ext[g_extCount++] = dbg; // Minecraft enables this; FG docs want it on Vulkan

    VkApplicationInfo app = {VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app.apiVersion = VK_API_VERSION_1_2;
    VkInstanceCreateInfo ici = {VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    ici.pApplicationInfo = &app;
    ici.enabledExtensionCount = g_extCount;
    ici.ppEnabledExtensionNames = g_ext;
    VkInstance inst;
    if (vkCreateInstance(&ici, NULL, &inst)) {
        puts("vkCreateInstance failed");
        return 1;
    }
    uint32_t n = 8;
    VkPhysicalDevice pds[8];
    vkEnumeratePhysicalDevices(inst, &n, pds);
    VkPhysicalDevice pd = pds[0];
    for (uint32_t i = 0; i < n; i++) {
        VkPhysicalDeviceProperties p;
        vkGetPhysicalDeviceProperties(pds[i], &p);
        if (p.vendorID == 0x10DE) {
            pd = pds[i];
            break;
        }
    }

    g_extCount = 0;
    const int feats[3] = {1, 13, 11};
    for (int f = 0; f < 3; f++) {
        int r = dlss_device_extensions(inst, pd, feats[f], buf, sizeof buf, &len);
        printf("device extensions for feature %d (0x%x): %s\n", feats[f], r, buf);
        add_exts(buf);
    }

    float prio = 1.f;
    VkDeviceQueueCreateInfo q = {VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
    q.queueCount = 1;
    q.pQueuePriorities = &prio;
    VkPhysicalDeviceVulkan12Features f12 = {VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES};
    f12.bufferDeviceAddress = VK_TRUE;
    VkDeviceCreateInfo dci = {VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
    dci.pNext = &f12;
    dci.queueCreateInfoCount = 1;
    dci.pQueueCreateInfos = &q;
    dci.enabledExtensionCount = g_extCount;
    dci.ppEnabledExtensionNames = g_ext;
    VkDevice dev;
    VkResult vr = vkCreateDevice(pd, &dci, NULL, &dev);
    if (vr) {
        printf("vkCreateDevice failed: %d\n", vr);
        return 1;
    }

    printf("NGX init: 0x%x\n", dlss_init(inst, pd, dev));
    int caps[4] = {0};
    int cr = dlss_query_fg_caps(caps);
    printf("FG caps (0x%x): available=%d needsDriver=%d minDriverMajor=%d initResult=0x%x\n", cr, caps[0], caps[1], caps[2],
           caps[3]);
    const int fsr = getenv("FSR") != NULL; // FSR 3.1 frame interpolation instead of DLSS FG (any GPU)
    if (!caps[0] && !fsr) {
        dlss_shutdown(dev);
        return 1;
    }

    const VkImageUsageFlags gu = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT |
                                 VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    VkFormat CF = VK_FORMAT_R16G16B16A16_SFLOAT;
    Img bb = make(pd, dev, CF, W, H, gu, VK_IMAGE_ASPECT_COLOR_BIT), hud = make(pd, dev, CF, W, H, gu, VK_IMAGE_ASPECT_COLOR_BIT),
        out = make(pd, dev, CF, W, H, gu | VK_IMAGE_USAGE_STORAGE_BIT, VK_IMAGE_ASPECT_COLOR_BIT);
    Img depth = make(pd, dev, VK_FORMAT_D32_SFLOAT, W, H,
                     VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT |
                         VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
                     VK_IMAGE_ASPECT_DEPTH_BIT);
    Img mv = make(pd, dev, VK_FORMAT_R16G16_SFLOAT, W, H, gu, VK_IMAGE_ASPECT_COLOR_BIT);
    VkBuffer B[4];
    uint8_t *P[4];
    size_t sz[4] = {(size_t)W * H * 8, (size_t)RW * RH * 4, (size_t)RW * RH * 4, (size_t)W * H * 8};
    for (int i = 0; i < 4; i++) {
        VkBufferCreateInfo b = {VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
        b.size = sz[i];
        b.usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
        vkCreateBuffer(dev, &b, 0, &B[i]);
        VkMemoryRequirements q2;
        vkGetBufferMemoryRequirements(dev, B[i], &q2);
        VkMemoryAllocateInfo a = {VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
        a.allocationSize = q2.size;
        a.memoryTypeIndex = mem_type(pd, q2.memoryTypeBits,
                                     VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT |
                                         VK_MEMORY_PROPERTY_HOST_CACHED_BIT);
        VkDeviceMemory dm;
        vkAllocateMemory(dev, &a, 0, &dm);
        vkBindBufferMemory(dev, B[i], dm, 0);
        vkMapMemory(dev, dm, 0, VK_WHOLE_SIZE, 0, (void **)&P[i]);
    }
    VkQueue queue;
    vkGetDeviceQueue(dev, 0, 0, &queue);
    VkCommandPoolCreateInfo pci = {VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    pci.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    VkCommandPool pool;
    vkCreateCommandPool(dev, &pci, 0, &pool);
    VkCommandBufferAllocateInfo cai = {VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    cai.commandPool = pool;
    cai.commandBufferCount = 1;
    VkCommandBuffer cb;
    vkAllocateCommandBuffers(dev, &cai, &cb);
    HASH = getenv("HASH") != 0;
    pitch = getenv("PITCH") ? atof(getenv("PITCH")) : .35;
    FENCE = getenv("DIST") ? atof(getenv("DIST")) : 10;
    double vx = getenv("VX") ? atof(getenv("VX")) : .1, vy = getenv("VY") ? atof(getenv("VY")) : 0;
    double fov = 1.22;
    TY = tan(fov / 2);
    TX = TY * W / H;
    double zn = .05, zf = 2048;
    M Pm;
    memset(&Pm, 0, sizeof Pm);
    Pm.m[0] = 1 / TX;
    Pm.m[5] = 1 / TY;
    Pm.m[10] = -(zf + zn) / (zf - zn);
    Pm.m[11] = -1;
    Pm.m[14] = -2 * zf * zn / (zf - zn);
    double cp = cos(pitch), sp = sin(pitch);
    M Vm = ident();
    Vm.m[5] = cp;
    Vm.m[6] = sp;
    Vm.m[9] = -sp;
    Vm.m[10] = cp; // world->view
    // check: view of the world forward ray (0,sp,-cp) must be (0,0,-1)
    {
        double y = Vm.m[5] * sp + Vm.m[9] * -cp, z = Vm.m[6] * sp + Vm.m[10] * -cp;
        if (fabs(y) > 1e-9 || fabs(z + 1) > 1e-9) {
            Vm.m[6] = -sp;
            Vm.m[9] = sp;
        }
    }
    M VP = mul(Pm, Vm), iVP = inv(VP), D = ident();
    D.m[5] = -1;
    D.m[10] = -.5;
    D.m[14] = .5;
    M iD = inv(D);
    double errF = 0, errB = 0, errC = 0, errW = 0;
    long nF = 0, nW = 0;
    int ok = 1;
    const int N = 10;
    int hdrfmt = !getenv("SDRENC");
    static float *prev;
    prev = calloc((size_t)W * H * 3, 4);
    float *cur = malloc((size_t)W * H * 12), *mid = malloc((size_t)W * H * 12);
    uint8_t *reg = malloc((size_t)W * H);
    for (int f = 0; f < N; f++) {
        double cx = f * vx, cy = 1.6 + f * vy;
#pragma omp parallel for schedule(dynamic, 8)
        for (int y = 0; y < (int)H; y++)
            for (int x = 0; x < (int)W; x++) {
                float a[3] = {0}, b[3] = {0}, c[3];
                double dn = 1e9;
                for (int s = 0; s < 9; s++) {
                    double nx = (x + (s % 3 + .5) / 3) / W * 2 - 1, ny = (y + (s / 3 + .5) / 3) / H * 2 - 1;
                    double d = scene(cx, cy, nx, ny, c);
                    if (d < dn)
                        dn = d;
                    for (int k = 0; k < 3; k++)
                        a[k] += c[k] / 9;
                    if (f >= 4) {
                        d = scene(cx - vx / 2, cy - vy / 2, nx, ny, c);
                        if (d < dn)
                            dn = d;
                        for (int k = 0; k < 3; k++)
                            b[k] += c[k] / 9;
                    }
                }
                size_t i = (size_t)y * W + x;
                reg[i] = dn < FENCE * 3 && dn < 25 ? 1 : dn < 1e8 ? 2 : 0;
                for (int k = 0; k < 3; k++) {
                    cur[i * 3 + k] = hdrfmt ? pq(a[k]) : powf(a[k], 1 / 2.2f);
                    mid[i * 3 + k] = hdrfmt ? pq(b[k]) : powf(b[k], 1 / 2.2f);
                    ((uint16_t *)P[0])[i * 4 + k] = half(cur[i * 3 + k]);
                }
                ((uint16_t *)P[0])[i * 4 + 3] = half(1);
            }
        double jx = (halton(f % 32 + 1, 2) * 2 - 1) * .5, jy = (halton(f % 32 + 1, 3) * 2 - 1) * .5;
        M T = ident();
        T.m[12] = vx;
        T.m[13] = vy;
        M c2p = mul(mul(VP, T), iVP);
#pragma omp parallel for
        for (int y = 0; y < (int)RH; y++)
            for (int x = 0; x < (int)RW; x++) {
                float c[3];
                double d = scene(cx, cy, (x + .5 - jx) / RW * 2 - 1, (y + .5 - jy) / RH * 2 - 1, c);
                size_t i = (size_t)y * RW + x;
                // forward distance: t is along the ray with view z = -1, so t is the view depth itself
                double zv = -d, zc = Pm.m[10] * zv + Pm.m[14], w = -zv, z = zc / w;
                double raw = d > 1e8 ? 0 : (1 - z) / 2;
                ((float *)P[1])[i] = (float)raw;
                if (d > 1e8)
                    z = 1;
                double n[4] = {(x + .5) / RW * 2 - 1, (y + .5) / RH * 2 - 1, z, 1}, p[4];
                for (int r = 0; r < 4; r++)
                    p[r] = c2p.m[r] * n[0] + c2p.m[4 + r] * n[1] + c2p.m[8 + r] * n[2] + c2p.m[12 + r] * n[3];
                double px = n[0] - p[0] / p[3], py = n[1] - p[1] / p[3];
                ((uint16_t *)P[2])[i * 2] = halfs(-px * .5);
                ((uint16_t *)P[2])[i * 2 + 1] = halfs(-py * .5);
            }
        VkCommandBufferBeginInfo bi = {VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
        vkBeginCommandBuffer(cb, &bi);
        if (!f) {
            to_general(cb, &bb, 1);
            to_general(cb, &hud, 1);
            to_general(cb, &out, 1);
            to_general(cb, &mv, 1);
            to_general(cb, &depth, VK_IMAGE_ASPECT_DEPTH_BIT);
        }
        VkBufferImageCopy r = {0};
        r.imageSubresource = (VkImageSubresourceLayers){1, 0, 0, 1};
        r.imageExtent = (VkExtent3D){W, H, 1};
        vkCmdCopyBufferToImage(cb, B[0], bb.img, VK_IMAGE_LAYOUT_GENERAL, 1, &r);
        vkCmdCopyBufferToImage(cb, B[0], hud.img, VK_IMAGE_LAYOUT_GENERAL, 1, &r);
        r.imageExtent = (VkExtent3D){RW, RH, 1};
        vkCmdCopyBufferToImage(cb, B[2], mv.img, VK_IMAGE_LAYOUT_GENERAL, 1, &r);
        r.imageSubresource.aspectMask = VK_IMAGE_ASPECT_DEPTH_BIT;
        vkCmdCopyBufferToImage(cb, B[1], depth.img, VK_IMAGE_LAYOUT_GENERAL, 1, &r);
        barrier(cb);
        float m[84] = {0};
        M v2c = mul(D, Pm);
        put(m, v2c);
        put(m + 16, inv(v2c));
        M c = f ? mul(mul(D, c2p), iD) : ident();
        put(m + 32, c);
        put(m + 48, inv(c));
        m[64] = cx;
        m[65] = cy;
        M iV = inv(Vm);
        for (int k = 0; k < 3; k++) {
            m[67 + k] = iV.m[4 + k];
            m[70 + k] = iV.m[k];
            m[73 + k] = -iV.m[8 + k];
        }
        m[76] = zn;
        m[77] = zf;
        m[78] = fov;
        m[79] = (float)W / H;
        m[80] = jx;
        m[81] = jy;
        m[82] = RW;
        m[83] = RH;
        dlss_fg_capture_depth(cb, depth.img, depth.fmt, RW, RH, 0, 0);
        dlss_fg_capture_hudless(cb, hud.img, hud.fmt, W, H);
        uint64_t h[7] = {(uint64_t)cb,      (uint64_t)bb.img,  (uint64_t)bb.view, (uint64_t)mv.img,
                         (uint64_t)mv.view, (uint64_t)out.img, (uint64_t)out.view};
        int32_t in[15] = {CF, W, H, mv.fmt, W, H, RW, RH, 0, 0, f == 0, 1, 0, 1, 0};
        int e = fsr ? fsr_fg_frame(h, in, m) : dlss_fg_frame(h, in, m);
        if (e != 1 && e != 2) {
            char er[512];
            dlss_last_error(er, 512);
            printf("ERR %x %s\n", e, er);
            ok = 0;
        }
        barrier(cb);
        r.imageSubresource.aspectMask = 1;
        r.imageExtent = (VkExtent3D){W, H, 1};
        vkCmdCopyImageToBuffer(cb, out.img, VK_IMAGE_LAYOUT_GENERAL, B[3], 1, &r);
        barrier(cb);
        vkEndCommandBuffer(cb);
        VkSubmitInfo si = {VK_STRUCTURE_TYPE_SUBMIT_INFO};
        si.commandBufferCount = 1;
        si.pCommandBuffers = &cb;
        if (vkQueueSubmit(queue, 1, &si, 0) || vkQueueWaitIdle(queue)) {
            puts("submit failed");
            ok = 0;
            break;
        }
        uint16_t *o = (uint16_t *)P[3];
        if (f >= 4)
            for (size_t i = 0; i < (size_t)W * H; i++) {
                double a = 0, b = 0, c = 0;
                for (int k = 0; k < 3; k++) {
                    a += fabs(unhalf(o[i * 4 + k]) - mid[i * 3 + k]);
                    b += fabs((cur[i * 3 + k] + prev[i * 3 + k]) / 2 - mid[i * 3 + k]);
                    c += fabs(cur[i * 3 + k] - mid[i * 3 + k]);
                }
                if (reg[i] == 1) {
                    errF += a;
                    errB += b;
                    errC += c;
                    nF++;
                } else {
                    errW += a;
                    nW++;
                }
            }
        if (f == N - 1 && getenv("DUMP")) {
            char nm[256];
            for (int q = 0; q < 2; q++) {
                snprintf(nm, 256, "%s_%s.ppm", getenv("DUMP"), q ? "truth" : "gen");
                FILE *fp = fopen(nm, "wb");
                int X0 = W / 2 - 300, Y0 = H * 0.30, ww = 600, hh = 420;
                fprintf(fp, "P6 %d %d 255\n", ww, hh);
                for (int y = hh - 1; y >= 0; y--)
                    for (int x = 0; x < ww; x++) {
                        size_t i = (size_t)(Y0 + y) * W + X0 + x;
                        for (int k = 0; k < 3; k++) {
                            float v = q ? mid[i * 3 + k] : unhalf(o[i * 4 + k]);
                            v = v * 1.6f;
                            fputc(v > 1 ? 255 : v < 0 ? 0 : (int)(v * 255), fp);
                        }
                    }
                fclose(fp);
            }
        }
        memcpy(prev, cur, (size_t)W * H * 12);
        vkResetCommandBuffer(cb, 0);
    }
    printf("RESULT fence %.2f  (blend %.2f, repeat %.2f)  rest %.3f  fence px %ld\n", 1000 * errF / nF / 3, 1000 * errB / nF / 3,
           1000 * errC / nF / 3, 1000 * errW / nW / 3, nF / (N - 4));
    if (!getenv("VX") && !getenv("VY") && errF > errB * .15) {
        puts("generated fence is far from the true frame: motion vectors not used?");
        ok = 0;
    }
    vkDestroyCommandPool(dev, pool, NULL);
    dlss_shutdown(dev);
    printf("fg fence test: %s\n", ok ? "OK" : "FAILED");
    return ok ? 0 : 1;
}
