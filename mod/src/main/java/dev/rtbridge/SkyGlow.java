package dev.rtbridge;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

/**
 * Light pollution from the world's own lights, for the pack's night sky (lib/StarSky.inc: the sky's glow hides the
 * faint stars and the Milky Way).
 * <p>
 * Every terrain section of the ray traced scene (RtScene) brings its light sources: small ones (torches, lanterns:
 * the glow boxes) count 1 each, light-emitting blocks (glowstone, sea lanterns, lava...: the emitter records) their
 * block count, at most 4 per record. Each light counts by Minecraft's sky light where its light leaves (lights under
 * a roof or underground do not light up the sky): full at sky light 15, none at 7 or less. Small light sources are
 * not solid: the sky light at their own block. Light-emitting blocks are (sky light 0 inside): the brightest sky light
 * just outside their visible faces (a 4x4x4 group: the middle of each visible side, one block out).
 * The exposure is checked when the section enters the scene and again every few seconds (a roof built later, or sky
 * light the game had not worked out yet when the section loaded).
 * <p>
 * The sky glow then follows Walker's law (sky brightness ~ light output x distance^-2.5): lights within ~48 blocks
 * count fully at the zenith, farther ones fade, and also add a dome low over the horizon in their direction.
 * Uniform rtbridgeSkyGlow (smoothed over ~2 s): xy = direction of the horizon dome (world x, z), z = dome strength,
 * w = zenith glow; both in magnitude-0 star fluxes per steradian (the pack's StarSkyBackground units).
 */
public final class SkyGlow {
    /** Sky glow per light at the zenith (mag-0 fluxes per sr): ~30 lights around you = a rural sky (~21.3 mag/arcsec^2). */
    private static final float PER_LIGHT = 3.5f;
    private static final float NEAR = 48f, DOME_FAR = 400f;
    private static final long RECOMPUTE_NANOS = 250_000_000L;
    /** Lights per record: centre (section-relative), weight, face mask (-x +x -y +y -z +z; 0 = its own block), half size. */
    private static final int STRIDE = 8;
    /** Sections whose exposure is re-checked per recompute (round robin). */
    private static final int REFRESH_BATCH = 256;

    private static final class Entry {
        final int sx, sy, sz;
        final float[] lights;
        float x, y, z, power;

        Entry(int sx, int sy, int sz, float[] lights) {
            this.sx = sx;
            this.sy = sy;
            this.sz = sz;
            this.lights = lights;
        }
    }

    private static final Long2ObjectOpenHashMap<Entry> entries = new Long2ObjectOpenHashMap<>();
    private static long[] refreshKeys = new long[0];
    private static boolean keysDirty;
    private static int refreshCursor;
    private static final Vector4f value = new Vector4f();
    private static float targetX, targetZ, targetDome, targetZenith, curX, curZ, curDome, curZenith;
    private static long lastCompute, lastSmooth;

    private SkyGlow() {
    }

    /** Light records of a section being built (see STRIDE), or null without. */
    static float[] collect(ByteBuffer glowBoxes, int glowCount, ByteBuffer emitters) {
        int emitterCount = emitters != null ? emitters.capacity() / RtEmitters.RECORD_BYTES : 0;
        if (glowCount + emitterCount == 0) return null;
        float[] out = new float[(glowCount + emitterCount) * STRIDE];
        int o = 0;
        for (int i = 0; i < glowCount; i++, o += STRIDE) {
            long box = MemoryUtil.memAddress(glowBoxes) + i * 24L;
            out[o] = MemoryUtil.memGetFloat(box) + 0.5f;
            out[o + 1] = MemoryUtil.memGetFloat(box + 4) + 0.5f;
            out[o + 2] = MemoryUtil.memGetFloat(box + 8) + 0.5f;
            out[o + 3] = 1f;
            out[o + 4] = 0f; // not solid: its own block's sky light
            out[o + 5] = out[o + 6] = out[o + 7] = 0.5f;
        }
        for (int i = 0; i < emitterCount; i++, o += STRIDE) {
            long r = MemoryUtil.memAddress(emitters) + (long) i * RtEmitters.RECORD_BYTES;
            int faces = MemoryUtil.memGetInt(r) >>> 24 & 63;
            int box = MemoryUtil.memGetInt(r + 16), blocks = MemoryUtil.memGetInt(r + 20);
            float x0 = box & 31, y0 = (box >>> 5) & 31, z0 = (box >>> 10) & 31; // min corner
            float x1 = (box >>> 15) & 31, y1 = (box >>> 20) & 31, z1 = (box >>> 25) & 31; // max corner (exclusive)
            out[o] = (x0 + x1) * 0.5f;
            out[o + 1] = (y0 + y1) * 0.5f;
            out[o + 2] = (z0 + z1) * 0.5f;
            out[o + 3] = Math.min(Math.max(blocks, 1), 4);
            out[o + 4] = faces == 0 ? 63 : faces; // (no face recorded: try all sides)
            out[o + 5] = (x1 - x0) * 0.5f;
            out[o + 6] = (y1 - y0) * 0.5f;
            out[o + 7] = (z1 - z0) * 0.5f;
        }
        return out;
    }

    /** A section entered the scene (render thread). */
    static void put(long key, int sx, int sy, int sz, float[] lights) {
        if (lights == null) {
            if (entries.remove(key) != null) keysDirty = true;
            return;
        }
        Entry e = new Entry(sx, sy, sz, lights);
        if (entries.put(key, e) == null) keysDirty = true;
        evaluate(e);
    }

    static void remove(long key) {
        if (entries.remove(key) != null) keysDirty = true;
    }

    static void clear() {
        entries.clear();
        keysDirty = true;
    }

    private static final int[][] DIRS = {{-1, 0, 0}, {1, 0, 0}, {0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}};

    /** The section's light under the open sky: weights x exposure, and their centre. */
    private static void evaluate(Entry e) {
        Level level = Minecraft.getInstance().level;
        if (level == null) return;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        float power = 0f, cx = 0f, cy = 0f, cz = 0f;
        float[] l = e.lights;
        for (int i = 0; i < l.length; i += STRIDE) {
            float wx = e.sx * 16 + l[i], wy = e.sy * 16 + l[i + 1], wz = e.sz * 16 + l[i + 2];
            int faces = (int) l[i + 4], sky = 0;
            if (faces == 0) {
                sky = level.getBrightness(LightLayer.SKY, pos.set(Math.floor(wx), Math.floor(wy), Math.floor(wz)));
            } else {
                for (int f = 0; f < 6 && sky < 15; f++) {
                    if ((faces & 1 << f) == 0) continue;
                    int[] d = DIRS[f];
                    float px = wx + d[0] * (l[i + 5] + 0.5f), py = wy + d[1] * (l[i + 6] + 0.5f), pz = wz + d[2] * (l[i + 7] + 0.5f);
                    sky = Math.max(sky, level.getBrightness(LightLayer.SKY, pos.set(Math.floor(px), Math.floor(py), Math.floor(pz))));
                }
            }
            float w = l[i + 3] * Math.min(Math.max((sky - 7) / 8f, 0f), 1f);
            if (w <= 0f) continue;
            power += w;
            cx += wx * w;
            cy += wy * w;
            cz += wz * w;
        }
        e.power = power;
        if (power > 0f) {
            e.x = cx / power;
            e.y = cy / power;
            e.z = cz / power;
        }
    }

    /** Re-checks the next batch of sections' exposure (round robin over all with lights). */
    private static void refresh() {
        if (keysDirty) {
            refreshKeys = entries.keySet().toLongArray();
            keysDirty = false;
            if (refreshCursor >= refreshKeys.length) refreshCursor = 0;
        }
        int n = Math.min(REFRESH_BATCH, refreshKeys.length);
        for (int k = 0; k < n; k++) {
            if (refreshCursor >= refreshKeys.length) refreshCursor = 0;
            Entry e = entries.get(refreshKeys[refreshCursor++]);
            if (e != null) evaluate(e);
        }
    }

    private static void compute(Vec3 cam) {
        float zen = 0f, dx = 0f, dz = 0f;
        if (Minecraft.getInstance().level != null && Minecraft.getInstance().level.dimension() == Level.OVERWORLD) {
            refresh();
            for (Entry s : entries.values()) {
                if (s.power <= 0f) continue;
                float ox = (float) (s.x - cam.x), oz = (float) (s.z - cam.z);
                float d = (float) Math.sqrt(ox * ox + oz * oz) + 1e-3f;
                zen += s.power / (1f + (float) Math.pow(d / NEAR, 2.5));
                // far lights: a dome over the horizon towards them (none for the lights you stand among)
                float dome = s.power * (d / (d + NEAR)) / (1f + (float) Math.pow(d / DOME_FAR, 2.5));
                dx += dome * ox / d;
                dz += dome * oz / d;
            }
        }
        float len = (float) Math.sqrt(dx * dx + dz * dz);
        targetZenith = zen * PER_LIGHT;
        targetDome = len * PER_LIGHT;
        if (len > 1e-6f) {
            targetX = dx / len;
            targetZ = dz / len;
        }
    }

    /** Uniform rtbridgeSkyGlow (see the class comment). */
    public static Vector4f uniform() {
        long now = System.nanoTime();
        if (now - lastCompute >= RECOMPUTE_NANOS) {
            lastCompute = now;
            compute(Minecraft.getInstance().gameRenderer.mainCamera().position());
        }
        float dt = lastSmooth == 0L ? 1f : Math.min((now - lastSmooth) / 1e9f, 1f);
        lastSmooth = now;
        float a = 1f - (float) Math.exp(-dt / 2.0);
        curZenith += (targetZenith - curZenith) * a;
        curDome += (targetDome - curDome) * a;
        curX += (targetX - curX) * a;
        curZ += (targetZ - curZ) * a;
        float l = (float) Math.sqrt(curX * curX + curZ * curZ);
        return value.set(l > 1e-6f ? curX / l : 0f, l > 1e-6f ? curZ / l : 0f, curDome, curZenith);
    }
}
