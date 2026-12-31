package dev.rtbridge;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.Properties;
import java.util.regex.Matcher;
import net.irisshaders.iris.Iris;
import net.minecraft.client.Minecraft;

/** rtbridge/config.properties, re-read automatically when the file changes (no restart needed). */
final class DlssConfig {
    private static final String DEFAULTS = """
            # RTBridge settings. Saved changes apply within about a second, no restart needed.
            # DLSS itself and Ray Reconstruction are switched on in the shader pack's options.
            enabled=true

            # DLSS Super Resolution model: default (NVIDIA's pick for 2x), J, K, L or M.
            # K is the most stable; M keeps more detail but shimmers more.
            preset=K

            # Ray Reconstruction model: default, D or E.
            rrPreset=default

            # Tell DLSS to trust the current frame on entities, players, the hand and fire (they have no
            # motion vectors, so history would leave trails behind them).
            entityMask=true

            # Frame Generation: off, on (DLSS where supported, otherwise AMD FSR 3.1), dlss or fsr.
            # DLSS Frame Generation needs an RTX 40 series or newer; FSR frame generation works on any GPU.
            frameGeneration=on

            # NVIDIA Reflex (lower input latency, especially with Frame Generation): off, on or boost.
            reflex=on

            # Frame Warp (like NVIDIA Reflex 2): just before a frame is shown, it is turned to where the mouse points by
            # then, so looking around feels faster than the frame rate. Works with and without Frame Generation, in
            # first person, while DLSS is running. The turn fades out towards the picture's edge. Off or on.
            frameWarp=off

            # Frame Warp: how much of the time until a frame is shown it is drawn ahead of, by the mouse's current speed
            # (0 .. 1.5). Less leaves more to the warp (stretched edges on turns), more overshoots when the mouse stops.
            frameWarpAhead=0.9

            # Frame Warp: hidden margin around the picture, in percent (0 .. 30). The world is rendered that much wider than
            # shown, so turns bring in real picture at the edges. The picture gets softer by the same amount.
            frameWarpMargin=15

            # Hardware ray tracing (experimental, work in progress): off, on, debug or shadows.
            # on/debug turn on the GPU's ray tracing features and build the loaded terrain into ray tracing
            # structures on the RT cores. Switching between off and on/debug needs a game restart.
            # debug replaces the picture with a view traced by the RT cores (terrain only, coloured by
            # surface direction, fading with distance); switching between on and debug applies live.
            # shadows shows the raw ray traced sun visibility (white = lit, black = shadow, blue = sky) as traced
            # this frame, before denoising and upscaling (needs the patched shader pack).
            rayTracing=on

            # Size of the sun/moon for ray traced shadows, as its angular radius in degrees (the real sun: 0.27).
            # Bigger = softer shadow edges (and more noise for DLSS to clean up); 0 = perfectly hard shadows.
            rtSunRadius=0.27

            # Ray traced torch light: every pixel traces a shadow ray to a nearby torch / lantern / candle, for
            # sharp shadows from torch light (false: the shader pack's own soft GI-only torch light).
            rtTorchShadows=true

            # Brightness of that direct torch light (the pack's own torch light came almost only from its light cache:
            # light boxes seen from the neighbouring blocks).
            rtTorchLight=8.0

            # Share of the torch light that goes into the light cache, with rtTorchShadows: the second and further
            # bounces (the first bounce is ray traced at the GI rays' hits, at the brightness of the direct light).
            rtTorchBounce=0.25

            # The same for light-emitting blocks: glowstone, sea lanterns, shroomlights, lava, magma, lit redstone
            # lamps / ore, lit furnace fronts, the pack's glowing lapis / redstone / emerald blocks... (big areas of
            # them, like lava lakes, are sampled as 4x4x4 block clusters).
            rtEmissiveShadows=true

            # Brightness of that direct light. 1 = the pack's own brightness for a GI ray hitting the block. Follows
            # the pack's GI_LIGHT_BLOCK_INTENSITY.
            rtEmissiveLight=2.0

            # The same for the light-emitting blocks' light, with rtEmissiveShadows.
            rtEmissiveBounce=0.25

            # Extra brightness factor for lava's light only (on top of rtEmissiveLight; also a held lava bucket).
            rtLavaLight=3.0

            # Light sources held by you and by other players / mobs (torches, lanterns, glowstone, lava buckets...):
            # ray traced from the hand, with shadows and the block's own colour, as bright as the same block placed
            # (times this; also follows the pack's HELD_LIGHT). 0 = the pack's own held light (unshadowed, at the camera).
            rtHeldLight=1.0

            # Lightning: RTBridge draws the bolt itself (thin, branching like real lightning; the shader pack shows it
            # glowing) and lights the world from it, ray traced with shadows, times this. 0 = no light from the bolt
            # (it is still drawn). Applies live.
            rtLightning=1.0

            # Living Wind installed (either edition): its wind drives the shader pack's wind (cloud drift, the ray
            # traced rain's slant) instead of RTBridge's own. Living Wind's wind already follows the weather, so the
            # pack options WIND_WEATHER and WIND_STORM do nothing then (WIND_STRENGTH and CLOUD_SPEED still apply).
            # false = always RTBridge's own wind. Applies live.
            livingWind=true

            # Living Wind's strengths are smaller than RTBridge's (its clear-weather wind ~0.05-0.6, storms up to ~1.6;
            # RTBridge's breeze ~1): its wind is multiplied by this for clouds and rain. Applies live.
            livingWindScale=2.5

            # Experimental light reuse (ReSTIR DI) for the direct light from torches, light-emitting blocks and held
            # lights: each pixel's pick competes with the one it kept from last frame (shadow rays decide). Less noise
            # per frame, but the frames are correlated, so after the denoiser's temporal blending it is no cleaner
            # and shimmers (measured offline, tools/ReuseSim.java). Costs one more shadow ray per pixel. Applies live.
            rtLightReuse=false

            # Hash-grid light cache (in development, stage 1: measures its cost, the picture does not change yet).
            # Needs the patched pack with lib/HashCache.inc. Changing it reloads nothing by itself: reload the shader pack.
            rtHashCache=true

            # Distant Horizons' terrain in the ray traced scene (beyond the vanilla chunks): distant mountains in
            # reflections (also of distant water), their shadows and bounce light. false = rays only see loaded chunks.
            rtDistantHorizons=true

            # How far out (blocks from the camera) Distant Horizons' terrain goes into the ray traced scene. Farther
            # costs GPU memory (and a little ray time); 256 .. 8192.
            rtDhDistance=4096

            # Opacity micromaps for leaves, grass, flowers and other cutout blocks (RTX 40 series or newer; ignored on
            # older GPUs): the RT cores learn which parts of those textures are solid and skip the alpha test there.
            # Same picture, faster rays through foliage. Needs a game restart.
            rtOpacityMicromaps=true

            # HDR output (HDR10) on an HDR display: the sun, sky, lava, torches and shiny highlights go brighter than
            # SDR white, up to hdrPeak. Needs HDR switched on for the display in the system settings and a game restart
            # (the window's swapchain format is picked at startup). The HUD and menus stay at hdrPaperWhite.
            # Without an HDR display (or with HDR off in the system settings) the game simply stays SDR.
            hdr=true

            # Brightness of SDR white (the HUD, menus, and the picture's normal white) in nits. Match it to the
            # system's SDR brightness setting so the game looks like other windows.
            hdrPaperWhite=200

            # The display's peak brightness in nits (the brightest highlights). Changing this or hdrPaperWhite reloads
            # the shader pack (the pack's tone mapping uses their ratio).
            hdrPeak=500

            # Sharpening of the HDR picture (in HDR the pack's final pass is bypassed; 1 = its POST_SHARPENING default).
            hdrSharpening=1.0

            # Brightness factor for the HUD / GUI in HDR (on top of hdrPaperWhite).
            hdrUiBrightness=1.0

            # Firefly clamp for the ray traced GI: one ray's bounce light may be at most this many times the light
            # already around that spot (the light cache's average). Removes the single-pixel sparkles from small bright
            # spots seen through a gap or a glass block, at the cost of some of that light (rooms lit only through small
            # openings get a bit darker). Lower = stronger; 0 = off. Changing it reloads the shader pack.
            rtFireflyClamp=0

            # Diagnostics for the ray traced GI (applies live; 0 = normal). Add up: 1 = GI rays ignore entities (players,
            # mobs, Physics Mod debris), 2 = no sky light for rays that leave, 4 = no sunlight at ray hits, 8 = what GI
            # rays hit stays black (no bounce at all), 16 = the light cache's rays find nothing (no multi-bounce),
            # 32 = the light cache's rays get no sky light, 64 = what the light cache's rays hit stays black,
            # 128 = the pixels taken for the first-person hand turn magenta, 256 = the light cache's rays end after 3 blocks,
            # 512 = the direct light's state per pixel (blue none in range, green lit, blocked by: yellow opaque terrain,
            # red alpha-tested terrain, magenta an entity, cyan Distant Horizons).
            rtGiDebug=0

            # Log GPU times and the presented frame rate every 15 seconds.
            logTiming=false
            """;

    private final Path file;
    private FileTime lastModified;
    private long lastCheck;
    private int generation;

    boolean enabled = true;
    int preset = 11;
    String presetName = "K";
    int rrPreset;
    String rrPresetName = "default";
    boolean entityMask = true;
    /** 0 = off, 1 = on (DLSS if supported, else FSR), 2 = DLSS only, 3 = FSR */
    int frameGeneration;
    /** 0 = off, 1 = on, 2 = on + boost */
    int reflex;
    boolean frameWarp;
    float frameWarpAhead = 0.9f;
    int frameWarpMargin = 15;
    boolean logTiming;
    /** 0 = off, 1 = on, 2 = debug view */
    int rayTracing;
    static final String[] RAY_TRACING_NAMES = {"off", "on", "debug", "shadows"};
    float rtSunRadius = 0.27f;
    boolean rtTorchShadows = true;
    float rtTorchLight = 8.0f;
    float rtTorchBounce = 0.25f;
    boolean rtEmissiveShadows = true;
    float rtEmissiveLight = 2.0f;
    float rtEmissiveBounce = 0.25f;
    float rtLavaLight = 3.0f;
    float rtHeldLight = 1.0f;
    float rtLightning = 1.0f;
    boolean livingWind = true;
    float livingWindScale = 2.5f;
    boolean rtLightReuse = false;
    boolean rtHashCache = true;
    int rtGiDebug;
    float rtFireflyClamp = 0f;
    boolean hdr;
    int hdrPaperWhite = 200, hdrPeak = 500;
    float hdrSharpening = 1.0f, hdrUiBrightness = 1.0f;
    boolean rtDistantHorizons = true;
    int rtDhDistance = 4096;
    /** Diagnostic, not written to the file: the debug view (rayTracing=debug) mirrored about this world Y (NaN: off). */
    double rtDebugMirrorY = Double.NaN;
    /** Diagnostic, not written to the file: snow / rain flakes coloured by their distance to the surface behind them. */
    boolean rtRainDebug;
    boolean rtOpacityMicromaps = true;

    private static DlssConfig instance;

    DlssConfig(Path file) {
        this.file = file;
    }

    /** The shared config (game dir/rtbridge/config.properties), loaded on first use. */
    static synchronized DlssConfig instance() {
        if (instance == null) {
            instance = new DlssConfig(RTBridge.baseDir().resolve("config.properties"));
            instance.refresh();
        }
        return instance;
    }

    /** Writes the current values back to the file (same layout and comments as the defaults). */
    synchronized void save() {
        String text = DEFAULTS;
        text = setLine(text, "enabled", Boolean.toString(enabled));
        text = setLine(text, "preset", presetName);
        text = setLine(text, "rrPreset", rrPresetName);
        text = setLine(text, "entityMask", Boolean.toString(entityMask));
        text = setLine(text, "frameGeneration", new String[]{"off", "on", "dlss", "fsr"}[frameGeneration]);
        text = setLine(text, "reflex", new String[]{"off", "on", "boost"}[reflex]);
        text = setLine(text, "frameWarp", frameWarp ? "on" : "off");
        text = setLine(text, "frameWarpAhead", Float.toString(frameWarpAhead));
        text = setLine(text, "frameWarpMargin", Integer.toString(frameWarpMargin));
        text = setLine(text, "rayTracing", RAY_TRACING_NAMES[rayTracing]);
        text = setLine(text, "rtSunRadius", Float.toString(rtSunRadius));
        text = setLine(text, "rtTorchShadows", Boolean.toString(rtTorchShadows));
        text = setLine(text, "rtTorchLight", Float.toString(rtTorchLight));
        text = setLine(text, "rtTorchBounce", Float.toString(rtTorchBounce));
        text = setLine(text, "rtEmissiveShadows", Boolean.toString(rtEmissiveShadows));
        text = setLine(text, "rtEmissiveLight", Float.toString(rtEmissiveLight));
        text = setLine(text, "rtEmissiveBounce", Float.toString(rtEmissiveBounce));
        text = setLine(text, "rtLavaLight", Float.toString(rtLavaLight));
        text = setLine(text, "rtHeldLight", Float.toString(rtHeldLight));
        text = setLine(text, "rtLightning", Float.toString(rtLightning));
        text = setLine(text, "livingWind", Boolean.toString(livingWind));
        text = setLine(text, "livingWindScale", Float.toString(livingWindScale));
        text = setLine(text, "rtLightReuse", Boolean.toString(rtLightReuse));
        text = setLine(text, "rtHashCache", Boolean.toString(rtHashCache));
        text = setLine(text, "rtDistantHorizons", Boolean.toString(rtDistantHorizons));
        text = setLine(text, "rtDhDistance", Integer.toString(rtDhDistance));
        text = setLine(text, "rtOpacityMicromaps", Boolean.toString(rtOpacityMicromaps));
        text = setLine(text, "rtGiDebug", Integer.toString(rtGiDebug));
        text = setLine(text, "rtFireflyClamp", Float.toString(rtFireflyClamp));
        text = setLine(text, "hdr", Boolean.toString(hdr));
        text = setLine(text, "hdrPaperWhite", Integer.toString(hdrPaperWhite));
        text = setLine(text, "hdrPeak", Integer.toString(hdrPeak));
        text = setLine(text, "hdrSharpening", Float.toString(hdrSharpening));
        text = setLine(text, "hdrUiBrightness", Float.toString(hdrUiBrightness));
        text = setLine(text, "logTiming", Boolean.toString(logTiming));
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, text);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            lastCheck = 0; // pick the change up on the next refresh (resets DLSS history once, like a manual edit)
        } catch (IOException e) {
            RTBridge.LOGGER.warn("[RTBridge] Could not save {}: {}", file, e.toString());
        }
    }

    /** Re-reads the file if it changed; checks the timestamp at most twice per second. Returns true if reloaded. */
    synchronized boolean refresh() {
        long now = System.currentTimeMillis();
        if (now - lastCheck < 500 && lastModified != null) return false;
        lastCheck = now;
        try {
            if (!Files.exists(file)) {
                Files.createDirectories(file.getParent());
                try (Writer w = Files.newBufferedWriter(file)) {
                    w.write(DEFAULTS);
                }
            }
            FileTime mtime = Files.getLastModifiedTime(file);
            if (mtime.equals(lastModified)) return false;
            lastModified = mtime;
            Properties p = new Properties();
            try (Reader r = Files.newBufferedReader(file)) {
                p.load(r);
            }
            enabled = bool(p, "enabled", true);
            setPreset(p.getProperty("preset", "K"));
            setRrPreset(p.getProperty("rrPreset", "default"));
            entityMask = bool(p, "entityMask", true);
            frameGeneration = switch (p.getProperty("frameGeneration", "on").trim().toLowerCase()) {
                case "on", "true", "auto" -> 1;
                case "dlss" -> 2;
                case "fsr" -> 3;
                default -> 0;
            };
            reflex = switch (p.getProperty("reflex", "on").trim().toLowerCase()) {
                case "on", "true" -> 1;
                case "boost" -> 2;
                default -> 0;
            };
            frameWarp = bool(p, "frameWarp", false);
            frameWarpAhead = floatIn(p, "frameWarpAhead", 0.9f, 0f, 1.5f);
            frameWarpMargin = Math.round(floatIn(p, "frameWarpMargin", 15f, 0f, 30f));
            logTiming = bool(p, "logTiming", false);
            boolean rtWasOn = rayTracing != 0;
            String rtValue = p.getProperty("rayTracing", "on").trim().toLowerCase();
            int rtPrevious = rayTracing;
            rayTracing = switch (rtValue) {
                case "on", "true" -> 1;
                case "debug" -> 2;
                case "shadows", "shadow" -> 3;
                case "off", "false" -> 0;
                default -> -1;
            };
            if (rayTracing < 0) {
                // a typo (or a file saved halfway through an edit) must not switch ray tracing off
                rayTracing = generation > 0 ? rtPrevious : 1;
                RTBridge.LOGGER.warn("[RTBridge] Unknown rayTracing value '{}' (off, on, debug or shadows): keeping {}", rtValue, RAY_TRACING_NAMES[rayTracing]);
            }
            try {
                rtSunRadius = Math.max(0f, Math.min(5f, Float.parseFloat(p.getProperty("rtSunRadius", "0.27").trim())));
            } catch (NumberFormatException e) {
                rtSunRadius = 0.27f;
            }
            rtTorchShadows = bool(p, "rtTorchShadows", true);
            try {
                rtTorchLight = Math.max(0f, Math.min(50f, Float.parseFloat(p.getProperty("rtTorchLight", "8.0").trim())));
            } catch (NumberFormatException e) {
                rtTorchLight = 8.0f;
            }
            try {
                rtTorchBounce = Math.max(0f, Math.min(1f, Float.parseFloat(p.getProperty("rtTorchBounce", "0.25").trim())));
            } catch (NumberFormatException e) {
                rtTorchBounce = 0.25f;
            }
            rtEmissiveShadows = bool(p, "rtEmissiveShadows", true);
            try {
                rtEmissiveLight = Math.max(0f, Math.min(50f, Float.parseFloat(p.getProperty("rtEmissiveLight", "2.0").trim())));
            } catch (NumberFormatException e) {
                rtEmissiveLight = 2.0f;
            }
            try {
                rtEmissiveBounce = Math.max(0f, Math.min(1f, Float.parseFloat(p.getProperty("rtEmissiveBounce", "0.25").trim())));
            } catch (NumberFormatException e) {
                rtEmissiveBounce = 0.25f;
            }
            try {
                rtLavaLight = Math.max(0f, Math.min(20f, Float.parseFloat(p.getProperty("rtLavaLight", "3.0").trim())));
            } catch (NumberFormatException e) {
                rtLavaLight = 3.0f;
            }
            try {
                rtHeldLight = Math.max(0f, Math.min(20f, Float.parseFloat(p.getProperty("rtHeldLight", "1.0").trim())));
            } catch (NumberFormatException e) {
                rtHeldLight = 1.0f;
            }
            rtLightning = floatIn(p, "rtLightning", 1.0f, 0f, 20f);
            livingWind = bool(p, "livingWind", true);
            livingWindScale = floatIn(p, "livingWindScale", 2.5f, 0f, 20f);
            rtDistantHorizons = bool(p, "rtDistantHorizons", true);
            rtLightReuse = bool(p, "rtLightReuse", false);
            rtHashCache = bool(p, "rtHashCache", true);
            rtOpacityMicromaps = bool(p, "rtOpacityMicromaps", true);
            rtRainDebug = bool(p, "rtRainDebug", false);
            try {
                String mirror = p.getProperty("rtDebugMirrorY", "").trim();
                rtDebugMirrorY = mirror.isEmpty() ? Double.NaN : Double.parseDouble(mirror);
            } catch (NumberFormatException e) {
                rtDebugMirrorY = Double.NaN;
            }
            try {
                rtDhDistance = Math.max(256, Math.min(8192, Integer.parseInt(p.getProperty("rtDhDistance", "4096").trim())));
            } catch (NumberFormatException e) {
                rtDhDistance = 4096;
            }
            float oldRatio = hdrPeak / (float) hdrPaperWhite;
            rtGiDebug = intIn(p, "rtGiDebug", 0, 0, 1023);
            float oldFirefly = rtFireflyClamp;
            rtFireflyClamp = floatIn(p, "rtFireflyClamp", 0f, 0f, 100f);
            boolean fireflyChanged = oldFirefly != rtFireflyClamp;
            hdr = bool(p, "hdr", true);
            hdrPaperWhite = intIn(p, "hdrPaperWhite", 200, 80, 1000);
            hdrPeak = intIn(p, "hdrPeak", 500, 100, 10000);
            hdrSharpening = floatIn(p, "hdrSharpening", 1.0f, 0f, 3f);
            hdrUiBrightness = floatIn(p, "hdrUiBrightness", 1.0f, 0.2f, 5f);
            boolean hdrRatioChanged = Math.abs(oldRatio - hdrPeak / (float) hdrPaperWhite) > 1e-4f;
            generation++;
            // HDR: the pack's tone mapping uses peak / paper white (RTBRIDGE_HDR_RATIO): reload it on a change.
            if (generation > 1 && ((hdrRatioChanged && Hdr.packHdr()) || (fireflyChanged && rayTracing != 0))) {
                Minecraft.getInstance().schedule(() -> { // queued: execute() runs at once on the render thread, mid-frame
                    try {
                        Iris.reload();
                    } catch (Exception e) {
                        RTBridge.LOGGER.warn("[RTBridge] Shader pack reload after an HDR brightness or firefly clamp change failed: {}", e.toString());
                    }
                });
            }
            // The pack's RT options are compiled in only while ray tracing is on (RTBRIDGE_RT): reload it on a switch.
            if (generation > 1 && rtWasOn != (rayTracing != 0)) {
                Minecraft.getInstance().schedule(() -> { // queued: execute() runs at once on the render thread, mid-frame
                    try {
                        Iris.reload();
                    } catch (Exception e) {
                        RTBridge.LOGGER.warn("[RTBridge] Shader pack reload after the rayTracing switch failed: {}", e.toString());
                    }
                });
            }
            RTBridge.LOGGER.info("[RTBridge] Config loaded: enabled={} preset={} rrPreset={} entityMask={} frameGeneration={} reflex={} frameWarp={} rayTracing={} logTiming={}",
                    enabled, presetName, rrPresetName, entityMask, new String[]{"off", "on", "dlss", "fsr"}[frameGeneration],
                    new String[]{"off", "on", "boost"}[reflex], frameWarp ? "on" : "off", RAY_TRACING_NAMES[rayTracing], logTiming);
            return true;
        } catch (IOException | RuntimeException e) {
            RTBridge.LOGGER.warn("[RTBridge] Could not read {}: {}", file, e.toString());
            return false;
        }
    }

    /** DLSS Super Resolution preset by name: default, J, K, L or M. */
    void setPreset(String name) {
        presetName = name.trim().toUpperCase();
        preset = switch (presetName) {
            case "J" -> 10;
            case "K" -> 11;
            case "L" -> 12;
            case "M" -> 13;
            default -> 0;
        };
        if (preset == 0) presetName = "default";
    }

    /** Ray Reconstruction preset by name: default, D or E. */
    void setRrPreset(String name) {
        rrPresetName = name.trim().toUpperCase();
        rrPreset = switch (rrPresetName) {
            case "D" -> 4;
            case "E" -> 5;
            default -> 0;
        };
        if (rrPreset == 0) rrPresetName = "default";
    }

    private static String setLine(String text, String key, String value) {
        return text.replaceFirst("(?m)^" + key + "=.*$", Matcher.quoteReplacement(key + "=" + value));
    }

    int generation() {
        return generation;
    }

    private static int intIn(Properties p, String key, int def, int min, int max) {
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(p.getProperty(key, Integer.toString(def)).trim())));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static float floatIn(Properties p, String key, float def, float min, float max) {
        try {
            return Math.max(min, Math.min(max, Float.parseFloat(p.getProperty(key, Float.toString(def)).trim())));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static boolean bool(Properties p, String key, boolean def) {
        String v = p.getProperty(key);
        if (v == null) return def;
        String t = v.trim().toLowerCase();
        return t.equals("true") || t.equals("on") || t.equals("yes") || t.equals("1");
    }
}
