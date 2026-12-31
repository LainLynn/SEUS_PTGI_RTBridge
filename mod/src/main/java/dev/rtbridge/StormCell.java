package dev.rtbridge;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector4f;

import java.util.SplittableRandom;

/**
 * The thunderstorm's cumulonimbus for the pack's volumetric clouds (lib/StormCell.inc draws it): one tower that grows
 * upwind a few minutes before a storm ({@link WeatherForecast}), drifts in, stands over the player while it thunders
 * and moves off, dissolving, afterwards. Where the storm can not be foreseen (multiplayer) it grows overhead when the
 * thunder starts.
 * <p>
 * It always moves the way the wind blows now, like the other clouds (Living Wind turns by tens of degrees within a
 * minute), at most {@link #STEER} off it towards the player. What gets it there is its speed: fast while the wind
 * brings it closer, a crawl while it would carry it away (simulated with Living Wind's turning: over the player when
 * the storm starts in 84 % of the cases, else nearby).
 * <p>
 * Uniforms (MatrixUniformsMixin; all zero without a storm):
 * rtbridgeStorm = tower axis x, z relative to the camera, growth 0..1 (height, then the anvil), presence 0..1;
 * rtbridgeStormDir = direction of the anvil x, z (turns after the wind slowly), noise seed, age in seconds (boiling);
 * rtbridgeStormMove = velocity x, z in blocks/s, 1 while a flash changes the picture, 0;
 * rtbridgeStormFlash = lightning inside the tower: xyz relative to the camera, brightness.
 */
public final class StormCell {
    // at STORM_SIZE 1; all x the size (a life-size storm this fast still looks slow, and a day lasts 20 minutes here)
    private static final double FARTHEST = 4000.0, SPEED = 14.6, TOP_SPEED = 25.0; // blocks, blocks/s
    private static final double STEER = Math.toRadians(15.0), ANVIL_TURN = Math.toRadians(0.15); // rad, rad/s
    private static final double OVERHEAD = 500.0, LOST = 7000.0; // blocks
    private static final double LEAVE_SECONDS = 120.0;
    private static final SplittableRandom random = new SplittableRandom();

    private static boolean active, leaving;
    private static double x, z, anvil; // tower axis; direction of the anvil (rad)
    private static boolean spent; // its storm is over (or called off): it leaves, even if the next one is due already
    private static double lastRemaining, otherSeconds;
    private static boolean lost; // the player travelled far away: it fades, a new one may grow
    private static double growth, growSeconds, presence, age, seed;
    private static double velX, velZ, speedNow;
    private static long last;
    private static ClientLevel lastLevel;

    private static boolean enabled;
    private static double leadSeconds, cloudBase, cloudSpeed, stormWind, size = 1.0;
    private static long optionsRead;

    private static double nextFlash, flashTime = 1e9, flashX, flashY, flashZ, flashPeak;
    private static final double[] pulses = new double[4];
    private static int pulseCount;
    private static double flashNow, flashRecent;

    private static final Vector4f storm = new Vector4f(), dir = new Vector4f(), move = new Vector4f(), flash = new Vector4f();

    private StormCell() {
    }

    /** Whether the pack draws the tower (so the rest of the sky stays broken until it is near). */
    static boolean enabled() {
        long now = System.nanoTime();
        if (optionsRead == 0L || now - optionsRead > 500_000_000L) {
            optionsRead = now;
            enabled = PackOptions.flag("VOLUMETRIC_CLOUDS") && PackOptions.flag("STORM_TOWER");
            size = Math.max(1.0, PackOptions.number("STORM_SIZE", 1f));
            // (a big one is seen coming for longer: x 1.5 at life size)
            leadSeconds = Math.max(PackOptions.number("RAIN_BUILDUP", 4f), 3f) * 60.0 * (1.0 + (size - 1.0) / 6.0);
            cloudBase = PackOptions.number("VOLUMETRIC_CLOUD_HEIGHT", 940f);
            // the pack's clouds (lib/CloudMotion.inc): blocks/s per wind strength
            cloudSpeed = 15.0 * PackOptions.number("WIND_STRENGTH", 1f) * PackOptions.number("CLOUD_SPEED", 1f);
            stormWind = PackOptions.flag("WIND_WEATHER") ? PackOptions.number("WIND_STORM", 2.5f) - 1.0 : 0.0;
        }
        return enabled;
    }

    private static void update() {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        long now = System.nanoTime();
        double dt = Math.min((now - last) / 1e9, 0.25);
        last = now;
        if (level == null || !enabled() || !level.canHaveWeather()) {
            active = false;
            lastLevel = null;
            return;
        }
        boolean joined = level != lastLevel;
        if (joined) {
            lastLevel = level;
            active = false;
        }
        if (mc.isPaused()) {
            velX = velZ = 0.0;
            return;
        }
        Vec3 cam = mc.gameRenderer.mainCamera().position();
        int ticks = WeatherForecast.read(mc, level).toStorm();
        double remaining = ticks < 0 ? -1.0 : ticks / 20.0;
        boolean coming = remaining >= 0.0 && remaining <= leadSeconds;

        if (!active) {
            if (!coming) return;
            spawn(cam, remaining, joined);
        }
        double dx = cam.x - x, dz = cam.z - z, far = Math.sqrt(dx * dx + dz * dz);
        lost |= far > LOST * size;
        // the countdown only runs down: when it jumps up, it is another storm's, which gets a tower of its own
        // (for a second: the server may be changing the numbers while they are read)
        if (!coming || remaining > lastRemaining + 10.0) {
            otherSeconds += dt;
            spent |= otherSeconds > 1.0;
        } else {
            otherSeconds = 0.0;
            lastRemaining = remaining;
        }
        leaving = spent || lost;

        Vector4f w = Wind.now();
        double wx = w.x + w.z * stormWind, wz = w.y + w.w * stormWind;
        double heading = Math.atan2(wz, wx), clouds = Math.sqrt(wx * wx + wz * wz) * cloudSpeed, speed;
        if (leaving) {
            speed = Math.max(clouds, SPEED * size);
            presence -= dt / (lost ? 20.0 : coming ? 40.0 : LEAVE_SECONDS); // (making room for the next one)
            if (presence <= 0.0) {
                active = false;
                return;
            }
        } else {
            double off = angle(Math.atan2(dz, dx) - heading);
            double steer = STEER * Math.min(1.0, far / (OVERHEAD * size));
            heading += Math.max(-steer, Math.min(steer, off));
            double closing = Math.cos(angle(Math.atan2(dz, dx) - heading));
            double crawl = Math.min(clouds, 3.0) * 0.3;
            speed = crawl;
            if (closing > 0.2)
                speed = Math.max(crawl, Math.min(TOP_SPEED * size, far / Math.max(remaining, 40.0) / Math.max(closing, 0.3)));
            if (far < OVERHEAD * size) speed = Math.min(speed, Math.max(clouds, crawl));
            presence = Math.min(1.0, presence + dt / 15.0);
            growth = Math.min(1.0, growth + dt / growSeconds);
        }
        // (no jerks where the rules above change)
        double ease = 1.0 - Math.exp(-dt / 3.0);
        speedNow += (speed - speedNow) * ease;
        velX = Math.cos(heading) * speedNow;
        velZ = Math.sin(heading) * speedNow;
        x += velX * dt;
        z += velZ * dt;
        double turn = ANVIL_TURN * dt;
        anvil += Math.max(-turn, Math.min(turn, angle(heading - anvil)));
        age += dt;
        flashes(dt, remaining == 0.0);
    }

    private static void spawn(Vec3 cam, double remaining, boolean joined) {
        active = true;
        lost = spent = false;
        lastRemaining = remaining;
        otherSeconds = 0.0;
        Vector4f w = Wind.now();
        anvil = Math.atan2(w.y + w.w * stormWind, w.x + w.z * stormWind);
        speedNow = size * Math.min(SPEED, FARTHEST / Math.max(remaining, 1.0));
        x = cam.x - Math.cos(anvil) * speedNow * remaining;
        z = cam.z - Math.sin(anvil) * speedNow * remaining;
        growSeconds = Math.max(20.0, remaining * 0.5);
        growth = presence = 0.0;
        if (joined) { // the sky as it should be by now
            growSeconds = leadSeconds * 0.5;
            growth = Math.min(1.0, (leadSeconds - remaining) / growSeconds);
            presence = 1.0;
        }
        age = 0.0;
        seed = random.nextDouble();
        nextFlash = 3.0;
        flashTime = 1e9;
        flashNow = flashRecent = 0.0;
    }

    /** An angle's equal within -pi..pi. */
    private static double angle(double a) {
        return Math.IEEEremainder(a, Math.PI * 2.0);
    }

    /** Lightning inside the cloud: every few seconds a flash of two to four pulses somewhere in the grown tower. */
    private static void flashes(double dt, boolean storming) {
        flashTime += dt;
        nextFlash -= dt;
        if (nextFlash <= 0.0 && growth > 0.7 && presence > 0.5) {
            nextFlash = 0.8 - Math.log(1.0 - random.nextDouble()) * (storming ? 4.0 : 6.0);
            flashTime = 0.0;
            flashPeak = 0.25 + 0.55 * random.nextDouble();
            double a = random.nextDouble() * Math.PI * 2.0, r = 420.0 * size * Math.sqrt(random.nextDouble());
            flashX = Math.cos(a) * r;
            flashZ = Math.sin(a) * r;
            flashY = (400.0 + 1600.0 * random.nextDouble()) * size;
            pulseCount = 2 + random.nextInt(3);
            double t = 0.0;
            for (int i = 0; i < pulseCount; i++) {
                pulses[i] = t;
                t += 0.06 + 0.16 * random.nextDouble();
            }
        }
        double f = 0.0;
        if (flashTime < 2.0)
            for (int i = 0; i < pulseCount; i++)
                if (flashTime >= pulses[i]) f = Math.max(f, Math.exp(-(flashTime - pulses[i]) / 0.09) * (i == 0 ? 1.0 : 0.75));
        flashNow = f < 0.01 ? 0.0 : f * flashPeak;
        flashRecent = flashNow > 0.0 ? 1.0 : Math.max(0.0, flashRecent - dt / 0.4);
    }

    public static Vector4f storm() {
        update();
        if (!active) return storm.set(0f);
        Vec3 cam = Minecraft.getInstance().gameRenderer.mainCamera().position();
        return storm.set((float) (x - cam.x), (float) (z - cam.z), (float) growth, (float) presence);
    }

    public static Vector4f direction() {
        return active ? dir.set((float) Math.cos(anvil), (float) Math.sin(anvil), (float) seed, (float) age) : dir.set(1f, 0f, 0f, 0f);
    }

    public static Vector4f movement() {
        boolean bolt = active && Lightning.uniform().w > 0f;
        return active ? move.set((float) velX, (float) velZ, bolt ? 1f : (float) flashRecent, 0f) : move.set(0f);
    }

    public static Vector4f flash() {
        if (!active) return flash.set(0f);
        Vec3 cam = Minecraft.getInstance().gameRenderer.mainCamera().position();
        // a real bolt lights the cloud it comes from
        Vector4f bolt = Lightning.uniform();
        if (bolt.w > flashNow) return flash.set(bolt.x, (float) (cloudBase + 350.0 * size - cam.y), bolt.z, bolt.w);
        return flash.set((float) (x + flashX - cam.x), (float) (cloudBase + flashY - cam.y),
                (float) (z + flashZ - cam.z), (float) flashNow);
    }
}
