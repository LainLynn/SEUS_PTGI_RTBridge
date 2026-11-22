package dev.rtbridge;

import com.mojang.blaze3d.vertex.PoseStack;
import net.irisshaders.iris.helpers.MatrixUtils;
import net.irisshaders.iris.mixin.GameRendererAccessor;
import net.irisshaders.iris.uniforms.SystemTimeUniforms;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/**
 * Motion vectors for the first-person hand (uniform rtbridgeHandReprojection, the pack's composite6).
 *
 * <p>Iris draws the held item with its own projection: a depth squash x the hand FOV x the view bob (and hurt
 * shake), see Iris's HandRenderer.setupGlState. The pack gave hand pixels no motion at all, so with view bobbing
 * DLSS / Ray Reconstruction blended in the previous frame's pixels at the wrong place on every step: the floor
 * behind smeared onto the item as a "shadow", and the item onto the floor.
 *
 * <p>This rebuilds that projection the same way for every frame and hands the pack previous x inverse(current), both
 * in the pack's convention ({@link MatrixUtils#undoRevZ}, like gbufferProjection): applied to a hand pixel's clip
 * position it gives where that point was last frame. The item's own animation (swing, equip, the sway behind the
 * camera) is not in it - only the projection and bob, which is what moves it while walking.
 */
public final class HandMotion {
    private static final Projection projection = new Projection();
    private static final Matrix4f previous = new Matrix4f(), current = new Matrix4f(), reprojection = new Matrix4f();
    private static int frame = Integer.MIN_VALUE;
    private static boolean failed;

    private HandMotion() {
    }

    /** previous hand projection x inverse(current one), in the pack's convention; identity when unknown. */
    public static synchronized Matrix4fc reprojection() {
        int counter = SystemTimeUniforms.COUNTER.getAsInt();
        if (counter == frame) return reprojection;
        Matrix4f hand = failed ? null : handProjection();
        if (hand == null) {
            reprojection.identity();
            frame = Integer.MIN_VALUE; // the next frame starts over (no motion from a stale matrix)
            return reprojection;
        }
        // (a skipped frame or the first one: no history to move from)
        if (counter == frame + 1) previous.set(current);
        else previous.set(hand);
        current.set(hand);
        frame = counter;
        reprojection.set(previous).mul(new Matrix4f(current).invert());
        return reprojection;
    }

    /** Iris's hand projection for this frame (HandRenderer.setupGlState), pack convention; null if not available. */
    private static Matrix4f handProjection() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc.gameRenderer == null) return null;
            CameraRenderState camera = mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState;
            if (camera == null || !camera.initialized || camera.entityRenderState == null) return null;
            Matrix4f m = new Matrix4f().m22(0.125f).m32(0.4375f);
            projection.setupPerspective(0.05f, camera.depthFar, camera.hudFov, mc.getWindow().getWidth(), mc.getWindow().getHeight());
            m.mul(projection.getMatrix(new Matrix4f()));
            PoseStack pose = new PoseStack();
            pose.pushPose();
            GameRendererAccessor renderer = (GameRendererAccessor) mc.gameRenderer;
            renderer.invokeBobHurt(camera, pose);
            if (mc.options.bobView().get()) renderer.invokeBobView(camera, pose);
            m.mul(pose.last().pose());
            return MatrixUtils.undoRevZ(m);
        } catch (RuntimeException | LinkageError e) {
            failed = true;
            RTBridge.LOGGER.warn("[RTBridge] Hand motion vectors off (could not rebuild Iris's hand projection): {}", e.toString());
            return null;
        }
    }
}
