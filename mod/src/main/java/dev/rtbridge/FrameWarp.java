package dev.rtbridge;

import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import net.irisshaders.iris.uniforms.CapturedRenderingState;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.lwjgl.sdl.SDLProperties;
import org.lwjgl.sdl.SDLVideo;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

/**
 * Frame Warp (what NVIDIA calls Reflex 2): the present thread turns each finished picture to where the mouse points
 * right before it is shown, so camera turns skip the render queue and the GPU's frame time. native/frame_warp.inc has
 * the mouse reader and the warp; this class has the shader and works out which mouse input a frame's camera contains.
 *
 * <p>Two running totals of mouse motion: the native one (read from the compositor by its own thread, so it is always
 * current) and the game's (its mouse events, handed out once per frame). They count the same events, so their
 * difference is a constant offset plus the events the game has not seen yet. The offset is found while the mouse rests
 * and otherwise corrected slowly, which keeps single events that race with the game's poll from shaking the picture.
 *
 * <p>The frame itself is already drawn ahead: its camera is turned to where the mouse is expected to point when the
 * frame is shown (the player is not, so aiming and the game are unaffected). The warp then only corrects the error of
 * that guess. Without it every turn left the whole delay to the warp, and the outer part of a wide screen, where
 * nothing was rendered to turn into view, smeared.
 *
 * <p>For what is left to correct, the world is rendered with a wider view than is shown ({@link Overscan}).
 */
public final class FrameWarp {
    static final String SHADER = """
            #version 460
            layout(local_size_x = 8, local_size_y = 8) in;
            layout(set = 0, binding = 0) uniform sampler2D hudlessTex; // the real frame without the HUD, with the hidden margin
            layout(set = 0, binding = 1) uniform sampler2D realTex;    // the real frame as it would be shown
            layout(set = 0, binding = 2) uniform sampler2D genTex;     // the generated frame (isGen only)
            layout(set = 0, binding = 3) uniform sampler2D depthTex;   // the real frame's depth (render resolution, raw)
            layout(set = 0, binding = 4, rgba16f) uniform writeonly image2D outImage;
            layout(set = 0, binding = 5) uniform sampler2D croppedTex; // the real frame without the HUD, as shown
            layout(push_constant, std430) uniform Push {
                mat3 toReal;  // output NDC -> the real frame's NDC (homogeneous)
                mat3 toGen;   // output NDC -> the generated frame's NDC
                ivec2 size;
                ivec2 depthSize;
                int isGen;
                float handDepth;
                float shown;  // part of the rendered picture that is shown (per axis); the rest is the hidden margin
                float pad;
            } pc;

            const float EDGE_SHARE = 0.4; // stretches the picture by at most about 1 / (1 - this) at the edge

            // The held item within about a render pixel (jitter, upscaled edges).
            bool hand(vec2 uv) {
                vec2 t = 1.0 / vec2(pc.depthSize);
                vec4 a = textureGather(depthTex, uv + vec2(-t.x, -t.y)), b = textureGather(depthTex, uv + vec2(t.x, -t.y));
                vec4 c = textureGather(depthTex, uv + vec2(-t.x, t.y)), d = textureGather(depthTex, uv + vec2(t.x, t.y));
                vec4 m = max(max(a, b), max(c, d));
                return max(max(m.x, m.y), max(m.z, m.w)) > pc.handDepth;
            }

            // The HUD / GUI drew on this pixel.
            bool hudAt(ivec2 p) {
                p = clamp(p, ivec2(0), pc.size - 1);
                return any(greaterThan(abs(texelFetch(realTex, p, 0).rgb - texelFetch(croppedTex, p, 0).rgb), vec3(0.001)));
            }
            bool hudNear(vec2 uv) { // anywhere the 4x4 filter below reads
                ivec2 p = ivec2(floor(uv * vec2(pc.size) - 0.5));
                for (int y = -1; y <= 2; y++) for (int x = -1; x <= 2; x++) if (hudAt(p + ivec2(x, y))) return true;
                return false;
            }

            """ + Overscan.SHARP + """
            // Where output pixel `ndc` (scaled to the part of the picture that is shown) comes from (0..1), never outside
            // the picture. The full turn while the hidden margin lasts; a larger one fades out towards the edge the picture
            // turns to: nothing was rendered beyond it, so the edge is stretched slightly instead.
            vec2 project(mat3 m, vec2 ndc) {
                vec3 s = m * vec3(ndc, 1.0);
                vec2 d = s.xy / max(s.z, 0.05) - ndc;
                vec2 room = 0.95 * (1.0 - pc.shown) + EDGE_SHARE * (pc.shown - ndc * sign(d)); // how far it may move
                vec2 t = min(abs(d) / max(room, vec2(1e-5)), vec2(1e4)), t2 = t * t, t4 = t2 * t2;
                return (ndc + d / sqrt(sqrt(sqrt(1.0 + t4 * t4)))) * 0.5 + 0.5;
            }

            bool inside(vec2 uv) { return all(greaterThanEqual(uv, vec2(0.0))) && all(lessThanEqual(uv, vec2(1.0))); }

            // The world from the real frame, seen from `uv` in it; `here` is the output pixel (never on the hand).
            vec3 world(vec2 uv, vec2 here) {
                if (!hand(uv)) return sharp(hudlessTex, uv);
                // Background that was behind the held item: what is next to it, towards the output pixel, mirrored.
                vec2 edge = here;
                for (int i = 1; i <= 16; i++) {
                    vec2 q = mix(uv, here, float(i) / 16.0);
                    if (!hand(q)) { edge = q; break; }
                }
                vec2 mirrored = edge + (edge - uv);
                return textureLod(hudlessTex, inside(mirrored) && !hand(mirrored) ? mirrored : edge, 0.0).rgb;
            }

            void main() {
                ivec2 p = ivec2(gl_GlobalInvocationID.xy);
                if (any(greaterThanEqual(p, pc.size))) return;
                bool wide = pc.shown < 1.0; // then the generated frame has no HUD, and only the real one is cropped
                vec2 ndc = ((vec2(p) + 0.5) / vec2(pc.size) * 2.0 - 1.0) * pc.shown, uv = ndc * 0.5 + 0.5;
                vec3 c;
                if (hudAt(p)) { // stays where it is
                    c = pc.isGen != 0 && !wide ? texelFetch(genTex, p, 0).rgb : texelFetch(realTex, p, 0).rgb;
                } else if (hand(uv)) { // as well
                    if (wide) c = pc.isGen != 0 ? sharp(genTex, uv) : sharp(hudlessTex, uv);
                    else c = pc.isGen != 0 ? texelFetch(genTex, p, 0).rgb : texelFetch(realTex, p, 0).rgb;
                } else {
                    vec2 g = pc.isGen != 0 ? project(pc.toGen, ndc) : vec2(0.0);
                    // (without the margin the generated frame has the HUD: behind it, the real frame has to do)
                    if (pc.isGen != 0 && !hand(g) && (wide || !hudNear(g))) c = sharp(genTex, g);
                    else c = world(project(pc.toReal, ndc), uv);
                }
                imageStore(outImage, p, vec4(c, 1.0));
            }
            """;

    private static NativeBridge bridge;
    private static DlssConfig config;
    private static boolean started, late, failed;

    // The game's mouse total, and the native one as it was right after the game's last poll
    private static double gameX, gameY;
    private static final double[] total = new double[4];
    private static double offsetX, offsetY;  // native total - game total / scale
    private static boolean snap = true;
    // Game counts per native count: 1, unless SDL scales the motion. Measured.
    private static double scale = 1.0, sumNative, sumGame, lastNativeX, lastNativeY, lastGameX, lastGameY;

    // This frame's camera
    private static double cameraMouseX, cameraMouseY, degX, degY;
    private static long cameraNanos;
    private static boolean cameraTurnedByMouse;
    private static final double[] expected = new double[2];
    private static double leadYaw, leadPitch; // degrees this frame is drawn ahead of the player's own view
    private static double leadSum;
    private static int leadCount;

    private static double prevYaw, prevPitch;
    private static boolean havePrev;
    private static float shown = 1f;  // this frame: part of the rendered picture that is shown (per axis)
    private static boolean cropped, noMargin;
    private static int marginMisses;
    private static long lastStatsLog = System.currentTimeMillis();
    private static boolean loggedFirst;
    private static int misses;

    private FrameWarp() {}

    static void init(NativeBridge b, DlssConfig c) {
        bridge = b;
        config = c;
    }

    /** Frame Warp is switched on (and works): frames go through the present thread. */
    static boolean wanted() {
        return bridge != null && !failed && config.frameWarp;
    }

    /** The device is closing (before the window): the mouse thread must let go of the window's connection. */
    static void stop() {
        if (started) bridge.fwMouseStop();
        started = late = false;
        bridge = null;
    }

    private static boolean ensureStarted() {
        if (started) return true;
        try {
            ByteBuffer spirv = GlslCompiler.compute(SHADER, "rtbridge_frame_warp.comp", "Frame Warp shader");
            try {
                bridge.fwShader(MemoryUtil.memAddress(spirv), spirv.remaining());
            } finally {
                MemoryUtil.memFree(spirv);
            }
            long window = Minecraft.getInstance().getWindow().handle();
            long display = "wayland".equals(SDLVideo.SDL_GetCurrentVideoDriver()) ? SDLProperties.SDL_GetPointerProperty(
                    SDLVideo.SDL_GetWindowProperties(window), SDLVideo.SDL_PROP_WINDOW_WAYLAND_DISPLAY_POINTER, 0L) : 0L;
            late = bridge.fwMouseStart(display);
            started = snap = true;
            RTBridge.LOGGER.info("[RTBridge] Frame Warp on; mouse input: {}", late ? "read directly from the Wayland compositor"
                    : "the game's own (only as new as its last poll, so the warp gains less)");
            return true;
        } catch (Throwable t) {
            fail("could not start", t);
            return false;
        }
    }

    private static void fail(String what, Throwable t) {
        failed = true;
        RTBridge.LOGGER.error("[RTBridge] Frame Warp off: {}", what, t);
    }

    // ---- Mouse (main thread) -------------------------------------------------------------------------------------

    /** MouseHandler.onMove: one of the game's mouse events. */
    public static void onMouseMove(double dx, double dy) {
        gameX += dx;
        gameY += dy;
        if (started && !late) bridge.fwMouseAdd(dx, dy);
    }

    /** MouseHandler.grabMouse: relative motion starts here (absolute positions before it count differently). */
    public static void onMouseGrabbed() {
        snap = true;
    }

    /** Right after the game polled its events: both totals should agree now, up to the offset. */
    public static void afterPoll() {
        shown = 1f; // (a new frame)
        cropped = false;
        if (!wanted() || !ensureStarted()) return;
        bridge.fwMouseTotal(total);
        if (!Minecraft.getInstance().mouseHandler.isMouseGrabbed()) {
            snap = true;
            return;
        }
        if (late && !snap) measureScale();
        lastNativeX = total[0];
        lastNativeY = total[1];
        lastGameX = gameX;
        lastGameY = gameY;
        double errorX = total[0] - gameX / scale - offsetX, errorY = total[1] - gameY / scale - offsetY;
        // At rest there is nothing in flight, and a large error is no race with the poll but a miscount.
        boolean exact = snap || total[2] > 25.0 || Math.abs(errorX) + Math.abs(errorY) > 150.0;
        double k = exact ? 1.0 : 0.02;
        offsetX += errorX * k;
        offsetY += errorY * k;
        snap = false;
    }

    private static void measureScale() {
        sumNative += Math.abs(total[0] - lastNativeX) + Math.abs(total[1] - lastNativeY);
        sumGame += Math.abs(gameX - lastGameX) + Math.abs(gameY - lastGameY);
        if (sumNative < 4000.0) return;
        double ratio = sumGame / sumNative;
        sumNative = sumGame = 0.0;
        if (ratio > 0.05 && Math.abs(ratio / scale - 1.0) > 0.03) {
            RTBridge.LOGGER.info("[RTBridge] Frame Warp: the game counts {} per mouse count (was {})",
                    String.format("%.3f", ratio), String.format("%.3f", scale));
            scale = ratio;
            snap = true;
        }
    }

    /** MouseHandler.handleAccumulatedMovement: the player has just been turned; the camera follows right after. */
    public static void afterPlayerTurned() {
        cameraTurnedByMouse = false;
        leadYaw = leadPitch = 0.0;
        shown = 1f;
        cropped = false;
        if (!wanted() || !started) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || !mc.mouseHandler.isMouseGrabbed() || mc.options.smoothCamera) return;
        // MouseHandler.turnPlayer and Entity.turn
        double s = mc.options.sensitivity().get() * 0.6F + 0.2F, factor = s * s * s;
        if (!mc.player.isScoping()) factor *= 8.0;
        factor *= 0.15F * scale;
        degX = mc.options.invertMouseX().get() ? -factor : factor;
        degY = mc.options.invertMouseY().get() ? -factor : factor;
        cameraMouseX = gameX / scale + offsetX;
        cameraMouseY = gameY / scale + offsetY;
        cameraNanos = System.nanoTime();
        cameraTurnedByMouse = true;
        // Only while the warp works (the last frame went through it): it has to take back what the guess got wrong.
        if (!havePrev || total[3] <= 0.0 || config.frameWarpAhead <= 0f || mc.gui.screen() != null) return;
        bridge.fwMousePredict(config.frameWarpAhead * Math.min(total[3], 80.0), expected);
        leadYaw = Math.clamp((expected[0] - cameraMouseX) * degX, -20.0, 20.0);
        leadPitch = Math.clamp((expected[1] - cameraMouseY) * degY, -20.0, 20.0);
    }

    /** Camera.alignWithEntity is done: how far to turn it on, {yaw, pitch} in degrees; null: leave it. */
    public static float[] cameraLead(Camera camera) {
        if (leadYaw == 0.0 && leadPitch == 0.0) return null;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || camera.entity() != mc.player || camera.isDetached() || mc.player.isSleeping()) {
            leadYaw = leadPitch = 0.0;
            return null;
        }
        leadPitch = Math.clamp(camera.xRot() + leadPitch, -90.0, 90.0) - camera.xRot();
        leadSum += Math.hypot(leadYaw, leadPitch);
        leadCount++;
        return new float[]{(float) leadYaw, (float) leadPitch};
    }

    /** Camera.update has its field of view: how much of this frame's picture is shown; 1: no hidden margin. */
    public static float widen(Camera camera) {
        // (only while the last frame went through the warp: nothing else can show a wide generated frame)
        if (noMargin || !wanted() || !havePrev || !cameraTurnedByMouse || config.frameWarpMargin <= 0 || config.rayTracing >= 2) return 1f;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.gui.screen() != null || camera.entity() != mc.player || camera.isDetached() || mc.player.isSleeping()) return 1f;
        shown = 100f / (100f + config.frameWarpMargin);
        return shown;
    }

    static float shown() {
        return shown;
    }

    /** After the shader pack's final pass, before the HUD: show only the middle of a wide picture. */
    static void crop() {
        if (shown >= 1f || cropped) return;
        try {
            Overscan.crop(Hdr.commandBuffer(), shown);
            cropped = true;
        } catch (Throwable t) {
            withoutMargin("cropping the picture failed", t);
        }
    }

    private static void withoutMargin(String what, Throwable t) {
        noMargin = true;
        RTBridge.LOGGER.error("[RTBridge] Frame Warp goes on without its hidden margin: {}", what, t);
    }

    // ---- Frame (render thread) -----------------------------------------------------------------------------------

    /** At the hand-off to the present thread: how this frame was rendered. False: it is shown unwarped. */
    static boolean capture(long commandBuffer, int slot, boolean haveInputs) {
        Minecraft mc = Minecraft.getInstance();
        boolean wide = shown < 1f;
        if (wide && haveInputs && !(cropped && (!Hdr.active() || Hdr.sceneShown()))) {
            haveInputs = false;
            if (++marginMisses >= 5 && !noMargin) withoutMargin("no uncropped picture to work with", null);
        }
        boolean done = false, usable = wanted() && started && haveInputs && cameraTurnedByMouse && mc.player != null && mc.gui.screen() == null;
        if (usable) {
            Camera camera = mc.gameRenderer.mainCamera();
            // First person only: elsewhere a turn also moves the camera around the player.
            usable = camera.entity() == mc.player && !camera.isDetached() && !mc.player.isSleeping();
            if (usable) {
                double yaw = camera.yRot(), pitch = camera.xRot();
                Matrix4f m = new Matrix4f(CapturedRenderingState.INSTANCE.getGbufferProjection())
                        .mul(new Matrix4f(CapturedRenderingState.INSTANCE.getGbufferModelView()));
                double[] v = frame(m, yaw, pitch, havePrev ? prevYaw : yaw, havePrev ? prevPitch : pitch,
                        // (drawn ahead: the camera contains that much more mouse motion than the player's turn did)
                        cameraMouseX + (degX != 0 ? leadYaw / degX : 0), cameraMouseY + (degY != 0 ? leadPitch / degY : 0), degX, degY, (System.nanoTime() - cameraNanos) / 1e6, shown);
                VulkanGpuTexture before = !wide ? null : Hdr.active() ? Hdr.croppedOutput() : Overscan.cropped();
                try {
                    if (bridge.fwCapture(commandBuffer, slot, v, wide ? before.vkImage() : 0L, wide ? VulkanConst.toVk(before.getFormat()) : 0) != 1) {
                        if (++misses >= 10) fail(bridge.lastError(), null); // (one or two while the window is resized are fine)
                    } else {
                        misses = 0;
                        marginMisses = 0;
                        done = true;
                        if (!loggedFirst) RTBridge.LOGGER.info("[RTBridge] Frame Warp: first frame handed over");
                        loggedFirst = true;
                    }
                } catch (Throwable t) {
                    fail("handing over the frame failed", t);
                }
                prevYaw = yaw;
                prevPitch = pitch;
            }
        }
        havePrev = usable;
        logStats();
        return done;
    }

    /** The values of dlss_fw_capture. m: camera-relative world -> clip (OpenGL's y up, as the images are stored). */
    static double[] frame(Matrix4f m, double yaw, double pitch, double prevYaw, double prevPitch,
                          double mouseX, double mouseY, double degX, double degY, double ageMs, double shown) {
        return new double[]{m.m00(), m.m10(), m.m20(), m.m01(), m.m11(), m.m21(), m.m03(), m.m13(), m.m23(),
                yaw, pitch, prevYaw, prevPitch, mouseX, mouseY, degX, degY, ageMs, shown};
    }

    private static void logStats() {
        if (config == null || !config.logTiming || !wanted() || !started) return;
        long now = System.currentTimeMillis();
        if (now - lastStatsLog < 15000) return;
        lastStatsLog = now;
        double[] s = bridge.fwStats();
        if (s[0] == 0) return;
        RTBridge.LOGGER.info("[RTBridge] Frame Warp: frames drawn {} degrees ahead on average; {} pictures then turned by {} degrees on average, to mouse input {} ms newer than the game's; {} ms GPU each",
                String.format("%.2f", leadCount > 0 ? leadSum / leadCount : 0.0),
                (long) s[0], String.format("%.2f", s[1]), String.format("%.1f", s[2]), String.format("%.3f", s[3]));
        leadSum = leadCount = 0;
    }
}
