package dev.rtbridge;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.saveddata.WeatherData;

/**
 * When it will rain and storm, from the integrated server's countdowns (ServerLevel.advanceWeatherCycle). On a
 * multiplayer server only the weather now is known. Read from the render thread; the plain ints may be a tick old.
 *
 * @param toRain  ticks until it rains, 0 = it does, -1 = not known / not coming
 * @param toStorm ticks until rain and thunder are on together, likewise
 */
record WeatherForecast(int toRain, int toStorm) {
    // the shortest times ServerLevel draws
    private static final int MIN_RAIN = 12000, MIN_THUNDER = 3600;

    static WeatherForecast read(Minecraft mc, ClientLevel level) {
        IntegratedServer server = mc.getSingleplayerServer();
        ServerLevel world = server == null ? null : server.getLevel(level.dimension());
        if (world == null) {
            boolean rain = level.getRainLevel(1f) > 0.2f;
            return new WeatherForecast(rain ? 0 : -1, rain && level.getThunderLevel(1f) > 0.2f ? 0 : -1);
        }
        WeatherData w = world.getWeatherData();
        boolean raining = w.isRaining(), thundering = w.isThundering();
        boolean advances = world.getGameRules().get(GameRules.ADVANCE_WEATHER);
        return forecast(w.getClearWeatherTime(), w.getRainTime(), w.getThunderTime(), raining, thundering, advances);
    }

    static WeatherForecast forecast(int clearTime, int rainTime, int thunderTime, boolean raining, boolean thundering, boolean advances) {
        if (!advances) return new WeatherForecast(raining ? 0 : -1, raining && thundering ? 0 : -1); // the countdowns stand still
        // a /weather clear time runs out first, then both start at once
        if (clearTime > 0) return new WeatherForecast(clearTime, clearTime);
        // (a time of 0 is not drawn yet)
        int toRain = raining ? 0 : rainTime > 0 ? rainTime : -1;
        if (toRain < 0) return new WeatherForecast(-1, -1);
        int rainEnds = raining && rainTime > 0 ? rainTime : toRain + MIN_RAIN;
        int toStorm = -1;
        if (thundering) {
            int thunderEnds = thunderTime > 0 ? thunderTime : MIN_THUNDER;
            if (raining || thunderEnds > toRain) toStorm = toRain;
        } else if (thunderTime > 0) {
            if (thunderTime > toRain) {
                if (thunderTime < rainEnds) toStorm = thunderTime;
            } else if (toRain - thunderTime < MIN_THUNDER) {
                toStorm = toRain;
            }
        }
        return new WeatherForecast(toRain, toStorm);
    }
}
