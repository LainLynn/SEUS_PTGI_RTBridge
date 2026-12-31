package dev.rtbridge;

import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.nio.file.Path;

import static java.lang.foreign.ValueLayout.*;
import static org.lwjgl.vulkan.KHRPushDescriptor.*;
import static org.lwjgl.vulkan.VK12.*;

/**
 * Offline check of Frame Warp on the GPU (test/run_warp_test.sh): a synthetic world drawn at one camera angle, warped
 * by the mod's shader with the native code's matrices, against the same world drawn at the angle the mouse asks for.
 * The cameras are built with JOML the way Minecraft does, not with the native code's own maths.
 */
public final class WarpTest {
    static final int W = 1280, H = 360, DW = W / 2, DH = H / 2;
    static VkDevice dev;
    static VkPhysicalDevice pd;
    static VkCommandBuffer cb;
    static VkQueue queue;
    static long buffer, bufferMem;
    static ByteBuffer map;
    static int bad;

    record Img(long image, long view) {}

    static void ck(int r) { if (r != 0) throw new IllegalStateException("vk " + r); }

    static Matrix4f clip(double yaw, double pitch) {
        Quaternionf q = new Quaternionf().rotationYXZ((float) (Math.PI - Math.toRadians(yaw)), (float) -Math.toRadians(pitch), 0f);
        return new Matrix4f().perspective((float) Math.toRadians(80), W / (float) H, 0.05f, 1000f)
                .translate(0.03f, -0.05f, 0f).rotateZ(0.01f).rotateX(0.02f) // view bob
                .mul(new Matrix4f().rotation(q.conjugate()));
    }

    static float[] sky(Vector3f d) {
        double a = Math.atan2(d.x, d.z), e = Math.asin(d.y);
        return new float[]{(float) (0.5 + 0.4 * Math.sin(a * 23)), (float) (0.5 + 0.4 * Math.sin(e * 31 + 1)),
                (float) (0.5 + 0.2 * Math.sin(a * 70) + 0.2 * Math.cos(e * 60))};
    }

    /** The world seen by m (row 0 = NDC y -1, as Minecraft stores its images). Only directions: like an infinitely far world. */
    static float[][] draw(Matrix4f m) {
        org.joml.Matrix3d a = new org.joml.Matrix3d(m.m00(), m.m01(), m.m03(), m.m10(), m.m11(), m.m13(), m.m20(), m.m21(), m.m23()).invert();
        float[][] out = new float[W * H][];
        for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) {
            org.joml.Vector3d d = a.transform(new org.joml.Vector3d((x + .5) / W * 2 - 1, (y + .5) / H * 2 - 1, 1)).normalize();
            out[y * W + x] = sky(new Vector3f((float) d.x, (float) d.y, (float) d.z));
        }
        return out;
    }

    /** m with a hidden margin around it. */
    static Matrix4f wide(Matrix4f m, double k) { return new Matrix4f().scaling((float) k, (float) k, 1f).mul(m); }

    /** The hand as it lies in the wide picture. */
    static boolean inWideHand(double x, double y, int w, int h, double k) {
        return inHand((int) Math.floor(((x + .5) / w - .5) / k * W + W / 2.0), (int) Math.floor(((y + .5) / h - .5) / k * H + H / 2.0));
    }

    static float[][] wideHand(float[][] src, double k) {
        float[][] o = src.clone();
        for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) if (inWideHand(x, y, W, H, k)) o[y * W + x] = new float[]{1.5f, 0, 0};
        return o;
    }

    static boolean inHand(int x, int y) { return x >= 900 && x < 1050 && y < 120; }
    static boolean inHud(int x, int y) { return x >= 500 && x < 780 && y >= 10 && y < 40 || Math.abs(x - 640) < 2 && Math.abs(y - 180) < 8; }

    static float[][] overlay(float[][] src, boolean hud) {
        float[][] o = src.clone();
        for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) {
            if (inHand(x, y)) o[y * W + x] = new float[]{1.5f, 0, 0};
            if (hud && inHud(x, y)) o[y * W + x] = new float[]{0, 0, 1.5f};
        }
        return o;
    }

    static int memType(int bits, int want) {
        try (MemoryStack s = MemoryStack.stackPush()) {
            VkPhysicalDeviceMemoryProperties mp = VkPhysicalDeviceMemoryProperties.calloc(s);
            vkGetPhysicalDeviceMemoryProperties(pd, mp);
            for (int i = 0; i < mp.memoryTypeCount(); i++)
                if ((bits & 1 << i) != 0 && (mp.memoryTypes(i).propertyFlags() & want) == want) return i;
        }
        throw new IllegalStateException();
    }

    static Img image(int format, int w, int h, int usage, int aspect) {
        try (MemoryStack s = MemoryStack.stackPush()) {
            LongBuffer o = s.mallocLong(1);
            ck(vkCreateImage(dev, VkImageCreateInfo.calloc(s).sType$Default().imageType(VK_IMAGE_TYPE_2D).format(format)
                    .extent(e -> e.set(w, h, 1)).mipLevels(1).arrayLayers(1).samples(1).usage(usage), null, o));
            long im = o.get(0);
            VkMemoryRequirements r = VkMemoryRequirements.calloc(s);
            vkGetImageMemoryRequirements(dev, im, r);
            ck(vkAllocateMemory(dev, VkMemoryAllocateInfo.calloc(s).sType$Default().allocationSize(r.size())
                    .memoryTypeIndex(memType(r.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)), null, o));
            ck(vkBindImageMemory(dev, im, o.get(0), 0));
            ck(vkCreateImageView(dev, VkImageViewCreateInfo.calloc(s).sType$Default().image(im).viewType(VK_IMAGE_VIEW_TYPE_2D).format(format)
                    .subresourceRange(x -> x.aspectMask(aspect).levelCount(1).layerCount(1)), null, o));
            begin();
            VkImageMemoryBarrier.Buffer b = VkImageMemoryBarrier.calloc(1, s).sType$Default().dstAccessMask(VK_ACCESS_MEMORY_WRITE_BIT)
                    .newLayout(VK_IMAGE_LAYOUT_GENERAL).image(im).subresourceRange(x -> x.aspectMask(aspect).levelCount(1).layerCount(1));
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, null, null, b);
            end();
            return new Img(im, o.get(0));
        }
    }

    static void begin() {
        try (MemoryStack s = MemoryStack.stackPush()) {
            ck(vkBeginCommandBuffer(cb, VkCommandBufferBeginInfo.calloc(s).sType$Default().flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)));
        }
    }

    static void end() {
        try (MemoryStack s = MemoryStack.stackPush()) {
            ck(vkEndCommandBuffer(cb));
            ck(vkQueueSubmit(queue, VkSubmitInfo.calloc(s).sType$Default().pCommandBuffers(s.pointers(cb)), 0));
            ck(vkQueueWaitIdle(queue));
        }
    }

    static void copy(Img im, int w, int h, int aspect, boolean up) {
        try (MemoryStack s = MemoryStack.stackPush()) {
            VkBufferImageCopy.Buffer c = VkBufferImageCopy.calloc(1, s).imageSubresource(x -> x.aspectMask(aspect).layerCount(1)).imageExtent(e -> e.set(w, h, 1));
            begin();
            if (up) vkCmdCopyBufferToImage(cb, buffer, im.image, VK_IMAGE_LAYOUT_GENERAL, c);
            else vkCmdCopyImageToBuffer(cb, im.image, VK_IMAGE_LAYOUT_GENERAL, buffer, c);
            end();
        }
    }

    static void upload(Img im, float[][] px) {
        for (int i = 0; i < px.length; i++) for (int c = 0; c < 4; c++) map.putFloat(i * 16 + c * 4, c < 3 ? px[i][c] : 1);
        copy(im, W, H, VK_IMAGE_ASPECT_COLOR_BIT, true);
    }

    public static void main(String[] args) throws Throwable {
        Linker linker = Linker.nativeLinker();
        SymbolLookup lib = SymbolLookup.libraryLookup(Path.of(args[0]), Arena.global());
        MethodHandle pushFn = linker.downcallHandle(lib.find("dlss_fw_test_push").orElseThrow(),
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_INT, ADDRESS));
        mouseThread(linker, lib);
        prediction(linker, lib);

        MemoryStack s = MemoryStack.create(1 << 20).push();
        PointerBuffer pp = s.mallocPointer(1);
        ck(vkCreateInstance(VkInstanceCreateInfo.calloc(s).sType$Default().ppEnabledLayerNames(s.pointers(s.UTF8("VK_LAYER_KHRONOS_validation")))
                .pApplicationInfo(VkApplicationInfo.calloc(s).sType$Default().apiVersion(VK_API_VERSION_1_2)), null, pp));
        VkInstance inst = new VkInstance(pp.get(0), VkInstanceCreateInfo.calloc(s).pApplicationInfo(VkApplicationInfo.calloc(s).apiVersion(VK_API_VERSION_1_2)));
        var n = s.ints(1);
        vkEnumeratePhysicalDevices(inst, n, pp);
        pd = new VkPhysicalDevice(pp.get(0), inst);
        VkDeviceCreateInfo dci = VkDeviceCreateInfo.calloc(s).sType$Default().ppEnabledExtensionNames(s.pointers(s.UTF8(VK_KHR_PUSH_DESCRIPTOR_EXTENSION_NAME)))
                .pQueueCreateInfos(VkDeviceQueueCreateInfo.calloc(1, s).sType$Default().pQueuePriorities(s.floats(1)));
        ck(vkCreateDevice(pd, dci, null, pp));
        dev = new VkDevice(pp.get(0), pd, dci, VK_API_VERSION_1_2);
        vkGetDeviceQueue(dev, 0, 0, pp);
        queue = new VkQueue(pp.get(0), dev);
        LongBuffer o = s.mallocLong(1);
        ck(vkCreateCommandPool(dev, VkCommandPoolCreateInfo.calloc(s).sType$Default().flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT), null, o));
        ck(vkAllocateCommandBuffers(dev, VkCommandBufferAllocateInfo.calloc(s).sType$Default().commandPool(o.get(0)).commandBufferCount(1), pp));
        cb = new VkCommandBuffer(pp.get(0), dev);
        ck(vkCreateBuffer(dev, VkBufferCreateInfo.calloc(s).sType$Default().size(W * H * 16L).usage(3), null, o));
        buffer = o.get(0);
        VkMemoryRequirements r = VkMemoryRequirements.calloc(s);
        vkGetBufferMemoryRequirements(dev, buffer, r);
        ck(vkAllocateMemory(dev, VkMemoryAllocateInfo.calloc(s).sType$Default().allocationSize(r.size()).memoryTypeIndex(memType(r.memoryTypeBits(), 2 | 4 | 8)), null, o));
        ck(vkBindBufferMemory(dev, buffer, o.get(0), 0));
        ck(vkMapMemory(dev, o.get(0), 0, VK_WHOLE_SIZE, 0, pp));
        map = MemoryUtil.memByteBuffer(pp.get(0), W * H * 16);

        int in = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, F32 = VK_FORMAT_R32G32B32A32_SFLOAT;
        Img hudless = image(F32, W, H, in, 1), real = image(F32, W, H, in, 1), gen = image(F32, W, H, in, 1), cropped = image(F32, W, H, in, 1);
        Img depth = image(VK_FORMAT_D32_SFLOAT, DW, DH, in, 2);
        Img half = image(VK_FORMAT_R16G16B16A16_SFLOAT, W, H, VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT, 1);

        // pipeline (layout as in native/frame_warp.inc)
        VkDescriptorSetLayoutBinding.Buffer b = VkDescriptorSetLayoutBinding.calloc(6, s);
        for (int i = 0; i < 6; i++) b.get(i).binding(i).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT)
                .descriptorType(i == 4 ? VK_DESCRIPTOR_TYPE_STORAGE_IMAGE : VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
        ck(vkCreateDescriptorSetLayout(dev, VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().flags(VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR).pBindings(b), null, o));
        long set = o.get(0);
        ck(vkCreatePipelineLayout(dev, VkPipelineLayoutCreateInfo.calloc(s).sType$Default().pSetLayouts(s.longs(set))
                .pPushConstantRanges(VkPushConstantRange.calloc(1, s).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).size(128)), null, o));
        long layout = o.get(0);
        ck(vkCreateShaderModule(dev, VkShaderModuleCreateInfo.calloc(s).sType$Default().pCode(GlslCompiler.compute(FrameWarp.SHADER, "warp.comp", "warp")), null, o));
        long module = o.get(0);
        VkComputePipelineCreateInfo.Buffer pci = VkComputePipelineCreateInfo.calloc(1, s).sType$Default().layout(layout);
        pci.get(0).stage(x -> x.sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(s.UTF8("main")));
        ck(vkCreateComputePipelines(dev, 0, pci, null, o));
        long pipeline = o.get(0);
        VkSamplerCreateInfo si = VkSamplerCreateInfo.calloc(s).sType$Default().addressModeU(2).addressModeV(2).addressModeW(2);
        ck(vkCreateSampler(dev, si, null, o));
        long nearest = o.get(0);
        ck(vkCreateSampler(dev, si.magFilter(1).minFilter(1), null, o));
        long linear = o.get(0);

        double deg = 0.15; // sensitivity 0.5
        double[][] cases = {
                {30, 10, 30, 10, 0, 0, 0, .15}, {30, 10, 30, 10, 12, 5, 0, .15}, {-60, 20, -60, 20, -14, -8, 0, .2}, {179, 5, -179.5, 4.5, 8, 3, 1, .15},
                // yaw, pitch, previous yaw, previous pitch, mouse dx, dy, generated, hidden margin
                {30, 10, 30, 10, 20, 0, 0}, {30, 10, 30, 10, -13, 9, 0}, {-170, -40, -170, -40, 33, -21, 0},
                {179, 5, -179, 4, 11, 5, 1}, {90, 60, 86, 62, 25, -6, 1}, {0, 0, 4, 0, -20, 0, 1}};
        try (Arena arena = Arena.ofConfined()) {
            for (double[] c : cases) {
                boolean g = c[6] != 0;
                double k = c.length > 7 ? 1 / (1 + c[7]) : 1;
                Matrix4f m = wide(clip(c[0], c[1]), k);
                for (int y = 0; y < DH; y++) for (int x = 0; x < DW; x++) map.putFloat((y * DW + x) * 4, inWideHand(x, y, DW, DH, k) ? 0.5f : 0.001f);
                copy(depth, DW, DH, 2, true);
                double dyaw = Math.IEEEremainder(c[0] - c[2], 360);
                float[][] scene = overlay(draw(clip(c[0], c[1])), false), between = draw(wide(clip(c[0] - dyaw / 2, (c[1] + c[3]) / 2), k));
                upload(hudless, wideHand(draw(m), k));
                upload(cropped, scene);
                upload(real, overlay(scene, true));
                upload(gen, k < 1 ? wideHand(between, k) : overlay(between, true));
                double[] v = FrameWarp.frame(m, c[0], c[1], c[2], c[3], 1000, -500, deg, deg, 0, k);
                MemorySegment push = arena.allocate(128, 8);
                int ok = (int) pushFn.invokeExact(arena.allocateFrom(JAVA_DOUBLE, v), 1000 + c[4], -500 + c[5], g ? 1 : 0, push);
                if (ok != 1) throw new IllegalStateException("no push");
                push.set(JAVA_INT, 96, W); push.set(JAVA_INT, 100, H); push.set(JAVA_INT, 104, DW); push.set(JAVA_INT, 108, DH);
                begin();
                VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.calloc(6, s);
                long[] views = {hudless.view, real.view, gen.view, depth.view, half.view, cropped.view};
                for (int i = 0; i < 6; i++) w.get(i).sType$Default().dstBinding(i).descriptorCount(1)
                        .descriptorType(i == 4 ? VK_DESCRIPTOR_TYPE_STORAGE_IMAGE : VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                        .pImageInfo(VkDescriptorImageInfo.calloc(1, s).sampler(i == 4 ? 0 : i == 3 ? nearest : linear).imageView(views[i]).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
                vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
                vkCmdPushDescriptorSetKHR(cb, VK_PIPELINE_BIND_POINT_COMPUTE, layout, 0, w);
                vkCmdPushConstants(cb, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, push.asByteBuffer());
                vkCmdDispatch(cb, W / 8, H / 8, 1);
                end();
                copy(half, W, H, 1, false);
                compare(c, draw(clip(c[0] + c[4] * deg, c[1] + c[5] * deg)), draw(clip(c[0], c[1])), k < 1);
            }
        }
        System.out.println(bad == 0 ? "PASS" : "FAIL: " + bad);
        System.exit(bad == 0 ? 0 : 1);
    }

    static void compare(double[] c, float[][] want, float[][] unwarped, boolean margin) {
        double err = 0, before = 0, holeErr = 0;
        int n = 0, moved = 0, leaked = 0, holes = 0, lost = 0;
        for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) {
            float[] got = new float[3];
            for (int k = 0; k < 3; k++) got[k] = Float.float16ToFloat(map.getShort((y * W + x) * 8 + k * 2));
            boolean hand = inHand(x, y), hud = inHud(x, y);
            if (margin && hand != (inHand(x - 3, y) && inHand(x + 3, y) && inHand(x, y + 3))) continue; // (its filtered outline)
            if (hand || hud) { // static
                if (hud && !hand ? got[2] < 1.4f : got[0] < 1.4f) moved++;
                continue;
            }
            if (Float.isNaN(got[0] + got[1] + got[2])) { lost++; continue; }
            boolean nearHand = x > 880 && x < 1070 && y < 140;
            if (!nearHand && (got[0] > 1.1f || got[2] > 1.1f)) leaked++; // a ghost of the hand or HUD in the world
            // With a margin the whole picture has to be right, up to its edges.
            if (margin ? x > 780 && x < 1170 && y < 220 : Math.abs(x - W / 2) > W * 0.2 || Math.abs(y - H / 2) > H * 0.2) continue; // (towards the edge the turn fades out)
            double e = 0, u = 0;
            for (int k = 0; k < 3; k++) {
                e += Math.abs(got[k] - want[y * W + x][k]) / 3;
                u += Math.abs(unwarped[y * W + x][k] - want[y * W + x][k]) / 3;
            }
            if (x > 860 && y < 150) { holeErr += e; holes++; continue; }
            err += e;
            before += u;
            n++;
        }
        err /= n; before /= n; holeErr /= Math.max(holes, 1);
        boolean ok = err < 0.006 && (err < before / 20 || c[4] == 0 && c[5] == 0) && moved == 0 && leaked == 0 && lost == 0;
        if (!ok) bad++;
        System.out.printf("%s yaw %.0f pitch %.0f mouse %.0f,%.0f %s: error %.5f (unwarped %.3f)%s, HUD/hand moved %d, ghosts %d, NaN %d%n",
                (ok ? "ok  " : "BAD ") + (margin ? "margin" : "      "), c[0], c[1], c[4], c[5], c[6] != 0 ? "generated" : "real", err, before, holes > 0 ? String.format(", around the hand %.4f", holeErr) : "", moved, leaked, lost);
    }

    /** A steady 1000 Hz mouse is predicted ahead by its speed; a mouse at rest is not. */
    static void prediction(Linker linker, SymbolLookup lib) throws Throwable {
        MethodHandle add = linker.downcallHandle(lib.find("dlss_fw_mouse_add").orElseThrow(), FunctionDescriptor.ofVoid(JAVA_DOUBLE, JAVA_DOUBLE));
        MethodHandle predict = linker.downcallHandle(lib.find("dlss_fw_mouse_predict").orElseThrow(), FunctionDescriptor.ofVoid(JAVA_DOUBLE, ADDRESS));
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment o = arena.allocate(16, 8);
            long t = System.nanoTime();
            for (int i = 0; i < 100; i++) {
                while (System.nanoTime() < t + i * 1_000_000L) Thread.onSpinWait();
                add.invokeExact(2.0, -1.0);
            }
            predict.invokeExact(40.0, o);
            double x = o.getAtIndex(JAVA_DOUBLE, 0), y = o.getAtIndex(JAVA_DOUBLE, 1);
            Thread.sleep(30);
            predict.invokeExact(40.0, o);
            double rx = o.getAtIndex(JAVA_DOUBLE, 0), ry = o.getAtIndex(JAVA_DOUBLE, 1);
            boolean ok = Math.abs(x - 280) < 8 && Math.abs(y + 140) < 4 && rx == 200 && ry == -100;
            System.out.printf("prediction: %s (moving %.1f %.1f, expected 280 -140; at rest %.1f %.1f, expected 200 -100)%n", ok ? "ok" : "BAD", x, y, rx, ry);
            if (!ok) bad++;
        }
    }

    /** Starts and stops the mouse thread on a connection of our own (no window: no motion to see). */
    static void mouseThread(Linker linker, SymbolLookup lib) throws Throwable {
        SymbolLookup wl;
        try {
            wl = SymbolLookup.libraryLookup("libwayland-client.so.0", Arena.global());
        } catch (IllegalArgumentException e) {
            System.out.println("mouse thread: skipped (no libwayland-client)");
            return;
        }
        MemorySegment display = (MemorySegment) linker.downcallHandle(wl.find("wl_display_connect").orElseThrow(),
                FunctionDescriptor.of(ADDRESS, ADDRESS)).invokeExact(MemorySegment.NULL);
        if (display.address() == 0) {
            System.out.println("mouse thread: skipped (no Wayland session)");
            return;
        }
        MethodHandle roundtrip = linker.downcallHandle(wl.find("wl_display_roundtrip").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS));
        MethodHandle start = linker.downcallHandle(lib.find("dlss_fw_mouse_start").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS));
        MethodHandle stop = linker.downcallHandle(lib.find("dlss_fw_mouse_stop").orElseThrow(), FunctionDescriptor.ofVoid());
        boolean ok = true;
        for (int i = 0; i < 20; i++) {
            ok &= (int) start.invokeExact(display) == 1;
            for (int k = 0; k < 20; k++) ok &= (int) roundtrip.invokeExact(display) >= 0; // the main thread reading alongside it
            stop.invokeExact();
        }
        ok &= (int) roundtrip.invokeExact(display) >= 0; // no protocol error
        linker.downcallHandle(wl.find("wl_display_disconnect").orElseThrow(), FunctionDescriptor.ofVoid(ADDRESS)).invokeExact(display);
        System.out.println("mouse thread: " + (ok ? "ok" : "BAD"));
        if (!ok) bad++;
    }
}
