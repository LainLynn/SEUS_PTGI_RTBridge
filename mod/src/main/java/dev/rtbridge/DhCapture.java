package dev.rtbridge;

import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Distant Horizons' terrain for the RT scene ({@link RtDh}). DH builds each render section's quads on the CPU and
 * uploads them (LodBufferContainer.tryMakeAndUploadBuffersAsync); the opaque ones are copied here first (position +
 * colour per vertex, 4 vertices per quad), for containers within rtDhDistance (+ a margin) of the camera. The
 * containers DH currently draws (its render list) are handed over every frame.
 *
 * DH types are only touched by the mixins (DH is optional): containers are plain objects here.
 */
public final class DhCapture {
    /**
     * Compact copy: per vertex 3 floats (position relative to the container corner, in blocks) + RGBA8 colour. Floats
     * because DH's _OFFSET format places model vertices inside blocks (256ths) and below the corner (negative).
     */
    static final int VERTEX_BYTES = 16;
    private static final int CAPTURE_MARGIN = 512;

    /** One container's opaque quads. */
    static final class Mesh {
        final ByteBuffer vertices; // VERTEX_BYTES per vertex, 4 per quad
        final int quads;
        final int minX, minY, minZ;            // container corner (block coordinates)
        final int boxMinX, boxMinZ, boxMaxX, boxMaxZ; // horizontal bounds of its quads (block coordinates)
        final long section; // DH's section position: a re-upload of the same section replaces this container
        boolean freed; // (guarded by the mesh: DH closes containers on its own threads)

        Mesh(ByteBuffer vertices, int quads, int minX, int minY, int minZ, int boxMinX, int boxMinZ, int boxMaxX, int boxMaxZ, long section) {
            this.section = section;
            this.vertices = vertices;
            this.quads = quads;
            this.minX = minX;
            this.minY = minY;
            this.minZ = minZ;
            this.boxMinX = boxMinX;
            this.boxMinZ = boxMinZ;
            this.boxMaxX = boxMaxX;
            this.boxMaxZ = boxMaxZ;
        }
    }

    private record Pending(ByteBuffer vertices, int quads, int boxMinX, int boxMinZ, int boxMaxX, int boxMaxZ, long section) {
    }

    private static final ThreadLocal<Pending> pending = new ThreadLocal<>();
    private static final Map<Object, Mesh> meshes = Collections.synchronizedMap(new IdentityHashMap<>());
    private static final AtomicLong capturedBytes = new AtomicLong();
    private static volatile List<Object> active = List.of();
    private static volatile boolean failed;
    private static volatile double camX, camZ;

    private DhCapture() {
    }

    static boolean enabled() {
        return captureEnabled() && RayTracing.isActive();
    }

    /** Copies are taken whenever DH terrain in the RT scene is switched on (DH uploads much right after joining). */
    private static boolean captureEnabled() {
        return !failed && DlssConfig.instance().rtDistantHorizons;
    }

    // ---- hooks (DH mixins) ---------------------------------------------------------------------------

    /**
     * Start of an upload: the section's opaque vertex buffers (DH's format: 3 shorts position, short light, RGBA8
     * colour, ... ; {@code stride} bytes per vertex) and its corner, before the container exists. With
     * {@code offsets} (DH's _OFFSET format) byte 16 holds x, y, z offsets in 256ths of a block and flags; flag bit 0
     * marks model vertices, whose positions are signed (as DH's and Iris's terrain vertex shaders decode them).
     */
    public static void beginUpload(List<ByteBuffer> opaque, int stride, boolean offsets, long section, int cornerX, int cornerZ, int sectionWidth) {
        pending.remove();
        if (!captureEnabled() || opaque == null || opaque.isEmpty() || stride < (offsets ? 20 : 12)) return;
        try {
            try {
                Vec3 c = Minecraft.getInstance().gameRenderer.mainCamera().position();
                camX = c.x;
                camZ = c.z;
            } catch (RuntimeException ignored) {
                // no camera yet: the last known position
            }
            double dx = Math.max(Math.max(cornerX - camX, camX - (cornerX + sectionWidth)), 0);
            double dz = Math.max(Math.max(cornerZ - camZ, camZ - (cornerZ + sectionWidth)), 0);
            double range = DlssConfig.instance().rtDhDistance + CAPTURE_MARGIN;
            if (dx * dx + dz * dz > range * range) return;
            int vertices = 0;
            for (ByteBuffer b : opaque) if (b != null) vertices += b.limit() / stride;
            vertices -= vertices % 4;
            if (vertices == 0) return;
            ByteBuffer out = MemoryUtil.memAlloc(vertices * VERTEX_BYTES);
            long dst = MemoryUtil.memAddress(out);
            int written = 0;
            int bx0 = Integer.MAX_VALUE, bz0 = Integer.MAX_VALUE, bx1 = Integer.MIN_VALUE, bz1 = Integer.MIN_VALUE;
            for (ByteBuffer b : opaque) {
                if (b == null) continue;
                long src = MemoryUtil.memAddress0(b); // (absolute indices, like getShort(index))
                int n = b.limit() / stride;
                for (int i = 0; i < n && written < vertices; i++, written++) {
                    long v = src + (long) i * stride, o = dst + (long) written * VERTEX_BYTES;
                    // DH writes with ByteBuffer.putShort: the buffer's byte order (native for DH's direct buffers)
                    float x = b.getShort(i * stride) & 0xFFFF, y = b.getShort(i * stride + 2) & 0xFFFF, z = b.getShort(i * stride + 4) & 0xFFFF;
                    if (offsets) {
                        int ox = b.get(i * stride + 16) & 0xFF, oy = b.get(i * stride + 17) & 0xFF, oz = b.get(i * stride + 18) & 0xFF;
                        if ((b.get(i * stride + 19) & 1) != 0) { // model vertex: signed position
                            if (x > 32767) x -= 65536;
                            if (y > 32767) y -= 65536;
                            if (z > 32767) z -= 65536;
                        }
                        x += ox / 256f;
                        y += oy / 256f;
                        z += oz / 256f;
                    }
                    MemoryUtil.memPutFloat(o, x);
                    MemoryUtil.memPutFloat(o + 4, y);
                    MemoryUtil.memPutFloat(o + 8, z);
                    MemoryUtil.memPutInt(o + 12, MemoryUtil.memGetInt(v + 8)); // r, g, b, a bytes
                    bx0 = Math.min(bx0, (int) Math.floor(x));
                    bz0 = Math.min(bz0, (int) Math.floor(z));
                    bx1 = Math.max(bx1, (int) Math.ceil(x));
                    bz1 = Math.max(bz1, (int) Math.ceil(z));
                }
            }
            pending.set(new Pending(out, written / 4, bx0, bz0, bx1, bz1, section));
        } catch (Throwable t) {
            failed = true;
            RTBridge.LOGGER.error("[RTBridge] Ray tracing: Distant Horizons capture failed, its terrain stays out of the RT scene", t);
        }
    }

    /** The container of that upload exists (same thread): its corner. */
    public static void attach(Object container, int minX, int minY, int minZ) {
        Pending p = pending.get();
        pending.remove();
        if (p == null) return;
        Mesh mesh = new Mesh(p.vertices, p.quads, minX, minY, minZ, minX + p.boxMinX, minZ + p.boxMinZ, minX + p.boxMaxX, minZ + p.boxMaxZ, p.section);
        Mesh old = meshes.put(container, mesh);
        capturedBytes.addAndGet((long) p.quads * 4 * VERTEX_BYTES);
        if (old != null) free(old);
    }

    /** DH closed a container: its copy goes (RtDh drops its BLAS when it no longer finds the mesh). */
    public static void remove(Object container) {
        Mesh old = meshes.remove(container);
        if (old != null) free(old);
    }

    /** The containers DH draws this frame (render thread). */
    public static void setActive(List<Object> containers) {
        active = containers;
        Vec3 c = Minecraft.getInstance().gameRenderer.mainCamera().position();
        camX = c.x;
        camZ = c.z;
    }

    // ---- for RtDh ------------------------------------------------------------------------------------

    static List<Object> active() {
        return active;
    }

    static Mesh mesh(Object container) {
        return meshes.get(container);
    }

    static boolean contains(Object container) {
        return meshes.containsKey(container);
    }

    static long capturedBytes() {
        return capturedBytes.get();
    }

    static int meshCount() {
        return meshes.size();
    }

    /** Everything (DH off / world change): drop the copies. */
    static void clear() {
        List<Mesh> all;
        synchronized (meshes) {
            all = new ArrayList<>(meshes.values());
            meshes.clear();
        }
        for (Mesh m : all) free(m);
    }

    private static void free(Mesh m) {
        synchronized (m) {
            if (m.freed) return;
            m.freed = true;
            capturedBytes.addAndGet(-(long) m.quads * 4 * VERTEX_BYTES);
            MemoryUtil.memFree(m.vertices);
        }
    }
}
