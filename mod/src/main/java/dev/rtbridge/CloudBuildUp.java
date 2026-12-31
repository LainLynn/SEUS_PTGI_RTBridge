package dev.rtbridge;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;

/**
 * Uniform rtbridgeCloudBuildUp for the pack's clouds: 0 = fair weather .. 1 = rain is about to start (or falling).
 * Rises over the last RAIN_BUILDUP minutes (pack option) before the rain.
 * <p>
 * Minecraft decides the next rain long before with a countdown only the server knows ({@link WeatherForecast}); on a
 * multiplayer server the clouds only gather once it rains. {@code /weather clear 120s} counts down the
 * same way (rain and thunder start when it runs out), handy for testing.
 * <p>
 * The countdown can jump (commands, sleeping): the value then follows within ~20 s, and falls back over ~90 s, which
 * is also how the sky clears after rain.
 */
public final class CloudBuildUp {
    private static final double RISE_SECONDS = 20.0, FALL_SECONDS = 90.0;
    private static double value;
    private static long last;
    private static ClientLevel lastLevel;

    private CloudBuildUp() {
    }

    public static float uniform() {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || !level.canHaveWeather()) {
            lastLevel = null;
            value = 0.0;
            return 0f;
        }
        long now = System.nanoTime();
        double dt = Math.min((now - last) / 1e9, 0.25);
        last = now;
        double target = target(mc, level);
        if (level != lastLevel) {
            lastLevel = level;
            value = target; // joined: the sky as it should be by now
        } else if (!mc.isPaused()) {
            value = target > value ? Math.min(target, value + dt / RISE_SECONDS) : Math.max(target, value - dt / FALL_SECONDS);
        }
        return (float) (value * value * (3.0 - 2.0 * value));
    }

    private static double target(Minecraft mc, ClientLevel level) {
        double lead = PackOptions.number("RAIN_BUILDUP", 4f) * 60.0 * 20.0; // ticks
        if (lead <= 0.0) return 0.0;
        if (level.getRainLevel(1f) > 0.2f) return 1.0;
        WeatherForecast forecast = WeatherForecast.read(mc, level);
        int ticks = forecast.toRain();
        if (ticks == 0) return 1.0;
        if (ticks < 0) return 0.0;
        // rain that starts as a thunderstorm: the sky stays broken until the storm's tower is nearly overhead
        if (forecast.toStorm() == ticks && StormCell.enabled()) lead *= 0.3;
        return Math.max(0.0, 1.0 - ticks / lead);
    }
}
