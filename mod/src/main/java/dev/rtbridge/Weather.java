package dev.rtbridge;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector4f;

/**
 * Uniform rtbridgeWeather for the pack's precipitation fog: x = how much it rains or snows where the camera is (0..1:
 * the rain level, 0 in biomes without precipitation), y = snow (0 rain .. 1 snow), z = thunder (0..1), w = 1 in a
 * dimension with weather. Snow or rain is decided like the mod's GPU rain (RtRainPass): the biome's precipitation at
 * the camera, which follows the temperature (snow higher up). Biome changes ease over a few seconds, so walking over a
 * border does not switch the fog at once.
 */
public final class Weather {
    private static final Vector4f value = new Vector4f();
    private static double present, snow;
    private static long last;

    private Weather() {
    }

    /** The value the last uniform() call gave (this frame's, once the pack's uniforms are set). */
    static Vector4f current() {
        return value;
    }

    public static Vector4f uniform() {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || !level.dimensionType().hasSkyLight()) {
            last = 0L;
            present = snow = 0.0;
            return value.set(0f, 0f, 0f, 0f);
        }
        long now = System.nanoTime();
        double dt = last == 0L ? 1e9 : (now - last) / 1e9;
        last = now;
        Vec3 cam = mc.gameRenderer.mainCamera().position();
        BlockPos pos = BlockPos.containing(cam);
        Biome.Precipitation p = level.getBiome(pos).value().getPrecipitationAt(pos, level.getSeaLevel());
        double targetPresent = p == Biome.Precipitation.NONE ? 0.0 : 1.0;
        double targetSnow = p == Biome.Precipitation.SNOW ? 1.0 : p == Biome.Precipitation.RAIN ? 0.0 : snow;
        double ease = 1.0 - Math.exp(-Math.min(dt, 1.0) / 3.0); // ~3 s
        present += (targetPresent - present) * ease;
        snow += (targetSnow - snow) * ease;
        float rain = level.getRainLevel(1f), thunder = level.getThunderLevel(1f);
        return value.set((float) (rain * present), (float) snow, thunder, 1f);
    }
}
