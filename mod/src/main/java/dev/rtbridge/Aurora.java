package dev.rtbridge;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector4f;

/**
 * Uniform rtbridgeAurora for the pack's polar lights (lib/Aurora.inc): x = visibility (0..1, before the pack's own
 * fade with the sun's height), y = activity (0 quiet green arcs .. 1 a strong display: lower, overhead, red tops and
 * violet lower edges), z = animation time (s, game time: it pauses with the game), w = the night's pattern seed.
 *
 * Whether a night has an aurora is a roll seeded by the world (its hashed biome seed) and the night's number, so the
 * same night always gives the same answer, after a reload too. The chance per night is the pack option
 * AURORA_FREQUENCY (percent). A night's display waxes and wanes over minutes and may have one brief outburst (a
 * substorm). It shows only where it snows (cold biomes, mountain tops): the share of snowy places on a grid around the
 * camera, eased over a few seconds, so crossing a biome border fades it rather than switching it. Overcast (rain or
 * snowfall) hides it.
 */
public final class Aurora {
    private static final Vector4f value = new Vector4f();
    private static double share, shareTarget;
    private static long last, lastSample;
    private static Object seedFor;
    private static long worldSeed;
    private static long lastNight = Long.MIN_VALUE;
    private static float frequency = 17f;

    private Aurora() {
    }

    public static Vector4f uniform() {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || !level.dimensionType().hasSkyLight()) {
            last = 0L;
            share = 0.0;
            return value.set(0f, 0f, 0f, 0f);
        }
        long now = System.nanoTime();
        double dt = last == 0L ? 1e9 : (now - last) / 1e9;
        last = now;
        float pt = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);

        // where it snows around the camera: a 5 x 5 grid, 48 blocks apart, at the camera's height
        Vec3 cam = mc.gameRenderer.mainCamera().position();
        if (now - lastSample > 500_000_000L || lastSample == 0L) {
            lastSample = now;
            int snowy = 0;
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
            for (int i = -2; i <= 2; i++) for (int k = -2; k <= 2; k++) {
                pos.set(cam.x + i * 48, cam.y, cam.z + k * 48);
                if (level.getBiome(pos).value().getPrecipitationAt(pos, level.getSeaLevel()) == Biome.Precipitation.SNOW) snowy++;
            }
            shareTarget = snowy / 25.0;
        }
        double ease = 1.0 - Math.exp(-Math.min(dt, 1.0) / 4.0); // ~4 s
        share = dt > 10.0 ? shareTarget : share + (shareTarget - share) * ease;

        // this night: night n runs from clock time 12000 + 24000 n (dusk) to the next dusk
        long clock = level.getOverworldClockTime();
        long night = Math.floorDiv(clock - 12000L, 24000L);
        double intoNight = clock - 12000.0 - night * 24000.0 + pt; // ticks since dusk
        if (night != lastNight) { // (read once a night: the option menu changes it rarely)
            lastNight = night;
            frequency = packOption("AURORA_FREQUENCY", 17f);
        }
        long seed = seed(level) ^ night * 0x9E3779B97F4A7C15L;
        float vis = 0f, act = 0f;
        if (rand(seed, 0) * 100.0 < frequency) {
            double strength = 0.3 + 0.7 * Math.pow(rand(seed, 1), 2.0); // mostly modest, now and then strong
            // waxes and wanes: smooth noise with a ~1 minute (1200 ticks) step
            double x = intoNight / 1200.0;
            long i0 = (long) Math.floor(x);
            double f = x - i0, u = f * f * (3.0 - 2.0 * f);
            double wave = rand(seed, 100 + i0) * (1.0 - u) + rand(seed, 101 + i0) * u;
            // one outburst (substorm) on most nights, stronger nights more likely: ~1.5 minutes, around its peak
            double burst = 0.0;
            if (rand(seed, 2) < 0.4 + 0.6 * strength) {
                double peak = 2000.0 + 8000.0 * rand(seed, 3), d = (intoNight - peak) / 1800.0;
                burst = Math.exp(-d * d);
            }
            vis = (float) Math.min(1.0, strength * (0.35 + 0.65 * wave) + burst * 0.6);
            act = (float) Math.min(1.0, strength * 0.75 + burst * 0.5);
        }
        float overcast = level.getRainLevel(pt);
        vis *= (float) (share * (1.0 - overcast));
        double time = ((level.getLevelData().getGameTime() % 1_200_000L) + pt) / 20.0;
        return value.set(vis, act, (float) time, (float) Math.floor(rand(seed, 4) * 1000.0));
    }

    /** The world's hashed biome seed (the same for everyone on a server), with the dimension mixed in. */
    private static long seed(ClientLevel level) {
        if (seedFor != level) {
            seedFor = level;
            long s = 0L;
            try {
                java.lang.reflect.Field f = net.minecraft.world.level.biome.BiomeManager.class.getDeclaredField("biomeZoomSeed");
                f.setAccessible(true);
                s = f.getLong(level.getBiomeManager());
            } catch (ReflectiveOperationException | RuntimeException e) {
                RTBridge.LOGGER.warn("[RTBridge] Aurora: no world seed ({}), nights roll the same in every world", e.toString());
            }
            worldSeed = s ^ level.dimension().identifier().toString().hashCode();
        }
        return worldSeed;
    }

    /** A number in [0, 1) from a seed and a stream (splitmix64). */
    private static double rand(long seed, long stream) {
        long z = seed + stream * 0xBF58476D1CE4E5B9L + 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        z ^= z >>> 31;
        return (z >>> 11) * 0x1.0p-53;
    }

    private static float packOption(String name, float fallback) {
        try {
            return net.irisshaders.iris.Iris.getCurrentPack()
                    .map(pack -> Float.parseFloat(pack.getShaderPackOptions().getOptionValues().getStringValueOrDefault(name).trim()))
                    .orElse(fallback);
        } catch (RuntimeException e) {
            return fallback;
        }
    }
}
