package dev.rtbridge;

import net.caffeinemc.mods.sodium.api.config.ConfigEntryPoint;
import net.caffeinemc.mods.sodium.api.config.option.OptionImpact;
import net.caffeinemc.mods.sodium.api.config.structure.ConfigBuilder;
import net.caffeinemc.mods.sodium.api.config.structure.EnumOptionBuilder;
import net.caffeinemc.mods.sodium.api.config.structure.OptionGroupBuilder;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

/**
 * RTBridge page in Sodium's video settings (entrypoint "sodium:config_api_user"; only loaded when Sodium is present).
 * Values are written to rtbridge/config.properties when the user presses Apply; the mod picks them up within a second.
 * Turning DLSS / Ray Reconstruction themselves on stays in the shader pack's options.
 */
public final class SodiumOptions implements ConfigEntryPoint {
    enum SrPreset { DEFAULT, J, K, L, M }

    enum RrPreset { DEFAULT, D, E }

    enum FrameGeneration { OFF, ON, DLSS, FSR }

    enum ReflexMode { OFF, ON, BOOST }

    private static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath("rtbridge", path);
    }

    private static Component text(String s) {
        return Component.literal(s);
    }

    @Override
    public void registerConfigLate(ConfigBuilder builder) {
        DlssConfig config = DlssConfig.instance();

        OptionGroupBuilder dlss = builder.createOptionGroup().setName(text("DLSS"));
        dlss.addOption(builder.createBooleanOption(id("enabled"))
                .setName(text("RTBridge"))
                .setTooltip(text("Lets the mod run DLSS when the shader pack asks for it (the pack's \"DLSS\" option). "
                        + "Turn off to fall back without restarting; a DLSS-enabled pack then looks blocky."))
                .setImpact(OptionImpact.HIGH)
                .setDefaultValue(true)
                .setBinding(v -> config.enabled = v, () -> config.enabled)
                .setStorageHandler(config::save));
        dlss.addOption(builder.createEnumOption(id("preset"), SrPreset.class)
                .setName(text("Super Resolution model"))
                .setTooltip(text("DLSS Super Resolution preset. K is the most stable (least shimmer); "
                        + "M keeps more fine detail but shimmers more. Default lets NVIDIA pick."))
                .setElementNameProvider(EnumOptionBuilder.nameProviderFrom(text("Default"), text("J"), text("K"), text("L"), text("M")))
                .setDefaultValue(SrPreset.K)
                .setBinding(v -> config.setPreset(v.name()), () -> enumOf(SrPreset.class, config.presetName))
                .setStorageHandler(config::save));
        dlss.addOption(builder.createEnumOption(id("rr_preset"), RrPreset.class)
                .setName(text("Ray Reconstruction model"))
                .setTooltip(text("Model used when the shader pack's \"DLSS: Ray Reconstruction\" option is on."))
                .setElementNameProvider(EnumOptionBuilder.nameProviderFrom(text("Default"), text("D"), text("E")))
                .setDefaultValue(RrPreset.DEFAULT)
                .setBinding(v -> config.setRrPreset(v.name()), () -> enumOf(RrPreset.class, config.rrPresetName))
                .setStorageHandler(config::save));
        dlss.addOption(builder.createBooleanOption(id("entity_mask"))
                .setName(text("Entity anti-ghosting"))
                .setTooltip(text("Tells DLSS to trust the current frame on entities, players, the hand and fire "
                        + "(they have no motion vectors, so history would leave trails behind them)."))
                .setDefaultValue(true)
                .setBinding(v -> config.entityMask = v, () -> config.entityMask)
                .setStorageHandler(config::save));

        OptionGroupBuilder frames = builder.createOptionGroup().setName(text("Frame pacing"));
        frames.addOption(builder.createEnumOption(id("frame_generation"), FrameGeneration.class)
                .setName(text("Frame Generation"))
                .setTooltip(v -> text(switch (v) {
                    case OFF -> "No generated frames.";
                    case ON -> "Inserts a generated frame between real frames: NVIDIA DLSS on RTX 40 series and newer, "
                            + "AMD FSR 3.1 on other GPUs.";
                    case DLSS -> "NVIDIA DLSS Frame Generation only (RTX 40 series and newer; off on other GPUs).";
                    case FSR -> "AMD FSR 3.1 frame generation (any GPU; a bit more artifacting than DLSS).";
                }))
                .setElementNameProvider(EnumOptionBuilder.nameProviderFrom(text("Off"), text("On"), text("DLSS"), text("FSR")))
                .setImpact(OptionImpact.MEDIUM)
                .setDefaultValue(FrameGeneration.OFF)
                .setBinding(v -> config.frameGeneration = v.ordinal(), () -> FrameGeneration.values()[config.frameGeneration])
                .setStorageHandler(config::save));
        frames.addOption(builder.createEnumOption(id("reflex"), ReflexMode.class)
                .setName(text("NVIDIA Reflex"))
                .setTooltip(text("Lower input latency, especially with Frame Generation. Boost also keeps GPU clocks up."))
                .setElementNameProvider(EnumOptionBuilder.nameProviderFrom(text("Off"), text("On"), text("On + Boost")))
                .setDefaultValue(ReflexMode.OFF)
                .setBinding(v -> config.reflex = v.ordinal(), () -> ReflexMode.values()[config.reflex])
                .setStorageHandler(config::save));

        frames.addOption(builder.createBooleanOption(id("frame_warp"))
                .setName(text("Frame Warp (Reflex 2)"))
                .setTooltip(text("Turns each frame to the newest mouse position just before it is shown, so looking around "
                        + "feels faster than the frame rate. First person only, needs DLSS running. "
                        + "See Draw ahead and Hidden margin below for the edges of the picture."))
                .setImpact(OptionImpact.LOW)
                .setDefaultValue(false)
                .setBinding(v -> config.frameWarp = v, () -> config.frameWarp)
                .setStorageHandler(config::save));
        frames.addOption(builder.createIntegerOption(id("frame_warp_ahead"))
                .setName(text("Frame Warp: Draw ahead"))
                .setTooltip(text("Draws each frame from where the mouse should point by the time it is shown, so Frame Warp has less "
                        + "to correct. Lower: more stretching at the edges while turning. Higher: overshoots when you stop suddenly."))
                .setRange(0, 150, 5)
                .setValueFormatter(v -> text(v == 0 ? "Off" : v + "%"))
                .setDefaultValue(90)
                .setBinding(v -> config.frameWarpAhead = v / 100f, () -> Math.round(config.frameWarpAhead * 20f) * 5)
                .setStorageHandler(config::save));
        frames.addOption(builder.createIntegerOption(id("frame_warp_margin"))
                .setName(text("Frame Warp: Hidden margin"))
                .setTooltip(text("Renders the world this much wider than shown, so turning brings real picture into view at the edges "
                        + "instead of stretching them. Higher: cleaner edges, but a softer picture."))
                .setRange(0, 30, 1)
                .setValueFormatter(v -> text(v == 0 ? "Off" : v + "%"))
                .setDefaultValue(15)
                .setBinding(v -> config.frameWarpMargin = v, () -> config.frameWarpMargin)
                .setStorageHandler(config::save));

        OptionGroupBuilder debug = builder.createOptionGroup().setName(text("Diagnostics"));
        debug.addOption(builder.createBooleanOption(id("log_timing"))
                .setName(text("Log timings"))
                .setTooltip(text("Writes DLSS / Frame Generation GPU times and the presented frame rate to the log every 15 seconds."))
                .setDefaultValue(false)
                .setBinding(v -> config.logTiming = v, () -> config.logTiming)
                .setStorageHandler(config::save));

        builder.registerOwnModOptions()
                .setName("RTBridge")
                .addPage(builder.createOptionPage()
                        .setName(text("Settings"))
                        .addOptionGroup(dlss)
                        .addOptionGroup(frames)
                        .addOptionGroup(debug));
    }

    private static <E extends Enum<E>> E enumOf(Class<E> type, String name) {
        try {
            return Enum.valueOf(type, name.toUpperCase());
        } catch (IllegalArgumentException e) {
            return type.getEnumConstants()[0];
        }
    }
}
