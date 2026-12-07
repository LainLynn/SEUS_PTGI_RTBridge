package dev.rtbridge;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.state.LightningBoltRenderState;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryUtil;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.SplittableRandom;

/**
 * Lightning bolts drawn by RTBridge instead of vanilla's coarse zig-zag column, and their light.
 * <p>
 * Shape: a main channel from the cloud base to the strike point - a random walk pinned at both ends (a Brownian
 * bridge) for the large-scale wandering, then recursive midpoint displacement down to half-block steps, which gives
 * the self-similar jaggedness real channels show at every scale. Branches split off downwards from the upper part
 * (more of them higher up, like a stepped leader's), each built the same way, shorter, thinner and dimmer, fading
 * towards their tips; branches grow their own branches one level deeper. Vanilla re-strikes a bolt a few times
 * (a new seed each flash): like real return strokes, those follow the same main channel, without the branches.
 * <p>
 * Drawing: thin ribbons turned towards the camera, at least about a pixel wide (made dimmer by as much as they are
 * widened, so a distant bolt is not brighter than a near one), with the vertex alpha running 0 - 1 - 0 across them so
 * the pack can give the channel a soft profile. Vertex colour = brightness (0..1). The pack's gbuffers_lightning adds
 * it, as emitted light, into its own buffer; the vanilla lightning shader (no shader pack) just adds the colour.
 * <p>
 * Light: the main channel as {@link #LIGHTS} line segments, written as HeldLights-style records of kind 2 for the ray
 * traced direct light (with shadows): a, kind, colour, strength, b (see RtGiPass boltWeight).
 */
public final class Lightning {
    static final int LIGHTS = 8;
    /** How high above the strike point the channel starts (the cloud base), at most. */
    private static final float HEIGHT = 170f;
    private static final float MAIN_WIDTH = 0.14f, BRANCH_WIDTH = 0.07f, TWIG_WIDTH = 0.04f;
    /** A bolt not drawn for this long is forgotten (its next strike there is a new bolt). */
    private static final long FORGET_NANOS = 400_000_000L;
    /** Light strength per block of channel at full flash, before rtLightning. */
    private static final float LIGHT_STRENGTH = 3.0f;
    private static final float COLOUR_R = 0.80f, COLOUR_G = 0.86f, COLOUR_B = 1.0f;

    /** Segments: 8 floats each (a xyz, b xyz relative to the strike point, width, brightness). */
    private static final class Segments {
        float[] data = new float[1024];
        int count;

        void add(float ax, float ay, float az, float bx, float by, float bz, float width, float brightness) {
            if ((count + 1) * 8 > data.length) data = java.util.Arrays.copyOf(data, data.length * 2);
            int o = count * 8;
            data[o] = ax; data[o + 1] = ay; data[o + 2] = az;
            data[o + 3] = bx; data[o + 4] = by; data[o + 5] = bz;
            data[o + 6] = width; data[o + 7] = brightness;
            count++;
        }
    }

    private static final class Bolt {
        double x, y, z;
        long seed;
        Segments main, branches;
        /** Main channel points (top to ground), 3 floats each, for the lights. */
        float[] path;
        long flashStart, lastSeen;
        int flashes;
    }

    private static final Map<Long, Bolt> bolts = new HashMap<>();

    private Lightning() {
    }

    // ---- shape -----------------------------------------------------------------------------------------

    private static Bolt bolt(LightningBoltRenderState state, long now) {
        long key = Math.round(state.x * 4) * 73856093L ^ Math.round(state.y * 4) * 19349663L ^ Math.round(state.z * 4) * 83492791L;
        Bolt b;
        synchronized (bolts) {
            for (Iterator<Bolt> it = bolts.values().iterator(); it.hasNext(); )
                if (now - it.next().lastSeen > FORGET_NANOS) it.remove();
            b = bolts.get(key);
            if (b == null) {
                b = new Bolt();
                b.x = state.x;
                b.y = state.y;
                b.z = state.z;
                build(b, state.seed);
                b.seed = state.seed;
                b.flashStart = now;
                bolts.put(key, b);
            } else if (b.seed != state.seed) { // a re-strike: same channel, new flash
                b.seed = state.seed;
                b.flashStart = now;
                b.flashes++;
            }
            b.lastSeen = now;
        }
        return b;
    }

    private static void build(Bolt b, long seed) {
        SplittableRandom r = new SplittableRandom(seed);
        float top = (float) Math.max(40.0, Math.min(HEIGHT, 318.0 - b.y));
        b.main = new Segments();
        b.branches = new Segments();
        // large scale: a random walk from the cloud base to the strike point, pinned at both ends
        int steps = 14;
        float[] p = new float[(steps + 1) * 3];
        float sx = (float) (r.nextDouble() * 2 - 1) * top * 0.12f, sz = (float) (r.nextDouble() * 2 - 1) * top * 0.12f;
        float wx = 0, wy = 0, wz = 0;
        float[] walk = new float[(steps + 1) * 3];
        float stepLen = top / steps;
        for (int i = 1; i <= steps; i++) {
            wx += gauss(r) * stepLen * 0.45f;
            wy += gauss(r) * stepLen * 0.15f;
            wz += gauss(r) * stepLen * 0.45f;
            walk[i * 3] = wx; walk[i * 3 + 1] = wy; walk[i * 3 + 2] = wz;
        }
        for (int i = 0; i <= steps; i++) {
            float t = i / (float) steps;
            p[i * 3] = sx * (1 - t) + walk[i * 3] - t * wx;
            p[i * 3 + 1] = top * (1 - t) + walk[i * 3 + 1] - t * wy;
            p[i * 3 + 2] = sz * (1 - t) + walk[i * 3 + 2] - t * wz;
        }
        // fine scale: midpoint displacement; the main channel's points are kept for branches and lights
        PointList path = new PointList();
        path.add(p[0], p[1], p[2]);
        for (int i = 0; i < steps; i++)
            displace(r, path, p[i * 3], p[i * 3 + 1], p[i * 3 + 2], p[i * 3 + 3], p[i * 3 + 4], p[i * 3 + 5], 0.3f, 0.6f);
        b.path = path.toArray();
        emitPath(b.main, b.path, MAIN_WIDTH, 1f, 1f);
        // branches from the upper part of the channel, more of them higher up
        int n = path.count;
        for (int i = 4; i < n - 4; i++) {
            float progress = i / (float) n; // 0 at the top, 1 at the ground
            float chance = 0.035f * (float) Math.pow(1 - progress, 1.3);
            if (r.nextDouble() >= chance) continue;
            float[] d = direction(b.path, i);
            branch(r, b.branches, b.path[i * 3], b.path[i * 3 + 1], b.path[i * 3 + 2], d, top * (1 - progress) * (0.15f + 0.35f * (float) r.nextDouble()),
                    BRANCH_WIDTH, 0.45f, 1);
        }
    }

    /** A branch starting at (x, y, z), heading off the parent direction d (downwards). */
    private static void branch(SplittableRandom r, Segments out, float x, float y, float z, float[] d, float length,
                               float width, float brightness, int level) {
        if (length < 2f) return;
        // turn 25..60 degrees away from the parent, sideways in a random direction, still downwards
        float angle = (float) Math.toRadians(25 + 35 * r.nextDouble());
        float[] side = perpendicular(r, d);
        float dx = d[0] * (float) Math.cos(angle) + side[0] * (float) Math.sin(angle);
        float dy = d[1] * (float) Math.cos(angle) + side[1] * (float) Math.sin(angle);
        float dz = d[2] * (float) Math.cos(angle) + side[2] * (float) Math.sin(angle);
        if (dy > -0.2f) dy = -0.2f;
        float inv = 1f / (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        dx *= inv; dy *= inv; dz *= inv;
        int steps = Math.max(2, (int) (length / 10f));
        float step = length / steps;
        PointList path = new PointList();
        path.add(x, y, z);
        float cx = x, cy = y, cz = z;
        for (int i = 0; i < steps; i++) {
            // wander: the heading drifts a little each step
            dx += gauss(r) * 0.25f; dy += gauss(r) * 0.15f; dz += gauss(r) * 0.25f;
            if (dy > -0.15f) dy = -0.15f;
            inv = 1f / (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            dx *= inv; dy *= inv; dz *= inv;
            float nx = cx + dx * step, ny = cy + dy * step, nz = cz + dz * step;
            if (ny < 0.5f) break; // not into the ground
            displace(r, path, cx, cy, cz, nx, ny, nz, 0.3f, level == 1 ? 1.2f : 2.0f);
            cx = nx; cy = ny; cz = nz;
        }
        float[] pts = path.toArray();
        emitPath(out, pts, width, brightness, 0.15f);
        if (level >= 3) return;
        int n = path.count;
        for (int i = 2; i < n - 2; i++) {
            if (r.nextDouble() >= 0.04) continue;
            float progress = i / (float) n;
            branch(r, out, pts[i * 3], pts[i * 3 + 1], pts[i * 3 + 2], direction(pts, i), length * (1 - progress) * (0.3f + 0.4f * (float) r.nextDouble()),
                    level == 1 ? TWIG_WIDTH : TWIG_WIDTH * 0.8f, brightness * 0.5f * (1 - progress * 0.85f), level + 1);
        }
    }

    /**
     * Midpoint displacement of a -> b down to steps of minLen, appending the points after a (b last). Smaller steps
     * are displaced less: straighter short runs between sharper kinks, as in real channels.
     */
    private static void displace(SplittableRandom r, PointList out, float ax, float ay, float az, float bx, float by, float bz,
                                 float roughness, float minLen) {
        float dx = bx - ax, dy = by - ay, dz = bz - az;
        float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < minLen) {
            out.add(bx, by, bz);
            return;
        }
        float[] side = perpendicular(r, new float[]{dx / len, dy / len, dz / len});
        float off = (float) (r.nextDouble() * 2 - 1) * len * (len > 3f ? roughness : roughness * 0.55f);
        float mx = (ax + bx) * 0.5f + side[0] * off, my = (ay + by) * 0.5f + side[1] * off, mz = (az + bz) * 0.5f + side[2] * off;
        displace(r, out, ax, ay, az, mx, my, mz, roughness, minLen);
        displace(r, out, mx, my, mz, bx, by, bz, roughness, minLen);
    }

    private static void emitPath(Segments out, float[] pts, float width, float brightness, float tipBrightness) {
        int n = pts.length / 3;
        for (int i = 0; i + 1 < n; i++) {
            float t = (i + 0.5f) / (n - 1);
            float bright = brightness * (1 - t + t * tipBrightness);
            float w = width * (1 - t * 0.5f * (1 - tipBrightness));
            out.add(pts[i * 3], pts[i * 3 + 1], pts[i * 3 + 2], pts[i * 3 + 3], pts[i * 3 + 4], pts[i * 3 + 5], w, bright);
        }
    }

    private static float[] direction(float[] pts, int i) {
        int a = Math.max(0, i - 3), b = Math.min(pts.length / 3 - 1, i + 3);
        float dx = pts[b * 3] - pts[a * 3], dy = pts[b * 3 + 1] - pts[a * 3 + 1], dz = pts[b * 3 + 2] - pts[a * 3 + 2];
        float inv = 1f / Math.max((float) Math.sqrt(dx * dx + dy * dy + dz * dz), 1e-4f);
        return new float[]{dx * inv, dy * inv, dz * inv};
    }

    /** A random unit vector perpendicular to the unit vector d. */
    private static float[] perpendicular(SplittableRandom r, float[] d) {
        while (true) {
            float x = (float) (r.nextDouble() * 2 - 1), y = (float) (r.nextDouble() * 2 - 1), z = (float) (r.nextDouble() * 2 - 1);
            float dot = x * d[0] + y * d[1] + z * d[2];
            x -= dot * d[0]; y -= dot * d[1]; z -= dot * d[2];
            float len = (float) Math.sqrt(x * x + y * y + z * z);
            if (len > 0.1f) return new float[]{x / len, y / len, z / len};
        }
    }

    private static float gauss(SplittableRandom r) {
        return (float) ((r.nextDouble() + r.nextDouble() + r.nextDouble() - 1.5) * 1.41);
    }

    private static final class PointList {
        float[] data = new float[768];
        int count;

        void add(float x, float y, float z) {
            if ((count + 1) * 3 > data.length) data = java.util.Arrays.copyOf(data, data.length * 2);
            data[count * 3] = x; data[count * 3 + 1] = y; data[count * 3 + 2] = z;
            count++;
        }

        float[] toArray() {
            return java.util.Arrays.copyOf(data, count * 3);
        }
    }

    /** Flash brightness (0..1): a bright return stroke fading to a glow over the bolt's ticks; re-strikes a little dimmer. */
    private static float flash(Bolt b, long now) {
        float t = (now - b.flashStart) / 1e9f;
        float peak = b.flashes == 0 ? 1f : 0.8f;
        return peak * (0.3f + 0.7f * (float) Math.exp(-t / 0.06f));
    }

    // ---- drawing (LightningBoltRendererMixin) ------------------------------------------------------------

    /** Draws the bolt (instead of vanilla's). */
    public static void submit(LightningBoltRenderState state, PoseStack poseStack, SubmitNodeCollector collector, CameraRenderState camera) {
        long now = System.nanoTime();
        Bolt b = bolt(state, now);
        float f = flash(b, now);
        Vec3 cp = camera.pos;
        float cx = (float) (cp.x - state.x), cy = (float) (cp.y - state.y), cz = (float) (cp.z - state.z);
        // one pixel at distance 1: the gbuffers draw at half the window size (the pack's quadrant)
        float pixel = 2f / (Math.max(camera.projectionMatrix.m11(), 1e-3f)
                * Math.max(net.minecraft.client.Minecraft.getInstance().getWindow().getHeight() * 0.5f, 1f));
        boolean branches = b.flashes == 0;
        collector.submitCustomGeometry(poseStack, RenderTypes.lightning(), (pose, vc) -> {
            Matrix4fc m = pose.pose();
            ribbons(m, vc, b.main, cx, cy, cz, pixel, f);
            if (branches) ribbons(m, vc, b.branches, cx, cy, cz, pixel, f);
        });
    }

    private static void ribbons(Matrix4fc m, VertexConsumer vc, Segments s, float cx, float cy, float cz, float pixel, float flash) {
        float[] d = s.data;
        for (int i = 0; i < s.count; i++) {
            int o = i * 8;
            float ax = d[o], ay = d[o + 1], az = d[o + 2], bx = d[o + 3], by = d[o + 4], bz = d[o + 5];
            float mx = (ax + bx) * 0.5f - cx, my = (ay + by) * 0.5f - cy, mz = (az + bz) * 0.5f - cz;
            float dist = (float) Math.sqrt(mx * mx + my * my + mz * mz);
            // across the segment, facing the camera: (b - a) x (mid - camera)
            float tx = bx - ax, ty = by - ay, tz = bz - az;
            float sx = ty * mz - tz * my, sy = tz * mx - tx * mz, sz = tx * my - ty * mx;
            float sl = (float) Math.sqrt(sx * sx + sy * sy + sz * sz);
            if (sl < 1e-6f) continue;
            float half = Math.max(d[o + 6] * 0.5f, pixel * dist * 0.75f);
            // widened past its own width: dimmer by as much (the same light per length)
            float bright = Math.min(1f, d[o + 7] * flash * (d[o + 6] * 0.5f) / half * 4f);
            if (bright < 0.004f) continue;
            float k = half / sl;
            sx *= k; sy *= k; sz *= k;
            // two quads: edge (alpha 0) - centre line (alpha 1) - edge
            vc.addVertex(m, ax - sx, ay - sy, az - sz).setColor(bright, bright, bright, 0f);
            vc.addVertex(m, bx - sx, by - sy, bz - sz).setColor(bright, bright, bright, 0f);
            vc.addVertex(m, bx, by, bz).setColor(bright, bright, bright, 1f);
            vc.addVertex(m, ax, ay, az).setColor(bright, bright, bright, 1f);
            vc.addVertex(m, ax, ay, az).setColor(bright, bright, bright, 1f);
            vc.addVertex(m, bx, by, bz).setColor(bright, bright, bright, 1f);
            vc.addVertex(m, bx + sx, by + sy, bz + sz).setColor(bright, bright, bright, 0f);
            vc.addVertex(m, ax + sx, ay + sy, az + sz).setColor(bright, bright, bright, 0f);
        }
    }

    // ---- the pack's sky flash (uniform rtbridgeLightning, MatrixUniformsMixin) ----------------------------

    private static final org.joml.Vector4f uniform = new org.joml.Vector4f();

    /** The nearest bolt now: xyz = strike point relative to the camera, w = flash brightness (0: none). */
    public static org.joml.Vector4f uniform() {
        uniform.set(0f, 0f, 0f, 0f);
        net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
        if (mc.level == null) return uniform;
        Vec3 cp = mc.gameRenderer.mainCamera().position();
        long now = System.nanoTime();
        double bestDist = Double.MAX_VALUE;
        synchronized (bolts) {
            for (Bolt b : bolts.values()) {
                if (now - b.lastSeen > 150_000_000L) continue;
                double d = cp.distanceToSqr(b.x, b.y, b.z);
                if (d >= bestDist) continue;
                bestDist = d;
                uniform.set((float) (b.x - cp.x), (float) (b.y - cp.y), (float) (b.z - cp.z), flash(b, now));
            }
        }
        return uniform;
    }

    // ---- light (RtGiPass) --------------------------------------------------------------------------------

    /** True while a bolt is on screen or was a moment ago. */
    static boolean active() {
        long now = System.nanoTime();
        synchronized (bolts) {
            for (Bolt b : bolts.values()) if (now - b.lastSeen < 150_000_000L) return true;
        }
        return false;
    }

    /**
     * The nearest bolt's light into {@code dst} (room for {@link #LIGHTS} records of {@link HeldLights#RECORD_BYTES}),
     * TLAS space; returns how many.
     */
    static int collect(long dst, int originX, int originY, int originZ, Vec3 camera) {
        float strength = DlssConfig.instance().rtLightning;
        if (strength <= 0f) return 0;
        long now = System.nanoTime();
        Bolt best = null;
        double bestDist = Double.MAX_VALUE;
        synchronized (bolts) {
            for (Bolt b : bolts.values()) {
                if (now - b.lastSeen > 150_000_000L) continue;
                double d = camera.distanceToSqr(b.x, b.y, b.z);
                if (d < bestDist) {
                    bestDist = d;
                    best = b;
                }
            }
        }
        if (best == null || best.path == null) return 0;
        float[] p = best.path;
        int n = p.length / 3;
        if (n < 2) return 0;
        float f = flash(best, now);
        int count = 0;
        for (int i = 0; i < LIGHTS; i++) {
            int i0 = i * (n - 1) / LIGHTS, i1 = (i + 1) * (n - 1) / LIGHTS;
            if (i1 <= i0) continue;
            long r = dst + (long) count * HeldLights.RECORD_BYTES;
            MemoryUtil.memPutFloat(r, (float) (best.x - originX + p[i0 * 3]));
            MemoryUtil.memPutFloat(r + 4, (float) (best.y - originY + p[i0 * 3 + 1]));
            MemoryUtil.memPutFloat(r + 8, (float) (best.z - originZ + p[i0 * 3 + 2]));
            MemoryUtil.memPutInt(r + 12, 2);
            MemoryUtil.memPutFloat(r + 16, COLOUR_R);
            MemoryUtil.memPutFloat(r + 20, COLOUR_G);
            MemoryUtil.memPutFloat(r + 24, COLOUR_B);
            MemoryUtil.memPutFloat(r + 28, LIGHT_STRENGTH * strength * f);
            MemoryUtil.memPutFloat(r + 32, (float) (best.x - originX + p[i1 * 3]));
            MemoryUtil.memPutFloat(r + 36, (float) (best.y - originY + p[i1 * 3 + 1]));
            MemoryUtil.memPutFloat(r + 40, (float) (best.z - originZ + p[i1 * 3 + 2]));
            for (int k = 44; k < 64; k += 4) MemoryUtil.memPutInt(r + k, 0);
            count++;
        }
        return count;
    }
}
