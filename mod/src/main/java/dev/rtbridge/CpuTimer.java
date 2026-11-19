package dev.rtbridge;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * CPU time of the mod's own per-frame work (logTiming=true), to find what causes frame time spikes. Every frame the
 * time since the previous frame is compared with the recent average: a frame that takes much longer is logged with
 * the mod's work in it and the JVM's garbage collection time. Every 15 s the averages are logged.
 */
public final class CpuTimer {
    public static final int SECTION_INPUT = 0, SCENE_SECTIONS = 1, SCENE_ENTITIES = 2, SCENE_PHYSICS = 3, SCENE_TLAS = 4,
            ENTITY_CAPTURE = 5, PHYSICS_MESH_COPY = 6, PHYSICS_OBJECTS = 7, RT_PASSES = 8,
            REFLEX_SLEEP = 9, FG_FRAME_START = 10, FG_HANDOFF = 11, RT_RELEASE = 12, ENTITY_COPY = 13, ENTITY_CMD = 14, PHYSICS_BUILD = 15, DH_BUILD = 16, DH_COPY = 17, DH_ALLOC = 18, DH_CMD = 19;
    private static final String[] NAMES = {"section input (Sodium meshes -> RT, any thread)", "RT scene: section BLAS builds",
            "RT scene: entity BLAS", "RT scene: physics objects", "RT scene: TLAS", "entity capture (shadow pass)",
            "Physics Mod mesh copies", "Physics Mod objects (per draw)", "RT passes (recording)",
            "Reflex sleep (waiting on purpose)", "Frame Generation: frame start", "Frame Generation: hand-off", "RT: freeing finished frames' buffers", "  (of entity BLAS: vertex + record copy)", "  (of entity BLAS: build command)", "  (of physics objects: new model BLAS builds)", "RT scene: Distant Horizons BLAS builds", "  (of DH BLAS: vertex + record copy)", "  (of DH BLAS: buffer/BLAS allocation)", "  (of DH BLAS: build command)"};
    private static final long LOG_INTERVAL_MS = 15000;
    private static final double SLOW_FACTOR = 1.8, SLOW_MIN_MS = 25.0;

    private static final AtomicLongArray frame = new AtomicLongArray(NAMES.length);
    private static final long[] total = new long[NAMES.length];
    private static long lastFrameEnd, lastLog = System.currentTimeMillis(), lastSlowLog;
    private static double avgIntervalMs = 16.0, worstMs;
    private static int frames, slowFrames;
    private static long lastGcMs = gcMillis(), totalGcMs;
    private static final List<GarbageCollectorMXBean> GCS = ManagementFactory.getGarbageCollectorMXBeans();

    private CpuTimer() {
    }

    public static boolean on() {
        return DlssConfig.instance().logTiming;
    }

    public static long start() {
        return System.nanoTime();
    }

    public static void add(int id, long start) {
        frame.addAndGet(id, System.nanoTime() - start);
    }

    /** Time already counted elsewhere, inside a span counted under {@code id}. */
    public static void subtract(int id, long start) {
        frame.addAndGet(id, -(System.nanoTime() - start));
    }

    /** Once per rendered frame (just before the swapchain blit). */
    public static void endFrame() {
        if (!on()) return;
        long now = System.nanoTime();
        long gc = gcMillis();
        long gcFrame = gc - lastGcMs;
        lastGcMs = gc;
        if (lastFrameEnd != 0) {
            double ms = (now - lastFrameEnd) / 1e6;
            if (ms < 1000) { // not a pause / loading screen
                frames++;
                totalGcMs += gcFrame;
                worstMs = Math.max(worstMs, ms);
                for (int i = 0; i < NAMES.length; i++) total[i] += frame.get(i);
                if (ms > SLOW_MIN_MS && ms > avgIntervalMs * SLOW_FACTOR) {
                    slowFrames++;
                    if (System.currentTimeMillis() - lastSlowLog > 200) {
                        lastSlowLog = System.currentTimeMillis();
                        StringBuilder sb = new StringBuilder(String.format("[RTBridge] Slow frame: %.1f ms (recent average %.1f ms); GC %d ms; mod work:",
                                ms, avgIntervalMs, gcFrame));
                        double ours = 0;
                        for (int i = 0; i < NAMES.length; i++) {
                            double t = frame.get(i) / 1e6;
                            ours += t;
                            if (t >= 0.5) sb.append(String.format(" %s %.1f ms;", NAMES[i], t));
                        }
                        sb.append(String.format(" total %.1f ms", ours));
                        RTBridge.LOGGER.info(sb.toString());
                    }
                }
                avgIntervalMs += (Math.min(ms, avgIntervalMs * 4) - avgIntervalMs) * 0.05;
            }
        }
        lastFrameEnd = now;
        for (int i = 0; i < NAMES.length; i++) frame.set(i, 0);

        long wall = System.currentTimeMillis();
        if (wall - lastLog >= LOG_INTERVAL_MS && frames > 0) {
            lastLog = wall;
            StringBuilder sb = new StringBuilder(String.format(
                    "[RTBridge] CPU per frame (average of %d frames, %.2f ms between frames, worst %.1f ms, %d slow, GC %.2f ms):",
                    frames, 15000.0 / frames, worstMs, slowFrames, totalGcMs / (double) frames));
            for (int i = 0; i < NAMES.length; i++) {
                double t = total[i] / 1e6 / frames;
                if (t >= 0.01) sb.append(String.format("%n    %7.3f ms  %s", t, NAMES[i]));
                total[i] = 0;
            }
            RTBridge.LOGGER.info(sb.toString());
            frames = slowFrames = 0;
            worstMs = 0;
            totalGcMs = 0;
        }
    }

    private static long gcMillis() {
        long t = 0;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) t += Math.max(0, gc.getCollectionTime());
        return t;
    }
}
