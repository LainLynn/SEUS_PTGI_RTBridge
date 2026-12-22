package dev.rtbridge;

import com.mojang.renderpearl.api.vertex.VertexFormat;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import net.diebuddies.physics.Model;
import net.diebuddies.physics.PhysicsWorld;
import net.irisshaders.iris.uniforms.SystemTimeUniforms;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Physics Mod's rigid bodies in the RT scene. Their meshes live in Physics Mod's own GPU buffers (the CPU copy is freed
 * after upload), so a copy of each model's positions, texture coordinates, colours and triangles is kept from the
 * upload. Every frame the models Physics Mod queues for drawing are handed to {@link RtPhysics} with their
 * camera-relative model matrix: each model gets its own BLAS once, each object a TLAS instance, so shadows, GI and
 * reflections treat them like entities without re-transforming their triangles every frame.
 *
 * Only what Physics Mod draws this frame is included: it skips bodies outside the camera's view.
 */
public final class PhysicsCapture {
    private static final int MAX_TRIANGLES = 200_000;

    /** One model's mesh (positions in model space). */
    record Mesh(float[] positions, int[] texcoords, int[] colors, int[] triangles) {
    }

    record Instance(Mesh mesh, Matrix4f toCamera, int tint, long textureView) {
    }

    private static final Map<Model, Mesh> meshes = Collections.synchronizedMap(new WeakHashMap<>());
    private static List<Instance> building = new ArrayList<>();
    private static List<Instance> latest = List.of();
    private static double latestCamX, latestCamY, latestCamZ;
    private static int latestFrame = Integer.MIN_VALUE / 2;
    private static Model pendingModel;
    private static boolean failed;

    private PhysicsCapture() {
    }

    // ---- hooks ---------------------------------------------------------------------------------------

    public static void onUpload(PhysicsWorld world, Model model, ByteBuffer vertices, ByteBuffer indices, int indexCount) {
        if (failed || model == null || vertices == null || indices == null) return;
        long t0 = CpuTimer.start();
        try {
            VertexFormat format = world.getModelVertexFormat();
            int stride = format.getVertexSize();
            int posOffset = format.contains("Position") ? format.getElement("Position").offset() : 0;
            int colorOffset = format.contains("Color") ? format.getElement("Color").offset() : 12;
            int uvOffset = format.contains("UV0") ? format.getElement("UV0").offset() : 16;
            long vb = MemoryUtil.memAddress(vertices, 0), ib = MemoryUtil.memAddress(indices, 0);
            int vertexCount = vertices.limit() / stride;
            int triangles = Math.min(indexCount, indices.limit() / 4) / 3;
            float[] positions = new float[vertexCount * 3];
            int[] texcoords = new int[vertexCount];
            int[] colors = new int[vertexCount];
            for (int i = 0; i < vertexCount; i++) {
                long v = vb + (long) i * stride;
                positions[i * 3] = MemoryUtil.memGetFloat(v + posOffset);
                positions[i * 3 + 1] = MemoryUtil.memGetFloat(v + posOffset + 4);
                positions[i * 3 + 2] = MemoryUtil.memGetFloat(v + posOffset + 8);
                float u = MemoryUtil.memGetFloat(v + uvOffset), w = MemoryUtil.memGetFloat(v + uvOffset + 4);
                texcoords[i] = packTexcoord(u, w);
                colors[i] = MemoryUtil.memGetInt(v + colorOffset);
            }
            int[] tri = new int[triangles * 3];
            for (int i = 0; i < tri.length; i++) {
                int index = MemoryUtil.memGetInt(ib + i * 4L);
                tri[i] = index >= 0 && index < vertexCount ? index : 0;
            }
            meshes.put(model, new Mesh(positions, texcoords, colors, tri));
            CpuTimer.add(CpuTimer.PHYSICS_MESH_COPY, t0);
        } catch (Throwable t) {
            failed = true;
            RTBridge.LOGGER.error("[RTBridge] Ray tracing: Physics Mod mesh capture failed, its objects stay out of the RT scene", t);
        }
    }

    public static void onRemove(Model model) {
        if (model != null) meshes.remove(model);
    }

    /** Physics Mod starts preparing this frame's draws. */
    public static void beginFrame() {
        building = new ArrayList<>();
        pendingModel = null;
        Vec3 cam = Minecraft.getInstance().gameRenderer.mainCamera().position();
        latestCamX = cam.x;
        latestCamY = cam.y;
        latestCamZ = cam.z;
        latest = building;
        latestFrame = frameCounter();
    }

    /** Objects outside the view are wanted for their shadows (all ray traced passes are on). */
    public static boolean wantsOffscreen() {
        return !failed && RayTracing.isActive();
    }

    /** An object outside the view: into the RT scene only (Physics Mod does not draw it). */
    public static void onOffscreen(Model model, Matrix4f view, Matrix4f pose, float r, float g, float b) {
        pendingModel = model;
        onTransform(view, pose, r, g, b, model.textureMatrix);
    }

    /** The model of the draw being queued. */
    public static void onModel(Model model) {
        pendingModel = model;
    }

    /** Its transform (pose = view matrix * camera-relative model matrix) and tint. */
    public static void onTransform(Matrix4f view, Matrix4f pose, float r, float g, float b, Matrix4f textureMatrix) {
        long t = CpuTimer.start();
        try {
            onTransform0(view, pose, r, g, b, textureMatrix);
        } finally {
            CpuTimer.add(CpuTimer.PHYSICS_OBJECTS, t);
        }
    }

    private static void onTransform0(Matrix4f view, Matrix4f pose, float r, float g, float b, Matrix4f textureMatrix) {
        Model model = pendingModel;
        pendingModel = null;
        if (failed || model == null || view == null || pose == null || !RayTracing.isActive()) return;
        Mesh mesh = meshes.get(model);
        if (mesh == null) return;
        long texture = model.textureID instanceof VulkanGpuTextureView v ? v.vkImageView() : 0L;
        Matrix4f toCamera = new Matrix4f(view).invertAffine().mul(pose);
        int tint = (Math.clamp(Math.round(r * 255f), 0, 255)) | (Math.clamp(Math.round(g * 255f), 0, 255)) << 8
                | (Math.clamp(Math.round(b * 255f), 0, 255)) << 16 | 0xFF000000;
        // texture matrices other than identity (animated sprites) are applied to the texcoords at capture
        Mesh m = textureMatrix == null || (textureMatrix.properties() & Matrix4f.PROPERTY_IDENTITY) != 0 || isIdentity(textureMatrix)
                ? mesh : null;
        if (m == null) m = withTextureMatrix(model, mesh, textureMatrix);
        building.add(new Instance(m, toCamera, tint, texture));
    }

    // ---- for RtPhysics ------------------------------------------------------------------------------

    /** This frame's objects (positions relative to {@link #cameraX()}..), empty when Physics Mod drew nothing lately. */
    static List<Instance> instances() {
        if (failed || frameCounter() - latestFrame > 2) return List.of();
        return latest;
    }

    static double cameraX() {
        return latestCamX;
    }

    static double cameraY() {
        return latestCamY;
    }

    static double cameraZ() {
        return latestCamZ;
    }

    static int cachedMeshes() {
        return meshes.size();
    }

    // ---- helpers -------------------------------------------------------------------------------------

    private static final Map<Model, Object[]> textureMatrixMeshes = Collections.synchronizedMap(new WeakHashMap<>());

    /** The mesh with its texcoords run through a (non-identity) texture matrix; cached per model while it stays the same. */
    private static Mesh withTextureMatrix(Model model, Mesh mesh, Matrix4f tm) {
        Object[] cached = textureMatrixMeshes.get(model);
        if (cached != null && cached[0] == mesh && ((Matrix4f) cached[1]).equals(tm)) return (Mesh) cached[2];
        int[] texcoords = new int[mesh.texcoords.length];
        for (int i = 0; i < texcoords.length; i++) {
            float u = (mesh.texcoords[i] & 0xFFFF) / 32768f, v = (mesh.texcoords[i] >>> 16) / 32768f;
            float tu = tm.m00() * u + tm.m10() * v + tm.m30(), tv = tm.m01() * u + tm.m11() * v + tm.m31();
            texcoords[i] = packTexcoord(tu, tv);
        }
        Mesh result = new Mesh(mesh.positions, texcoords, mesh.colors, mesh.triangles);
        textureMatrixMeshes.put(model, new Object[]{mesh, new Matrix4f(tm), result});
        return result;
    }

    private static boolean isIdentity(Matrix4f m) {
        return m.equals(new Matrix4f(), 1e-6f);
    }

    private static int packTexcoord(float u, float v) {
        int pu = Math.clamp(Math.round(u * 32768f), 0, 0x7FFF), pv = Math.clamp(Math.round(v * 32768f), 0, 0x7FFF);
        return pu | pv << 16;
    }

    /** Per-channel product of two RGBA8 colours (alpha from the first). */
    static int multiply(int c, int tint) {
        int r = (c & 0xFF) * (tint & 0xFF) / 255;
        int g = (c >>> 8 & 0xFF) * (tint >>> 8 & 0xFF) / 255;
        int b = (c >>> 16 & 0xFF) * (tint >>> 16 & 0xFF) / 255;
        return r | g << 8 | b << 16 | (c & 0xFF000000);
    }

    private static int frameCounter() {
        return SystemTimeUniforms.COUNTER.getAsInt();
    }
}
