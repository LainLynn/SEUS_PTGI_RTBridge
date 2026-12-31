package dev.rtbridge;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** FFM bindings for the native bridge (librtbridge.so / rtbridge.dll) (see native/rtbridge.cpp). */
final class NativeBridge {
    static final int FEATURE_SUPER_SAMPLING = 1;
    static final int FEATURE_RAY_RECONSTRUCTION = 13;
    static final int NGX_SUCCESS = 0x1;

    private final MethodHandle configure;
    private final MethodHandle instanceExtensions;
    private final MethodHandle deviceExtensions;
    private final MethodHandle featureRequirements;
    private final MethodHandle init;
    private final MethodHandle queryCaps;
    private final MethodHandle shutdown;
    private final MethodHandle evaluateFrame;
    private final MethodHandle lastError;
    private final MethodHandle releaseFrameResources;
    private final MethodHandle readGpuTimeUs;
    private final MethodHandle queryFgCaps;
    private final MethodHandle fgCaptureDepth;
    private final MethodHandle fgCaptureHudless;
    private final MethodHandle fgFrame, fsrFgFrame;
    private final MethodHandle readFgGpuTimeUs;
    private final MethodHandle setMainQueue, fgpInvalidateSwapchain;
    private final MethodHandle fgpStart, fgpStop, fgpDrain, fgpPrepare, fgpQueue, fgpTakeError, fgpStats;
    private final MethodHandle fwShader, fwMouseStart, fwMouseStop, fwMouseAdd, fwMouseTotal, fwMousePredict, fwCapture, fwStats;
    // Generous fixed-size scratch arrays for dlss_evaluate_frame (checked in evaluateFrame).
    private static final int MAX_FRAME_HANDLES = 32, MAX_FRAME_INTS = 64, MAX_FRAME_FLOATS = 16;
    private final Arena frameArena = Arena.ofShared();
    private final MemorySegment frameHandles = frameArena.allocate(ValueLayout.JAVA_LONG, MAX_FRAME_HANDLES);
    private final MemorySegment frameInts = frameArena.allocate(JAVA_INT, MAX_FRAME_INTS);
    private final MemorySegment frameFloats = frameArena.allocate(ValueLayout.JAVA_FLOAT, MAX_FRAME_FLOATS);
    private final MemorySegment fgHandles = frameArena.allocate(ValueLayout.JAVA_LONG, 8);
    private final MemorySegment fgInts = frameArena.allocate(JAVA_INT, 32);
    private final MemorySegment fwValues = frameArena.allocate(ValueLayout.JAVA_DOUBLE, 19);
    private final MemorySegment fgFloats = frameArena.allocate(ValueLayout.JAVA_FLOAT, 96);

    NativeBridge(Path library) {
        Linker linker = Linker.nativeLinker();
        SymbolLookup lib = SymbolLookup.libraryLookup(library, Arena.global());
        configure = bind(linker, lib, "dlss_configure", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT));
        instanceExtensions = bind(linker, lib, "dlss_instance_extensions", FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS));
        deviceExtensions = bind(linker, lib, "dlss_device_extensions", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS));
        featureRequirements = bind(linker, lib, "dlss_feature_requirements", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS));
        init = bind(linker, lib, "dlss_init", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
        queryCaps = bind(linker, lib, "dlss_query_caps", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        shutdown = bind(linker, lib, "dlss_shutdown", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        evaluateFrame = bind(linker, lib, "dlss_evaluate_frame", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
        lastError = bind(linker, lib, "dlss_last_error", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
        releaseFrameResources = bind(linker, lib, "dlss_release_frame_resources", FunctionDescriptor.of(JAVA_INT));
        readGpuTimeUs = bind(linker, lib, "dlss_read_gpu_time_us", FunctionDescriptor.of(ValueLayout.JAVA_FLOAT));
        queryFgCaps = bind(linker, lib, "dlss_query_fg_caps", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        fgCaptureDepth = bind(linker, lib, "dlss_fg_capture_depth",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ValueLayout.JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT));
        fgCaptureHudless = bind(linker, lib, "dlss_fg_capture_hudless",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ValueLayout.JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT));
        fgFrame = bind(linker, lib, "dlss_fg_frame", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
        fsrFgFrame = bind(linker, lib, "fsr_fg_frame", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
        readFgGpuTimeUs = bind(linker, lib, "dlss_read_fg_gpu_time_us", FunctionDescriptor.of(ValueLayout.JAVA_FLOAT));
        setMainQueue = bind(linker, lib, "dlss_set_main_queue", FunctionDescriptor.ofVoid(ADDRESS));
        fgpInvalidateSwapchain = bind(linker, lib, "dlss_fgp_invalidate_swapchain", FunctionDescriptor.of(JAVA_INT));
        fgpStart = bind(linker, lib, "dlss_fgp_start", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT));
        fgpStop = bind(linker, lib, "dlss_fgp_stop", FunctionDescriptor.ofVoid());
        fgpDrain = bind(linker, lib, "dlss_fgp_drain", FunctionDescriptor.of(JAVA_INT, JAVA_INT));
        fgpPrepare = bind(linker, lib, "dlss_fgp_prepare",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ValueLayout.JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS));
        fgpQueue = bind(linker, lib, "dlss_fgp_queue", FunctionDescriptor.of(JAVA_INT, JAVA_INT, ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_LONG, JAVA_INT, ValueLayout.JAVA_LONG, JAVA_INT, JAVA_INT, ValueLayout.JAVA_LONG));
        fgpTakeError = bind(linker, lib, "dlss_fgp_take_error", FunctionDescriptor.of(JAVA_INT));
        fgpStats = bind(linker, lib, "dlss_fgp_stats", FunctionDescriptor.ofVoid(ADDRESS));
        fwShader = bind(linker, lib, "dlss_fw_shader", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
        fwMouseStart = bind(linker, lib, "dlss_fw_mouse_start", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        fwMouseStop = bind(linker, lib, "dlss_fw_mouse_stop", FunctionDescriptor.ofVoid());
        fwMouseAdd = bind(linker, lib, "dlss_fw_mouse_add", FunctionDescriptor.ofVoid(ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE));
        fwMouseTotal = bind(linker, lib, "dlss_fw_mouse_total", FunctionDescriptor.ofVoid(ADDRESS));
        fwMousePredict = bind(linker, lib, "dlss_fw_mouse_predict", FunctionDescriptor.ofVoid(ValueLayout.JAVA_DOUBLE, ADDRESS));
        fwCapture = bind(linker, lib, "dlss_fw_capture", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ValueLayout.JAVA_LONG, JAVA_INT));
        fwStats = bind(linker, lib, "dlss_fw_stats", FunctionDescriptor.ofVoid(ADDRESS));
    }

    /** See dlss_evaluate_frame in rtbridge.cpp for the array layouts. Render thread only. */
    int evaluateFrame(long[] handles, int[] ints, float[] floats) {
        if (handles.length > MAX_FRAME_HANDLES || ints.length > MAX_FRAME_INTS || floats.length > MAX_FRAME_FLOATS)
            throw new IllegalArgumentException("frame argument arrays too large: " + handles.length + "/" + ints.length + "/" + floats.length);
        frameHandles.fill((byte) 0);
        frameInts.fill((byte) 0);
        frameFloats.fill((byte) 0);
        MemorySegment.copy(handles, 0, frameHandles, ValueLayout.JAVA_LONG, 0, handles.length);
        MemorySegment.copy(ints, 0, frameInts, JAVA_INT, 0, ints.length);
        MemorySegment.copy(floats, 0, frameFloats, ValueLayout.JAVA_FLOAT, 0, floats.length);
        return callInt(() -> (int) evaluateFrame.invokeExact(frameHandles, frameInts, frameFloats));
    }

    String lastError() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = arena.allocate(1024);
            int n = (int) lastError.invokeExact(buf, 1024);
            return buf.getString(0, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "<unavailable: " + t + ">";
        }
    }

    /** @return {result, fgAvailable, fgNeedsDriver, fgMinDriverMajor, fgInitResult} */
    int[] queryFgCaps() {
        return withArena(arena -> {
            MemorySegment out = arena.allocate(JAVA_INT, 4);
            int r = (int) queryFgCaps.invokeExact(out);
            int[] caps = out.toArray(ValueLayout.JAVA_INT);
            return new int[]{r, caps[0], caps[1], caps[2], caps[3]};
        });
    }

    int fgCaptureDepth(long cmd, long image, int format, int w, int h, int baseX, int baseY) {
        return callInt(() -> (int) fgCaptureDepth.invokeExact(ptr(cmd), image, format, w, h, baseX, baseY));
    }

    int fgCaptureHudless(long cmd, long image, int format, int w, int h) {
        return callInt(() -> (int) fgCaptureHudless.invokeExact(ptr(cmd), image, format, w, h));
    }

    /** See dlss_fg_frame in rtbridge.cpp for the array layouts (fsr_fg_frame takes the same). Render thread only. */
    int fgFrame(long[] handles, int[] ints, float[] floats) {
        return fgCall(fgFrame, handles, ints, floats);
    }

    int fsrFgFrame(long[] handles, int[] ints, float[] floats) {
        return fgCall(fsrFgFrame, handles, ints, floats);
    }

    private int fgCall(MethodHandle fn, long[] handles, int[] ints, float[] floats) {
        fgHandles.fill((byte) 0);
        fgInts.fill((byte) 0);
        fgFloats.fill((byte) 0);
        MemorySegment.copy(handles, 0, fgHandles, ValueLayout.JAVA_LONG, 0, handles.length);
        MemorySegment.copy(ints, 0, fgInts, JAVA_INT, 0, ints.length);
        MemorySegment.copy(floats, 0, fgFloats, ValueLayout.JAVA_FLOAT, 0, floats.length);
        return callInt(() -> (int) fn.invokeExact(fgHandles, fgInts, fgFloats));
    }

    void setMainQueue(long queue) {
        run(() -> {
            setMainQueue.invokeExact(ptr(queue));
        });
    }

    int fgpInvalidateSwapchain() {
        return callInt(() -> (int) fgpInvalidateSwapchain.invokeExact());
    }

    int fgpStart(int family, int index, boolean lowLatency) {
        return callInt(() -> (int) fgpStart.invokeExact(family, index, lowLatency ? 1 : 0));
    }

    void fgpStop() {
        run(() -> {
            fgpStop.invokeExact();
        });
    }

    int fgpDrain(int timeoutMs) {
        return callInt(() -> (int) fgpDrain.invokeExact(timeoutMs));
    }

    /** Returns the ring slot (or -1); outGen receives {generated image, generated view}. */
    int fgpPrepare(long cmd, long srcImage, int format, int w, int h, long[] outGen) {
        return withArena(arena -> {
            MemorySegment out = arena.allocate(ValueLayout.JAVA_LONG, 2);
            int slot = (int) fgpPrepare.invokeExact(ptr(cmd), srcImage, format, w, h, out);
            outGen[0] = out.getAtIndex(ValueLayout.JAVA_LONG, 0);
            outGen[1] = out.getAtIndex(ValueLayout.JAVA_LONG, 1);
            return slot;
        });
    }

    int fgpQueue(int slot, long timeline, long value, boolean hasGen, long swapchain, int w, int h, long presentId) {
        return callInt(() -> (int) fgpQueue.invokeExact(slot, timeline, value, hasGen ? 1 : 0, swapchain, w, h, presentId));
    }

    int fgpTakeError() {
        return callInt(() -> (int) fgpTakeError.invokeExact());
    }

    /** {presented, skippedGen, intervalMicros} */
    long[] fgpStats() {
        return withArena(arena -> {
            MemorySegment out = arena.allocate(ValueLayout.JAVA_LONG, 3);
            fgpStats.invokeExact(out);
            return out.toArray(ValueLayout.JAVA_LONG);
        });
    }

    // ---- Frame Warp (frame_warp.inc); main thread only ----

    void fwShader(long spirv, int bytes) {
        callInt(() -> (int) fwShader.invokeExact(ptr(spirv), bytes));
    }

    /** True if the native mouse thread runs; otherwise pass the game's mouse events to {@link #fwMouseAdd}. */
    boolean fwMouseStart(long waylandDisplay) {
        return callInt(() -> (int) fwMouseStart.invokeExact(ptr(waylandDisplay))) == 1;
    }

    void fwMouseStop() {
        run(() -> {
            fwMouseStop.invokeExact();
        });
    }

    void fwMouseAdd(double dx, double dy) {
        run(() -> {
            fwMouseAdd.invokeExact(dx, dy);
        });
    }

    /** out: total x, total y, milliseconds since the last motion, milliseconds from a frame's camera to its warp. */
    void fwMouseTotal(double[] out) {
        run(() -> {
            fwMouseTotal.invokeExact(fwValues);
        });
        MemorySegment.copy(fwValues, ValueLayout.JAVA_DOUBLE, 0, out, 0, 4);
    }

    /** out: the totals expected in aheadMs. */
    void fwMousePredict(double aheadMs, double[] out) {
        run(() -> {
            fwMousePredict.invokeExact(aheadMs, fwValues);
        });
        MemorySegment.copy(fwValues, ValueLayout.JAVA_DOUBLE, 0, out, 0, 2);
    }

    /** See dlss_fw_capture for the 19 values. cropped: the picture before the HUD if the frame has a hidden margin, else 0. */
    int fwCapture(long cmd, int slot, double[] values, long cropped, int croppedFormat) {
        MemorySegment.copy(values, 0, fwValues, ValueLayout.JAVA_DOUBLE, 0, 19);
        return callInt(() -> (int) fwCapture.invokeExact(ptr(cmd), slot, fwValues, cropped, croppedFormat));
    }

    /** {pictures warped, average degrees, average ms newer than the game's input, GPU ms per warp} */
    double[] fwStats() {
        run(() -> {
            fwStats.invokeExact(fwValues);
        });
        double[] out = new double[4];
        MemorySegment.copy(fwValues, ValueLayout.JAVA_DOUBLE, 0, out, 0, 4);
        return out;
    }

    float readFgGpuTimeUs() {
        return callFloat(() -> (float) readFgGpuTimeUs.invokeExact());
    }

    /** Average GPU microseconds of the DLSS block since the last call, or -1. */
    float readGpuTimeUs() {
        return callFloat(() -> (float) readGpuTimeUs.invokeExact());
    }

    int releaseFrameResources() {
        return callInt(() -> (int) releaseFrameResources.invokeExact());
    }

    // ---- calls (a method handle's invokeExact declares Throwable) ----------------------------------------------

    private interface IntCall {
        int call() throws Throwable;
    }

    private interface FloatCall {
        float call() throws Throwable;
    }

    private interface VoidCall {
        void call() throws Throwable;
    }

    private interface ArenaCall<T> {
        T call(Arena arena) throws Throwable;
    }

    private static int callInt(IntCall call) {
        try {
            return call.call();
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    private static float callFloat(FloatCall call) {
        try {
            return call.call();
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    /** The call must be a statement ({ x.invokeExact(); }): as a lambda expression javac makes it return Object, which throws. */
    private static void run(VoidCall call) {
        try {
            call.call();
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    /** With memory for the call's arguments and results, freed after it. */
    private static <T> T withArena(ArenaCall<T> call) {
        try (Arena arena = Arena.ofConfined()) {
            return call.call(arena);
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    private static MethodHandle bind(Linker linker, SymbolLookup lib, String name, FunctionDescriptor desc) {
        MemorySegment symbol = lib.find(name).orElseThrow(() -> new IllegalStateException("Missing native symbol " + name));
        return linker.downcallHandle(symbol, desc);
    }

    private static MemorySegment ptr(long handle) {
        return MemorySegment.ofAddress(handle);
    }

    int configure(Path appData, Path snippetDir, boolean verbose) {
        return withArena(arena -> {
            return (int) configure.invokeExact(
                    arena.allocateFrom(appData.toString(), StandardCharsets.UTF_8),
                    arena.allocateFrom(snippetDir.toString(), StandardCharsets.UTF_8),
                    verbose ? 1 : 0);
        });
    }

    record ExtensionResult(int result, List<String> extensions) {}

    ExtensionResult instanceExtensions(int feature) {
        return withArena(arena -> {
            MemorySegment buf = arena.allocate(8192);
            MemorySegment len = arena.allocate(JAVA_INT);
            int r = (int) instanceExtensions.invokeExact(feature, buf, 8192, len);
            return new ExtensionResult(r, splitLines(buf.getString(0, StandardCharsets.UTF_8)));
        });
    }

    ExtensionResult deviceExtensions(long instance, long physicalDevice, int feature) {
        return withArena(arena -> {
            MemorySegment buf = arena.allocate(8192);
            MemorySegment len = arena.allocate(JAVA_INT);
            int r = (int) deviceExtensions.invokeExact(ptr(instance), ptr(physicalDevice), feature, buf, 8192, len);
            return new ExtensionResult(r, splitLines(buf.getString(0, StandardCharsets.UTF_8)));
        });
    }

    /** @return {result, supportBits (0 = supported), minHwArchitecture} */
    int[] featureRequirements(long instance, long physicalDevice, int feature) {
        return withArena(arena -> {
            MemorySegment bits = arena.allocate(JAVA_INT);
            MemorySegment arch = arena.allocate(JAVA_INT);
            int r = (int) featureRequirements.invokeExact(ptr(instance), ptr(physicalDevice), feature, bits, arch);
            return new int[]{r, bits.get(JAVA_INT, 0), arch.get(JAVA_INT, 0)};
        });
    }

    int init(long instance, long physicalDevice, long device) {
        return callInt(() -> (int) init.invokeExact(ptr(instance), ptr(physicalDevice), ptr(device)));
    }

    /** @return {result, srAvailable, srNeedsDriver, srMinMajor, srMinMinor, srInitResult, rrAvailable, rrInitResult} */
    int[] queryCaps() {
        return withArena(arena -> {
            MemorySegment out = arena.allocate(JAVA_INT, 7);
            int r = (int) queryCaps.invokeExact(out);
            int[] caps = out.toArray(ValueLayout.JAVA_INT);
            int[] all = new int[8];
            all[0] = r;
            System.arraycopy(caps, 0, all, 1, 7);
            return all;
        });
    }

    int shutdown(long device) {
        return callInt(() -> (int) shutdown.invokeExact(ptr(device)));
    }

    private static List<String> splitLines(String s) {
        return s.isEmpty() ? List.of() : Arrays.asList(s.split("\n"));
    }
}
