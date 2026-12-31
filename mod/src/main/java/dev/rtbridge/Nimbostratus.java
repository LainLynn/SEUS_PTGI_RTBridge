package dev.rtbridge;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;

/**
 * Uniform rtbridgeNimbus for the pack's rain layer (lib/Nimbostratus.inc): 0 = none .. 1 = closed over the whole sky.
 * Closes over the last part of the {@link CloudBuildUp} before the rain ({@link WeatherForecast}; where the rain can not
 * be foreseen, within half a minute of its start) and breaks up afterwards.
 * <p>
 * A thunderstorm has a tower ({@link StormCell}) among broken clouds instead, which the layer would hide: it opens when
 * a storm is near and closes again if the rain outlasts the thunder. Without the tower it rains from the layer then too.
 */
public final class Nimbostratus {
    private static final double RISE_SECONDS = 35.0, FALL_SECONDS = 90.0;
    private static final double STORM_NEAR = 120.0 * 20.0; // ticks
    private static final double SHARE = 0.6; // of the build-up, its last part
    private static double value;
    private static long last;
    private static ClientLevel lastLevel;

    private Nimbostratus() {
    }

    public static float uniform() {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        long now = System.nanoTime();
        double dt = Math.min((now - last) / 1e9, 0.25);
        last = now;
        if (level == null || !level.canHaveWeather()) {
            lastLevel = null;
            value = 0.0;
            return 0f;
        }
        double target = target(WeatherForecast.read(mc, level), level.getRainLevel(1f) > 0.2f,
                PackOptions.number("RAIN_BUILDUP", 4f) * 60.0 * 20.0 * SHARE, StormCell.enabled());
        if (level != lastLevel) {
            lastLevel = level;
            value = target; // joined: the sky as it should be by now
        } else if (!mc.isPaused()) {
            value = target > value ? Math.min(target, value + dt / RISE_SECONDS) : Math.max(target, value - dt / FALL_SECONDS);
        }
        return (float) value;
    }

    /** @param lead ticks before the rain in which the layer closes */
    static double target(WeatherForecast forecast, boolean raining, double lead, boolean tower) {
        int storm = forecast.toStorm(), rain = forecast.toRain();
        // (rain that begins as a storm never gets the layer)
        if (tower && storm >= 0 && (storm < STORM_NEAR || storm == rain)) return 0.0;
        if (raining || rain == 0) return 1.0;
        return rain < 0 || lead <= 0.0 ? 0.0 : Math.max(0.0, 1.0 - rain / lead);
    }
}
