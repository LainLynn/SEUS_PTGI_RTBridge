package dev.rtbridge;

import net.irisshaders.iris.Iris;

/**
 * Options of the current shader pack, as set by the user. Not cached: Iris can change values without reloading the pack
 * (its RealtimeSettings).
 */
final class PackOptions {
    private PackOptions() {
    }

    /** A number option: the user's value or the pack's default; {@code fallback} without a pack or such an option. */
    static float number(String name, float fallback) {
        try {
            return Iris.getCurrentPack()
                    .map(pack -> Float.parseFloat(pack.getShaderPackOptions().getOptionValues().getStringValueOrDefault(name).trim()))
                    .orElse(fallback);
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    /** An on / off option; off without a pack or such an option. */
    static boolean flag(String name) {
        try {
            return Iris.getCurrentPack()
                    .map(pack -> {
                        var values = pack.getShaderPackOptions().getOptionValues();
                        // (an option Iris does not know: off; getBooleanValueOrDefault would say true, with a warning
                        // in the log every call)
                        return values.getOptionSet().isBooleanOption(name) && values.getBooleanValueOrDefault(name);
                    }).orElse(false);
        } catch (RuntimeException e) {
            return false;
        }
    }
}
