// Standalone check: create a Vulkan device the way DLSS wants it, then init NGX through the bridge.
// Usage: standalone_test <bridge.so dir as appdata> <snippet dir>
#include <vulkan/vulkan.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <pthread.h>

int dlss_configure(const char *, const char *, int);
int dlss_instance_extensions(int, char *, int, int *);
int dlss_device_extensions(VkInstance, VkPhysicalDevice, int, char *, int, int *);
int dlss_feature_requirements(VkInstance, VkPhysicalDevice, int, int *, unsigned int *);
int dlss_init(VkInstance, VkPhysicalDevice, VkDevice);
int dlss_query_caps(int *);
int dlss_shutdown(VkDevice);

int dlss_evaluate_frame(const uint64_t *, const int32_t *, const float *);
int dlss_last_error(char *, int);
float dlss_read_gpu_time_us(void);

// Minimal image like Minecraft's: device-local, transitioned once to GENERAL.
typedef struct { VkImage img; VkImageView view; VkDeviceMemory mem; VkFormat fmt; uint32_t w, h; } TestImage;

static int make_image(VkPhysicalDevice pd, VkDevice dev, VkFormat fmt, uint32_t w, uint32_t h, VkImageUsageFlags usage,
                      VkImageAspectFlags aspect, TestImage *out) {
    VkImageCreateInfo ici = { VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO };
    ici.imageType = VK_IMAGE_TYPE_2D; ici.format = fmt; ici.extent = (VkExtent3D){ w, h, 1 };
    ici.mipLevels = 1; ici.arrayLayers = 1; ici.samples = VK_SAMPLE_COUNT_1_BIT; ici.tiling = VK_IMAGE_TILING_OPTIMAL;
    ici.usage = usage;
    if (vkCreateImage(dev, &ici, NULL, &out->img)) return 1;
    VkMemoryRequirements req; vkGetImageMemoryRequirements(dev, out->img, &req);
    VkPhysicalDeviceMemoryProperties mp; vkGetPhysicalDeviceMemoryProperties(pd, &mp);
    uint32_t type = 0;
    for (uint32_t i = 0; i < mp.memoryTypeCount; i++)
        if ((req.memoryTypeBits & (1u << i)) && (mp.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)) { type = i; break; }
    VkMemoryAllocateInfo mai = { VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO }; mai.allocationSize = req.size; mai.memoryTypeIndex = type;
    if (vkAllocateMemory(dev, &mai, NULL, &out->mem)) return 1;
    vkBindImageMemory(dev, out->img, out->mem, 0);
    VkImageViewCreateInfo vci = { VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO };
    vci.image = out->img; vci.viewType = VK_IMAGE_VIEW_TYPE_2D; vci.format = fmt;
    vci.subresourceRange = (VkImageSubresourceRange){ aspect, 0, 1, 0, 1 };
    if (vkCreateImageView(dev, &vci, NULL, &out->view)) return 1;
    out->fmt = fmt; out->w = w; out->h = h;
    return 0;
}

static void to_general(VkCommandBuffer cb, TestImage *im, VkImageAspectFlags aspect) {
    VkImageMemoryBarrier b = { VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER };
    b.dstAccessMask = VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT;
    b.oldLayout = VK_IMAGE_LAYOUT_UNDEFINED; b.newLayout = VK_IMAGE_LAYOUT_GENERAL;
    b.srcQueueFamilyIndex = b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    b.image = im->img; b.subresourceRange = (VkImageSubresourceRange){ aspect, 0, 1, 0, 1 };
    vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 0, NULL, 0, NULL, 1, &b);
}

// Mirrors the in-game layout: full-size buffers with the render image in a quadrant, DLSS 2x upscale.
static int eval_test(VkPhysicalDevice pd, VkDevice dev) {
    const uint32_t W = getenv("OUTW") ? atoi(getenv("OUTW")) : 2560, H = getenv("OUTH") ? atoi(getenv("OUTH")) : 1440, RW = W / 2, RH = H / 2;
    const VkImageUsageFlags gameUsage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT |
                                        VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    TestImage color, mv, depth, dst, mask, galb, gspec, gnorm;
    if (make_image(pd, dev, VK_FORMAT_R16G16B16A16_SFLOAT, W, H, gameUsage, VK_IMAGE_ASPECT_COLOR_BIT, &color) ||
        make_image(pd, dev, VK_FORMAT_R16G16_SFLOAT, W, H, gameUsage, VK_IMAGE_ASPECT_COLOR_BIT, &mv) ||
        make_image(pd, dev, VK_FORMAT_D32_SFLOAT, W, H, VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT,
                   VK_IMAGE_ASPECT_DEPTH_BIT, &depth) ||
        make_image(pd, dev, VK_FORMAT_R16G16B16A16_SFLOAT, W, H, gameUsage | VK_IMAGE_USAGE_STORAGE_BIT, VK_IMAGE_ASPECT_COLOR_BIT, &dst) ||
        make_image(pd, dev, VK_FORMAT_R8_UNORM, W, H, gameUsage, VK_IMAGE_ASPECT_COLOR_BIT, &mask) ||
        make_image(pd, dev, VK_FORMAT_R16G16B16A16_SFLOAT, W, H, gameUsage, VK_IMAGE_ASPECT_COLOR_BIT, &galb) ||
        make_image(pd, dev, VK_FORMAT_R16G16B16A16_SFLOAT, W, H, gameUsage, VK_IMAGE_ASPECT_COLOR_BIT, &gspec) ||
        make_image(pd, dev, VK_FORMAT_R16G16B16A16_SFLOAT, W, H, gameUsage, VK_IMAGE_ASPECT_COLOR_BIT, &gnorm)) {
        puts("image creation failed"); return 1;
    }
    VkQueue queue; vkGetDeviceQueue(dev, 0, 0, &queue);
    VkCommandPoolCreateInfo pci = { VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO }; pci.queueFamilyIndex = 0;
    pci.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    VkCommandPool pool; vkCreateCommandPool(dev, &pci, NULL, &pool);
    VkCommandBufferAllocateInfo cai = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO };
    cai.commandPool = pool; cai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY; cai.commandBufferCount = 1;
    VkCommandBuffer cb; vkAllocateCommandBuffers(dev, &cai, &cb);

    int ok = 0;
    int frames = getenv("FRAMES") ? atoi(getenv("FRAMES")) : 3;
    for (int frame = 0; frame < frames; frame++) {
        VkCommandBufferBeginInfo bi = { VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
        vkBeginCommandBuffer(cb, &bi);
        if (frame == 0) { to_general(cb, &color, VK_IMAGE_ASPECT_COLOR_BIT); to_general(cb, &mv, VK_IMAGE_ASPECT_COLOR_BIT);
                          to_general(cb, &depth, VK_IMAGE_ASPECT_DEPTH_BIT); to_general(cb, &dst, VK_IMAGE_ASPECT_COLOR_BIT); to_general(cb, &mask, VK_IMAGE_ASPECT_COLOR_BIT);
                          to_general(cb, &galb, VK_IMAGE_ASPECT_COLOR_BIT); to_general(cb, &gspec, VK_IMAGE_ASPECT_COLOR_BIT); to_general(cb, &gnorm, VK_IMAGE_ASPECT_COLOR_BIT); }
        uint64_t h[17] = { (uint64_t)cb, (uint64_t)color.img, (uint64_t)color.view, (uint64_t)depth.img,
                          (uint64_t)mv.img, (uint64_t)mv.view, (uint64_t)dst.img, (uint64_t)mask.img, (uint64_t)mask.view,
                          getenv("DIRECT") ? (uint64_t)dst.img : 0, getenv("DIRECT") ? (uint64_t)dst.view : 0,
                          (uint64_t)galb.img, (uint64_t)galb.view, (uint64_t)gspec.img, (uint64_t)gspec.view, (uint64_t)gnorm.img, (uint64_t)gnorm.view };
        int32_t in[34] = { color.fmt, W, H, depth.fmt, W, H, mv.fmt, W, H, dst.fmt, W, H, RW, RH, 0, 0, 0,
                           0 /* MaxPerf */, (1 << 0) | (1 << 1) | (1 << 3) | (1 << 6) /* HDR, MVLowRes, DepthInverted, AutoExposure */, getenv("RR") ? 0 : 11 /* preset K (SR) / default (RR) */, mask.fmt, W, H, 0 /* unused */, getenv("RR") ? 1 : 0,
                           galb.fmt, W, H, gspec.fmt, W, H, gnorm.fmt, W, H };
        float fl[4] = { 0.25f, -0.25f, (float)RW, (float)RH };
        int r = dlss_evaluate_frame(h, in, fl);
        vkEndCommandBuffer(cb);
        char err[512] = ""; if (r != 1 && r != 2) dlss_last_error(err, sizeof err);
        VkSubmitInfo si = { VK_STRUCTURE_TYPE_SUBMIT_INFO }; si.commandBufferCount = 1; si.pCommandBuffers = &cb;
        VkResult sr = vkQueueSubmit(queue, 1, &si, VK_NULL_HANDLE);
        VkResult wr = vkQueueWaitIdle(queue);
        if (frame < 3) printf("  frame %d: evaluate=0x%x %s submit=%d wait=%d\n", frame, r, err, sr, wr);
        if ((r != 1 && r != 2) || sr || wr) ok = 1;
        vkResetCommandBuffer(cb, 0);
    }
    printf("  avg DLSS block GPU time: %.1f us\n", dlss_read_gpu_time_us());
    vkDestroyCommandPool(dev, pool, NULL);
    return ok;
}

static int split(char *buf, const char **out, int max) {
    int n = 0;
    for (char *tok = strtok(buf, "\n"); tok && n < max; tok = strtok(NULL, "\n")) out[n++] = tok;
    return n;
}

static int real_main(int argc, char **argv) {
    if (argc < 3) { fprintf(stderr, "usage: %s <appdata dir> <snippet dir>\n", argv[0]); return 2; }
    dlss_configure(argv[1], argv[2], 0);

    char instBuf[4096]; int len = 0;
    int r = 0; instBuf[0] = 0;
    if (!getenv("SKIP_INST_QUERY")) r = dlss_instance_extensions(1, instBuf, sizeof instBuf, &len); /* game order: requirements first */
    printf("instance ext query: 0x%x\n%s\n", r, instBuf);
    const char *instExts[64]; int nInst = split(instBuf, instExts, 64);

    VkApplicationInfo app = { VK_STRUCTURE_TYPE_APPLICATION_INFO };
    app.apiVersion = VK_API_VERSION_1_2;
    VkInstanceCreateInfo ici = { VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO };
    ici.pApplicationInfo = &app;
    if (getenv("NO_INST_EXTS")) nInst = 0; /* reproduce Minecraft: core 1.2 only */
    ici.enabledExtensionCount = nInst; ici.ppEnabledExtensionNames = instExts;
    VkInstance inst; if (vkCreateInstance(&ici, NULL, &inst)) { puts("vkCreateInstance failed"); return 1; }

    uint32_t pdCount = 8; VkPhysicalDevice pds[8];
    vkEnumeratePhysicalDevices(inst, &pdCount, pds);
    VkPhysicalDevice pd = pds[0];
    for (uint32_t i = 0; i < pdCount; i++) {
        VkPhysicalDeviceProperties p; vkGetPhysicalDeviceProperties(pds[i], &p);
        if (p.vendorID == 0x10DE) { pd = pds[i]; printf("GPU: %s\n", p.deviceName); break; }
    }

    int bits = -1; unsigned arch = 0;
    r = dlss_feature_requirements(inst, pd, 1, &bits, &arch);
    printf("feature requirements: 0x%x supportBits=%d minArch=0x%x\n", r, bits, arch);

    char devBuf[4096];
    r = dlss_device_extensions(inst, pd, 1, devBuf, sizeof devBuf, &len);
    printf("device ext query (SR): 0x%x\n%s\n", r, devBuf);
    const char *devExts[64]; int nDev = split(devBuf, devExts, 64);

    float prio = 1.0f;
    VkDeviceQueueCreateInfo q = { VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO };
    q.queueFamilyIndex = 0; q.queueCount = 1; q.pQueuePriorities = &prio;
    VkPhysicalDeviceVulkan12Features f12 = { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES };
    f12.bufferDeviceAddress = VK_TRUE;
    VkDeviceCreateInfo dci = { VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO };
    dci.pNext = &f12;
    dci.queueCreateInfoCount = 1; dci.pQueueCreateInfos = &q;
    dci.enabledExtensionCount = nDev; dci.ppEnabledExtensionNames = devExts;
    VkDevice dev; VkResult vr = vkCreateDevice(pd, &dci, NULL, &dev);
    if (vr) { printf("vkCreateDevice failed: %d\n", vr); return 1; }

    r = dlss_init(inst, pd, dev);
    printf("NGX init: 0x%x\n", r);
    int caps[7] = {0};
    r = dlss_query_caps(caps);
    printf("caps query: 0x%x\n  SR available=%d needsDriver=%d minDriver=%d.%d initResult=0x%x\n  RR available=%d initResult=0x%x\n",
           r, caps[0], caps[1], caps[2], caps[3], caps[4], caps[5], caps[6]);
    if (getenv("EVAL") && caps[0]) {
        int er = eval_test(pd, dev);
        printf("eval test: %s\n", er == 0 ? "OK" : "FAILED");
        if (er) caps[0] = 0;
    }
    dlss_shutdown(dev);
    vkDestroyDevice(dev, NULL);
    vkDestroyInstance(inst, NULL);
    return caps[0] ? 0 : 1;
}

struct args { int argc; char **argv; int rc; };
static void *thread_main(void *p) { struct args *a = p; a->rc = real_main(a->argc, a->argv); return NULL; }

// STACK_KB=1024 reproduces the JVM main thread's stack size.
int main(int argc, char **argv) {
    struct args a = { argc, argv, 0 };
    const char *kb = getenv("STACK_KB");
    if (!kb) return real_main(argc, argv);
    pthread_attr_t attr; pthread_attr_init(&attr);
    pthread_attr_setstacksize(&attr, (size_t)atoi(kb) * 1024);
    pthread_t t; pthread_create(&t, &attr, thread_main, &a); pthread_join(t, NULL);
    return a.rc;
}
