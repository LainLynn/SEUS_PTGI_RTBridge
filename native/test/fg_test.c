#define _GNU_SOURCE
// Standalone DLSS Frame Generation check: device setup like the game will need, then FG on synthetic frames.
// Usage: fg_test <appdata dir> <snippet dir>
#include <vulkan/vulkan.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>

int dlss_configure(const char *, const char *, int);
int dlss_instance_extensions(int, char *, int, int *);
int dlss_device_extensions(VkInstance, VkPhysicalDevice, int, char *, int, int *);
int dlss_init(VkInstance, VkPhysicalDevice, VkDevice);
int dlss_query_fg_caps(int *);
int dlss_fg_evaluate(const uint64_t *, const int32_t *, const float *);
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
        for (int i = 0; i < g_extCount; i++) if (!strcmp(g_ext[i], tok)) dup = 1;
        if (!dup && g_extCount < MAX_EXT) {
            strncpy(g_extStore[g_extCount], tok, VK_MAX_EXTENSION_NAME_SIZE - 1);
            g_ext[g_extCount] = g_extStore[g_extCount];
            g_extCount++;
        }
    }
}

typedef struct { VkImage img; VkImageView view; VkDeviceMemory mem; VkFormat fmt; } Img;

static uint32_t mem_type(VkPhysicalDevice pd, uint32_t bits, VkMemoryPropertyFlags want) {
    VkPhysicalDeviceMemoryProperties mp; vkGetPhysicalDeviceMemoryProperties(pd, &mp);
    for (uint32_t i = 0; i < mp.memoryTypeCount; i++)
        if ((bits & (1u << i)) && (mp.memoryTypes[i].propertyFlags & want) == want) return i;
    return 0;
}

static Img make(VkPhysicalDevice pd, VkDevice dev, VkFormat fmt, uint32_t w, uint32_t h, VkImageUsageFlags usage, VkImageAspectFlags aspect) {
    Img o = {0}; o.fmt = fmt;
    VkImageCreateInfo ici = { VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO };
    ici.imageType = VK_IMAGE_TYPE_2D; ici.format = fmt; ici.extent = (VkExtent3D){ w, h, 1 };
    ici.mipLevels = 1; ici.arrayLayers = 1; ici.samples = VK_SAMPLE_COUNT_1_BIT; ici.tiling = VK_IMAGE_TILING_OPTIMAL; ici.usage = usage;
    vkCreateImage(dev, &ici, NULL, &o.img);
    VkMemoryRequirements req; vkGetImageMemoryRequirements(dev, o.img, &req);
    VkMemoryAllocateInfo mai = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO };
    mai.allocationSize = req.size; mai.memoryTypeIndex = mem_type(pd, req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    vkAllocateMemory(dev, &mai, NULL, &o.mem); vkBindImageMemory(dev, o.img, o.mem, 0);
    VkImageViewCreateInfo vci = { VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO };
    vci.image = o.img; vci.viewType = VK_IMAGE_VIEW_TYPE_2D; vci.format = fmt; vci.subresourceRange = (VkImageSubresourceRange){ aspect, 0, 1, 0, 1 };
    vkCreateImageView(dev, &vci, NULL, &o.view);
    return o;
}

static void to_general(VkCommandBuffer cb, Img *im, VkImageAspectFlags aspect) {
    VkImageMemoryBarrier b = { VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER };
    b.dstAccessMask = VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT;
    b.oldLayout = VK_IMAGE_LAYOUT_UNDEFINED; b.newLayout = VK_IMAGE_LAYOUT_GENERAL;
    b.srcQueueFamilyIndex = b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    b.image = im->img; b.subresourceRange = (VkImageSubresourceRange){ aspect, 0, 1, 0, 1 };
    vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 0, NULL, 0, NULL, 1, &b);
}

static void barrier(VkCommandBuffer cb) {
    VkMemoryBarrier mb = { VK_STRUCTURE_TYPE_MEMORY_BARRIER };
    mb.srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT; mb.dstAccessMask = VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT;
    vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 1, &mb, 0, NULL, 0, NULL);
}

// Simple perspective projection (row-major, post-multiplication as NGX expects: v_row * M).
static void perspective(float m[16], float fovY, float aspect, float n, float f) {
    memset(m, 0, 16 * sizeof(float));
    float t = 1.f / tanf(fovY * .5f);
    m[0] = t / aspect; m[5] = t; m[10] = f / (n - f); m[11] = -1.f; m[14] = n * f / (n - f);
}

static void identity(float m[16]) { memset(m, 0, 16 * sizeof(float)); m[0] = m[5] = m[10] = m[15] = 1.f; }

#define _GNU_SOURCE
#include <execinfo.h>
#include <signal.h>
#include <unistd.h>
#include <ucontext.h>
#include <dlfcn.h>
static void on_segv(int sig, siginfo_t *si, void *uc_) {
    ucontext_t *uc = uc_;
    uintptr_t *sp = (uintptr_t *)uc->uc_mcontext.gregs[REG_RSP];
    { Dl_info d; void *pc = (void *)uc->uc_mcontext.gregs[REG_RIP];
      if (dladdr(pc, &d) && d.dli_fname) fprintf(stderr, "SEGV at %s+0x%lx addr=%p\n", d.dli_fname, (unsigned long)((uintptr_t)pc - (uintptr_t)d.dli_fbase), si->si_addr);
      else fprintf(stderr, "SEGV at pc=%p addr=%p\n", pc, si->si_addr); }
    for (int i = 0; i < 24; i++) {
        Dl_info d; if (dladdr((void *)sp[i], &d) && d.dli_fname)
            fprintf(stderr, "  [rsp+%d] %p %s+0x%lx\n", i * 8, (void *)sp[i], d.dli_fname, (unsigned long)(sp[i] - (uintptr_t)d.dli_fbase));
    }
    _exit(128 + sig);
}

int main(int argc, char **argv) {
    { struct sigaction sa = {0}; sa.sa_sigaction = on_segv; sa.sa_flags = SA_SIGINFO; sigaction(SIGSEGV, &sa, NULL); }
    if (argc < 3) { fprintf(stderr, "usage: %s <appdata> <snippets>\n", argv[0]); return 2; }
    const uint32_t W = getenv("OUTW") ? atoi(getenv("OUTW")) : 2560, H = getenv("OUTH") ? atoi(getenv("OUTH")) : 1440;
    const uint32_t RW = W / 2, RH = H / 2;
    dlss_configure(argv[1], argv[2], 0);

    char buf[4096]; int len;
    dlss_instance_extensions(11, buf, sizeof buf, &len);
    printf("FG instance extensions: %s\n", buf[0] ? buf : "(none)");
    add_exts(buf);
    const char *dbg = "VK_EXT_debug_utils"; int hasDbg = 0;
    for (int i = 0; i < g_extCount; i++) if (!strcmp(g_ext[i], dbg)) hasDbg = 1;
    if (!hasDbg) g_ext[g_extCount++] = dbg; // Minecraft enables this; FG docs want it on Vulkan

    VkApplicationInfo app = { VK_STRUCTURE_TYPE_APPLICATION_INFO }; app.apiVersion = VK_API_VERSION_1_2;
    VkInstanceCreateInfo ici = { VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO };
    ici.pApplicationInfo = &app; ici.enabledExtensionCount = g_extCount; ici.ppEnabledExtensionNames = g_ext;
    VkInstance inst; if (vkCreateInstance(&ici, NULL, &inst)) { puts("vkCreateInstance failed"); return 1; }
    uint32_t n = 8; VkPhysicalDevice pds[8]; vkEnumeratePhysicalDevices(inst, &n, pds);
    VkPhysicalDevice pd = pds[0];
    for (uint32_t i = 0; i < n; i++) { VkPhysicalDeviceProperties p; vkGetPhysicalDeviceProperties(pds[i], &p); if (p.vendorID == 0x10DE) { pd = pds[i]; break; } }

    g_extCount = 0;
    const int feats[3] = { 1, 13, 11 };
    for (int f = 0; f < 3; f++) {
        int r = dlss_device_extensions(inst, pd, feats[f], buf, sizeof buf, &len);
        printf("device extensions for feature %d (0x%x): %s\n", feats[f], r, buf);
        add_exts(buf);
    }

    float prio = 1.f;
    VkDeviceQueueCreateInfo q = { VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO }; q.queueCount = 1; q.pQueuePriorities = &prio;
    VkPhysicalDeviceVulkan12Features f12 = { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES }; f12.bufferDeviceAddress = VK_TRUE;
    VkDeviceCreateInfo dci = { VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO };
    dci.pNext = &f12; dci.queueCreateInfoCount = 1; dci.pQueueCreateInfos = &q;
    dci.enabledExtensionCount = g_extCount; dci.ppEnabledExtensionNames = g_ext;
    VkDevice dev; VkResult vr = vkCreateDevice(pd, &dci, NULL, &dev);
    if (vr) { printf("vkCreateDevice failed: %d\n", vr); return 1; }

    printf("NGX init: 0x%x\n", dlss_init(inst, pd, dev));
    int caps[4] = {0};
    int cr = dlss_query_fg_caps(caps);
    printf("FG caps (0x%x): available=%d needsDriver=%d minDriverMajor=%d initResult=0x%x\n", cr, caps[0], caps[1], caps[2], caps[3]);
    const int fsr = getenv("FSR") != NULL; // FSR 3.1 frame interpolation instead of DLSS FG (any GPU)
    if (!caps[0] && !fsr) { dlss_shutdown(dev); return 1; }

    const VkImageUsageFlags gameUsage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT |
                                        VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    Img bb = make(pd, dev, VK_FORMAT_R8G8B8A8_UNORM, W, H, gameUsage, VK_IMAGE_ASPECT_COLOR_BIT);
    Img hud = make(pd, dev, VK_FORMAT_R8G8B8A8_UNORM, W, H, gameUsage, VK_IMAGE_ASPECT_COLOR_BIT);
    Img depth = make(pd, dev, VK_FORMAT_D32_SFLOAT, W, H, VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, VK_IMAGE_ASPECT_DEPTH_BIT);
    Img mv = make(pd, dev, VK_FORMAT_R16G16_SFLOAT, W, H, gameUsage, VK_IMAGE_ASPECT_COLOR_BIT);
    Img out = make(pd, dev, VK_FORMAT_R8G8B8A8_UNORM, W, H, gameUsage | VK_IMAGE_USAGE_STORAGE_BIT, VK_IMAGE_ASPECT_COLOR_BIT);

    VkBuffer rb; VkDeviceMemory rbm; void *rbPtr;
    VkBufferCreateInfo bci = { VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO }; bci.size = (VkDeviceSize)W * 4; bci.usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT;
    vkCreateBuffer(dev, &bci, NULL, &rb);
    VkMemoryRequirements rq; vkGetBufferMemoryRequirements(dev, rb, &rq);
    VkMemoryAllocateInfo mai = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO }; mai.allocationSize = rq.size;
    mai.memoryTypeIndex = mem_type(pd, rq.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    vkAllocateMemory(dev, &mai, NULL, &rbm); vkBindBufferMemory(dev, rb, rbm, 0); vkMapMemory(dev, rbm, 0, VK_WHOLE_SIZE, 0, &rbPtr);

    VkQueue queue; vkGetDeviceQueue(dev, 0, 0, &queue);
    VkCommandPoolCreateInfo pci = { VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO }; pci.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    VkCommandPool pool; vkCreateCommandPool(dev, &pci, NULL, &pool);
    VkCommandBufferAllocateInfo cai = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO }; cai.commandPool = pool; cai.commandBufferCount = 1;
    VkCommandBuffer cb; vkAllocateCommandBuffers(dev, &cai, &cb);

    float m[84] = {0};
    perspective(m + 0, 1.2f, (float)W / H, .05f, 1000.f);
    // clipToCameraView left as zero is invalid; for the test an identity-ish inverse is enough
    identity(m + 16); identity(m + 32); identity(m + 48);
    m[64] = m[65] = m[66] = 0.f; m[67] = 0; m[68] = 1; m[69] = 0; m[70] = 1; m[71] = 0; m[72] = 0; m[73] = 0; m[74] = 0; m[75] = -1;
    m[76] = .05f; m[77] = 1000.f; m[78] = 1.2f; m[79] = (float)W / H; m[82] = (float)RW; m[83] = (float)RH;

    // MOVE=1: a white bar moving 96 px right per frame over grey, with matching motion vectors; the generated
    // frame should show it halfway (48 px behind the real frame's bar).
    const int move = getenv("MOVE") != NULL;
    Img bar = make(pd, dev, VK_FORMAT_R8G8B8A8_UNORM, 64, H, gameUsage, VK_IMAGE_ASPECT_COLOR_BIT);
    int ok = 1;
    for (int frame = 0; frame < 6; frame++) {
        VkCommandBufferBeginInfo bi = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
        vkBeginCommandBuffer(cb, &bi);
        if (frame == 0) { to_general(cb, &bb, VK_IMAGE_ASPECT_COLOR_BIT); to_general(cb, &hud, VK_IMAGE_ASPECT_COLOR_BIT);
                          to_general(cb, &depth, VK_IMAGE_ASPECT_DEPTH_BIT); to_general(cb, &mv, VK_IMAGE_ASPECT_COLOR_BIT);
                          to_general(cb, &out, VK_IMAGE_ASPECT_COLOR_BIT); to_general(cb, &bar, VK_IMAGE_ASPECT_COLOR_BIT); }
        // Alternate a red and a blue frame; static scene (zero motion), far depth.
        VkClearColorValue col = { .float32 = { (frame % 2) ? 0.f : 1.f, 0.f, (frame % 2) ? 1.f : 0.f, 1.f } };
        VkClearColorValue zero = { .float32 = { 0, 0, 0, 0 } };
        VkClearDepthStencilValue dz = { .depth = 0.f }; // reverse-Z: 0 = far
        VkImageSubresourceRange cr1 = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 }, dr1 = { VK_IMAGE_ASPECT_DEPTH_BIT, 0, 1, 0, 1 };
        vkCmdClearColorImage(cb, bb.img, VK_IMAGE_LAYOUT_GENERAL, &col, 1, &cr1);
        vkCmdClearColorImage(cb, hud.img, VK_IMAGE_LAYOUT_GENERAL, &col, 1, &cr1);
        vkCmdClearColorImage(cb, mv.img, VK_IMAGE_LAYOUT_GENERAL, &zero, 1, &cr1);
        vkCmdClearDepthStencilImage(cb, depth.img, VK_IMAGE_LAYOUT_GENERAL, &dz, 1, &dr1);
        const int barX = (int)W / 4 + 96 * frame;
        if (move) {
            VkClearColorValue grey = { .float32 = { .2f, .2f, .2f, 1.f } }, white = { .float32 = { 1.f, 1.f, 1.f, 1.f } };
            VkClearColorValue mvv = { .float32 = { -48.f / RW, 0.f, 0.f, 0.f } }; // current -> previous, render pixels / RW
            vkCmdClearColorImage(cb, bb.img, VK_IMAGE_LAYOUT_GENERAL, &grey, 1, &cr1);
            vkCmdClearColorImage(cb, hud.img, VK_IMAGE_LAYOUT_GENERAL, &grey, 1, &cr1);
            vkCmdClearColorImage(cb, bar.img, VK_IMAGE_LAYOUT_GENERAL, &white, 1, &cr1);
            vkCmdClearColorImage(cb, mv.img, VK_IMAGE_LAYOUT_GENERAL, &mvv, 1, &cr1);
            barrier(cb);
            VkImageCopy ic = {0};
            ic.srcSubresource = ic.dstSubresource = (VkImageSubresourceLayers){ VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 };
            ic.dstOffset = (VkOffset3D){ barX, 0, 0 }; ic.extent = (VkExtent3D){ 64, H, 1 };
            vkCmdCopyImage(cb, bar.img, VK_IMAGE_LAYOUT_GENERAL, bb.img, VK_IMAGE_LAYOUT_GENERAL, 1, &ic);
            vkCmdCopyImage(cb, bar.img, VK_IMAGE_LAYOUT_GENERAL, hud.img, VK_IMAGE_LAYOUT_GENERAL, 1, &ic);
        }
        barrier(cb);

        uint64_t h[12] = { (uint64_t)cb, (uint64_t)bb.img, (uint64_t)bb.view, (uint64_t)depth.img, (uint64_t)mv.img, (uint64_t)mv.view,
                           (uint64_t)out.img, (uint64_t)out.view, (uint64_t)hud.img, (uint64_t)hud.view, 0, 0 };
        int32_t in[19] = { bb.fmt, W, H, depth.fmt, W, H, mv.fmt, W, H, out.fmt, hud.fmt, RW, RH, 0, 0, frame == 0, 1, 0, 0 };
        int r;
        if (fsr) {
            dlss_fg_capture_depth(cb, depth.img, depth.fmt, RW, RH, 0, 0);
            dlss_fg_capture_hudless(cb, hud.img, hud.fmt, W, H);
            uint64_t fh[7] = { (uint64_t)cb, (uint64_t)bb.img, (uint64_t)bb.view, (uint64_t)mv.img, (uint64_t)mv.view,
                               (uint64_t)out.img, (uint64_t)out.view };
            int32_t fi[15] = { bb.fmt, W, H, mv.fmt, W, H, RW, RH, 0, 0, frame == 0, 1, 0, 1, depth.fmt };
            r = fsr_fg_frame(fh, fi, m);
        } else if (getenv("FRAMEPATH")) {
            // In-game path: capture depth (render-size region) + HUD-less, then FG with "show" (copy over backbuffer).
            dlss_fg_capture_depth(cb, depth.img, depth.fmt, RW, RH, 0, 0);
            dlss_fg_capture_hudless(cb, hud.img, hud.fmt, W, H);
            int ext = getenv("EXTERNAL") != NULL;
            uint64_t fh[7] = { (uint64_t)cb, (uint64_t)bb.img, (uint64_t)bb.view, (uint64_t)mv.img, (uint64_t)mv.view,
                               ext ? (uint64_t)out.img : 0, ext ? (uint64_t)out.view : 0 };
            int32_t fi[15] = { bb.fmt, W, H, mv.fmt, W, H, RW, RH, 0, 0, frame == 0, 1, ext ? 0 : 1 /* show */, 1, depth.fmt };
            r = dlss_fg_frame(fh, fi, m);
        } else {
            r = dlss_fg_evaluate(h, in, m);
        }
        char err[512] = ""; if (r != 1 && r != 2) dlss_last_error(err, sizeof err);

        barrier(cb);
        VkBufferImageCopy bic = {0};
        bic.imageSubresource = (VkImageSubresourceLayers){ VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 };
        bic.imageOffset = (VkOffset3D){ move ? 0 : (int32_t)W / 2, (int32_t)H / 2, 0 }; bic.imageExtent = (VkExtent3D){ move ? W : 1, 1, 1 };
        vkCmdCopyImageToBuffer(cb, (!fsr && getenv("FRAMEPATH") && !getenv("EXTERNAL")) ? bb.img : out.img, VK_IMAGE_LAYOUT_GENERAL, rb, 1, &bic);
        vkEndCommandBuffer(cb);
        VkSubmitInfo si = { VK_STRUCTURE_TYPE_SUBMIT_INFO }; si.commandBufferCount = 1; si.pCommandBuffers = &cb;
        VkResult sr = vkQueueSubmit(queue, 1, &si, VK_NULL_HANDLE), wr = vkQueueWaitIdle(queue);
        unsigned char *px = rbPtr;
        printf("  frame %d (%s): evaluate=0x%x %s submit=%d wait=%d  generated centre pixel RGBA=%d,%d,%d,%d\n",
               frame, (frame % 2) ? "blue" : "red ", r, err, sr, wr, px[0], px[1], px[2], px[3]);
        if (move) {
            int x0 = -1, x1 = -1;
            for (uint32_t x = 0; x < W; x++) if (px[x * 4] > 128) { if (x0 < 0) x0 = x; x1 = x; }
            printf("      real bar x=%d..%d, generated bar x=%d..%d (expected ~%d..%d)\n", barX, barX + 63, x0, x1, barX - 48, barX + 15);
        }
        if ((r != 1 && r != 2) || sr || wr) ok = 0;
        vkResetCommandBuffer(cb, 0);
    }
    vkDestroyCommandPool(dev, pool, NULL);
    dlss_shutdown(dev);
    printf("fg test: %s\n", ok ? "OK" : "FAILED");
    return ok ? 0 : 1;
}
