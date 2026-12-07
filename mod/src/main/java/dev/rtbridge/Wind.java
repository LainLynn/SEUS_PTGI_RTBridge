package dev.rtbridge;

import net.minecraft.client.Minecraft;
import org.joml.Vector4f;

import java.util.SplittableRandom;

/**
 * One wind for the pack's clouds and the mod's rain (Minecraft has none of its own).
 * <p>
 * Direction: wanders slowly (its turning rate is a damped random walk: tens of degrees over a few minutes). Strength
 * around 1 (a breeze; drifts between ~0.5 and ~1.5 over minutes) times gusts (seconds). The weather adds a storm part
 * in the same direction: rain level + thunder level / 2, times the same strength and gusts.
 * <p>
 * Uniforms (registered by MatrixUniformsMixin): rtbridgeWind = (calm wind, storm part) now, xz each;
 * rtbridgeWindDrift = their integrals over real time (what clouds move by: integrating keeps them from jumping when
 * the wind changes). The pack combines them with its options: calm + storm x (WIND_STORM - 1) when WIND_WEATHER is
 * on, times WIND_STRENGTH. The game being paused stops it.
 */
public final class Wind {
    private static final SplittableRandom random = new SplittableRandom();
    private static double angle, turn;
    private static double strength = 1.0, gust = 1.0;
    private static double calmX = 1.0, calmZ, stormX, stormZ;
    private static double driftCalmX, driftCalmZ, driftStormX, driftStormZ;
    private static long last;
    private static final Vector4f now = new Vector4f(), drift = new Vector4f();

    private Wind() {
    }

    private static synchronized void update() {
        long t = System.nanoTime();
        double dt = last == 0L ? 0.0 : Math.min((t - last) / 1e9, 0.25);
        last = t;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.isPaused() || dt <= 0.0) return;
        double sq = Math.sqrt(dt);
        // turning rate: damped random walk (rad/s); strength and gusts: mean-reverting noise
        turn += gauss() * 0.0015 * sq - turn * dt / 40.0; // typical turning ~0.4 deg/s
        angle += turn * dt;
        strength += (1.0 - strength) * dt / 120.0 + gauss() * 0.03 * sq;
        strength = Math.max(0.3, Math.min(1.8, strength));
        float rain = mc.level.getRainLevel(1f), thunder = mc.level.getThunderLevel(1f);
        double gustiness = 0.12 + 0.25 * rain + 0.15 * thunder;
        gust += (1.0 - gust) * dt / 3.0 + gauss() * gustiness * 0.8 * sq;
        gust = Math.max(0.3, Math.min(2.2, gust));
        double cx = Math.cos(angle), cz = Math.sin(angle), m = strength * gust;
        calmX = cx * m;
        calmZ = cz * m;
        double storm = rain + 0.5 * thunder;
        stormX = calmX * storm;
        stormZ = calmZ * storm;
        driftCalmX += calmX * dt;
        driftCalmZ += calmZ * dt;
        driftStormX += stormX * dt;
        driftStormZ += stormZ * dt;
    }

    private static double gauss() {
        return (random.nextDouble() + random.nextDouble() + random.nextDouble() - 1.5) * 2.0;
    }

    /** Uniform rtbridgeWind: calm wind xz, storm part xz (now). */
    public static Vector4f now() {
        update();
        synchronized (Wind.class) {
            return now.set((float) calmX, (float) calmZ, (float) stormX, (float) stormZ);
        }
    }

    /** Uniform rtbridgeWindDrift: the integrals of calm wind and storm part over time (seconds x wind). */
    public static Vector4f drift() {
        update();
        synchronized (Wind.class) {
            return drift.set((float) driftCalmX, (float) driftCalmZ, (float) driftStormX, (float) driftStormZ);
        }
    }

    /** The wind for the mod's rain: calm + storm x (storm factor - 1), x and z (before the pack's WIND_STRENGTH). */
    static synchronized double[] combined(boolean weather, double stormFactor) {
        double k = weather ? stormFactor - 1.0 : 0.0;
        return new double[]{calmX + stormX * k, calmZ + stormZ * k};
    }
}
