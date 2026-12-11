package dev.rtbridge;

import net.fabricmc.loader.api.FabricLoader;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Living Wind (either edition: livingwind or livingwind_client) as the source of {@link Wind}.
 * <p>
 * Only its public client API (com.macatmovie.livingwind.api.ClientWindApi, same class and methods in both editions)
 * is used, looked up at runtime: no compile-time dependency, and nothing of Living Wind is loaded when it is absent.
 * Any lookup or call failure switches the compat off for the session (logged once) and RTBridge's own wind takes over.
 * <p>
 * Living Wind's vectors already point the way the wind blows (x, z in blocks) and already contain its weather
 * (rain / thunder / pre-storm fronts) and gusts, so {@link Wind} reports them as the calm part with no storm part.
 */
final class LivingWindCompat {
    private static final boolean PRESENT = FabricLoader.getInstance().isModLoaded("livingwind")
            || FabricLoader.getInstance().isModLoaded("livingwind_client");
    private static MethodHandle hasWindState, globalStrength, directionDegrees, windXAt, windZAt;
    private static boolean resolved, failed;

    private LivingWindCompat() {
    }

    static boolean present() {
        return PRESENT;
    }

    private static boolean resolve() {
        if (resolved) return !failed;
        resolved = true;
        try {
            Class<?> api = Class.forName("com.macatmovie.livingwind.api.ClientWindApi");
            MethodHandles.Lookup l = MethodHandles.publicLookup();
            MethodType f = MethodType.methodType(float.class);
            MethodType fAt = MethodType.methodType(float.class, double.class, double.class, double.class);
            hasWindState = l.findStatic(api, "hasWindState", MethodType.methodType(boolean.class));
            globalStrength = l.findStatic(api, "globalStrength", f);
            directionDegrees = l.findStatic(api, "directionDegrees", f);
            windXAt = l.findStatic(api, "windXAt", fAt);
            windZAt = l.findStatic(api, "windZAt", fAt);
            RTBridge.LOGGER.info("[RTBridge] Living Wind found: it drives the shader pack's wind (clouds, rain)");
        } catch (Throwable t) {
            fail(t);
        }
        return !failed;
    }

    private static void fail(Throwable t) {
        failed = true;
        RTBridge.LOGGER.warn("[RTBridge] Living Wind's ClientWindApi is not usable ({}): using RTBridge's own wind", t.toString());
    }

    /**
     * Reads the wind into out: [0..1] the dimension-wide wind (strength x direction, for clouds; at least
     * minStrength so clouds never stop dead), [2..3] the wind at x, y, z (altitude + biome, no shelter: for rain).
     * Returns false when Living Wind has no wind state (yet), is absent or failed.
     */
    static boolean read(double x, double y, double z, double minStrength, double[] out) {
        if (!PRESENT || failed || !resolve()) return false;
        try {
            if (!(boolean) hasWindState.invokeExact()) return false;
            double s = Math.max((float) globalStrength.invokeExact(), minStrength);
            double a = Math.toRadians((float) directionDegrees.invokeExact());
            // Living Wind's convention: 0 deg = toward +Z (south), 90 = toward -X (west)
            out[0] = -Math.sin(a) * s;
            out[1] = Math.cos(a) * s;
            out[2] = (float) windXAt.invokeExact(x, y, z);
            out[3] = (float) windZAt.invokeExact(x, y, z);
            for (double v : out) if (!Double.isFinite(v)) return false;
            return true;
        } catch (Throwable t) {
            fail(t);
            return false;
        }
    }
}
