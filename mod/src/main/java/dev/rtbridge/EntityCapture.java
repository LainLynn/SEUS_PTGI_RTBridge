package dev.rtbridge;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import com.mojang.renderpearl.api.vertex.VertexFormatElement;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.rtbridge.mixin.entities.StagedDrawAccessor;
import dev.rtbridge.mixin.entities.StagedVertexBufferAccessor;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.irisshaders.iris.shadows.ShadowRenderer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Entities and block entities for the ray traced sun shadows. Iris's shadow pass already builds them from the sun's
 * point of view (entities off screen that cast shadows into view, the player in first person): their vertices are
 * picked up here, on the CPU, just before Minecraft uploads them, and turned back into camera-relative world space
 * (the shadow pass bakes the shadow model-view matrix into them). With all ray traced passes running, the shadow
 * pass then skips drawing them.
 *
 * Every captured quad gets the scene's 36-byte record (4 packed texture coordinates, 4 colours, material) with
 * material {@link #MATERIAL_ENTITY} and the index of its texture (bits 8..15) so the shadow rays can alpha-test it.
 */
public final class EntityCapture {
    static final int MATERIAL_ENTITY = 254;
    /** Textures the shadow rays can alpha-test per frame (more: those quads count as solid). */
    static final int MAX_TEXTURES = 64;
    static final int NO_TEXTURE = 255;
    private static final int MAX_QUADS = 400_000;

    /** Render types that are solid surfaces of entities / block entities / items / moving blocks. */
    private static final Set<String> SOLID_TYPES = Set.of(
            "entity_solid", "entity_cutout", "entity_cutout_cull", "entity_cutout_dissolve", "entity_translucent",
            "entity_translucent_cull_item_target", "item_cutout", "item_translucent", "armor_cutout_no_cull",
            "solid_moving_block", "cutout_moving_block");

    /** One frame of captured geometry (positions relative to {@link #camX}.. in world axes). */
    static final class Frame {
        ByteBuffer positions; // 12 bytes per vertex
        ByteBuffer quads;     // RtScene.QUAD_RECORD_BYTES per quad
        int quadCount;
        double camX, camY, camZ;
        long[] textureViews = new long[0];

        void free() {
            if (positions != null) MemoryUtil.memFree(positions);
            if (quads != null) MemoryUtil.memFree(quads);
            positions = quads = null;
        }
    }

    private static boolean capturing, failed;
    private static boolean cameraSet;
    private static double camX, camY, camZ;
    private static final Map<StagedVertexBuffer.Draw, PreparedRenderType> drawTypes = new IdentityHashMap<>();
    private static Frame latest;
    /** Frame counter of the last successful capture (the shadow pass may skip drawing what was captured). */
    private static int lastCaptureFrame = Integer.MIN_VALUE / 2;
    private static final Set<String> loggedTypes = new HashSet<>();
    private static boolean loggedFirst;

    private EntityCapture() {
    }

    // ---- hooks ---------------------------------------------------------------------------------------

    /** Iris's shadow pass hands its camera position to renderEntities. */
    public static void setCamera(double x, double y, double z) {
        camX = x;
        camY = y;
        camZ = z;
        cameraSet = true;
    }

    /** Iris's shadow pass is about to prepare (build + upload) its entity geometry. */
    public static void begin() {
        drawTypes.clear();
        capturing = !failed && RayTracing.isActive();
    }

    public static void end() {
        capturing = false;
        cameraSet = false;
        drawTypes.clear();
    }

    /** A feature renderer group started a new draw for a render type. */
    public static void onDraw(StagedVertexBuffer.Draw draw, PreparedRenderType type) {
        if (capturing && draw != null && type != null) drawTypes.put(draw, type);
    }

    /** Right before the staged vertices go to the GPU (their CPU copies are freed then). */
    public static void beforeUpload(StagedVertexBuffer buffer) {
        if (!capturing) return;
        long started = CpuTimer.start();
        try {
            capture(buffer);
            CpuTimer.add(CpuTimer.ENTITY_CAPTURE, started);
        } catch (Throwable t) {
            failed = true;
            RTBridge.LOGGER.error("[RTBridge] Ray tracing: entity capture failed, entities stay out of the RT scene", t);
        }
    }

    /** The captured geometry of this frame's shadow pass can replace drawing it into the shadow map. */
    public static boolean capturedThisFrame() {
        return !failed && lastCaptureFrame == net.irisshaders.iris.uniforms.SystemTimeUniforms.COUNTER.getAsInt();
    }

    /** The latest captured frame (ownership passes to the caller), or null. */
    static Frame take() {
        Frame f = latest;
        latest = null;
        return f;
    }

    // ---- capture -------------------------------------------------------------------------------------

    private static void capture(StagedVertexBuffer buffer) {
        if (!cameraSet) {
            Vec3 c = Minecraft.getInstance().gameRenderer.mainCamera().position();
            setCamera(c.x, c.y, c.z);
        }
        Matrix4f toWorld = new Matrix4f(ShadowRenderer.MODELVIEW).invert();

        // Pass 1: count quads of usable draws.
        ((StagedVertexBufferAccessor) buffer).rtBridge$finishLastVertexBuilder();
        List<StagedVertexBuffer.Draw> draws = ((StagedVertexBufferAccessor) buffer).rtBridge$draws();
        int totalQuads = 0;
        for (StagedVertexBuffer.Draw draw : draws) {
            if (usable(draw) != null) totalQuads += ((StagedDrawAccessor) draw).rtBridge$vertexCount() / 4;
        }
        totalQuads = Math.min(totalQuads, MAX_QUADS);

        Frame frame = new Frame();
        frame.camX = camX;
        frame.camY = camY;
        frame.camZ = camZ;
        if (totalQuads > 0) {
            frame.positions = MemoryUtil.memAlloc(totalQuads * 48);
            frame.quads = MemoryUtil.memAlloc(totalQuads * RtScene.QUAD_RECORD_BYTES);
        }
        Long2IntOpenHashMap textureIndex = new Long2IntOpenHashMap();
        textureIndex.defaultReturnValue(-1);
        long[] textures = new long[MAX_TEXTURES];
        int textureCount = 0;
        int quad = 0;
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, minZ = Float.MAX_VALUE, maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE, maxZ = -Float.MAX_VALUE;

        for (StagedVertexBuffer.Draw draw : draws) {
            if (quad >= totalQuads) break;
            PreparedRenderType type = usable(draw);
            if (type == null) continue;
            StagedDrawAccessor d = (StagedDrawAccessor) draw;
            VertexFormat format = d.rtBridge$format();
            int stride = format.getVertexSize();
            int posOffset = format.getElement("Position").offset();
            VertexFormatElement uv = format.getElement("UV0");
            VertexFormatElement color = format.contains("Color") ? format.getElement("Color") : null;
            boolean colorBytes = color != null && color.format() == GpuFormat.RGBA8_UNORM;

            int tex = NO_TEXTURE;
            for (PreparedRenderType.Texture t : type.textures()) {
                if (!"Sampler0".equals(t.name()) || !(t.textureView() instanceof VulkanGpuTextureView view)) continue;
                long handle = view.vkImageView();
                int index = textureIndex.get(handle);
                if (index < 0 && textureCount < RtPhysics.FIRST_TEXTURE_SLOT) {
                    index = textureCount++;
                    textures[index] = handle;
                    textureIndex.put(handle, index);
                }
                if (index >= 0) tex = index;
            }
            int material = MATERIAL_ENTITY | tex << 8;

            for (ByteBufferBuilder.Result slice : d.rtBridge$vertexBufferSlices()) {
                ByteBuffer bytes = slice.byteBuffer();
                long base = MemoryUtil.memAddress(bytes);
                int vertices = bytes.remaining() / stride;
                for (int v0 = 0; v0 + 3 < vertices && quad < totalQuads; v0 += 4, quad++) {
                    long pos = MemoryUtil.memAddress(frame.positions) + quad * 48L;
                    long rec = MemoryUtil.memAddress(frame.quads) + (long) quad * RtScene.QUAD_RECORD_BYTES;
                    for (int k = 0; k < 4; k++) {
                        long vp = base + (long) (v0 + k) * stride;
                        float sx = MemoryUtil.memGetFloat(vp + posOffset), sy = MemoryUtil.memGetFloat(vp + posOffset + 4), sz = MemoryUtil.memGetFloat(vp + posOffset + 8);
                        float wx = toWorld.m00() * sx + toWorld.m10() * sy + toWorld.m20() * sz + toWorld.m30();
                        float wy = toWorld.m01() * sx + toWorld.m11() * sy + toWorld.m21() * sz + toWorld.m31();
                        float wz = toWorld.m02() * sx + toWorld.m12() * sy + toWorld.m22() * sz + toWorld.m32();
                        MemoryUtil.memPutFloat(pos + k * 12L, wx);
                        MemoryUtil.memPutFloat(pos + k * 12L + 4, wy);
                        MemoryUtil.memPutFloat(pos + k * 12L + 8, wz);
                        minX = Math.min(minX, wx); minY = Math.min(minY, wy); minZ = Math.min(minZ, wz);
                        maxX = Math.max(maxX, wx); maxY = Math.max(maxY, wy); maxZ = Math.max(maxZ, wz);
                        float u = MemoryUtil.memGetFloat(vp + uv.offset()), w = MemoryUtil.memGetFloat(vp + uv.offset() + 4);
                        int pu = Math.clamp(Math.round(u * 32768f), 0, 0x7FFF), pv = Math.clamp(Math.round(w * 32768f), 0, 0x7FFF);
                        MemoryUtil.memPutInt(rec + k * 4L, pu | pv << 16);
                        MemoryUtil.memPutInt(rec + 16 + k * 4L, colorBytes ? MemoryUtil.memGetInt(vp + color.offset()) : -1);
                    }
                    MemoryUtil.memPutInt(rec + 32, material);
                }
            }
        }
        frame.quadCount = quad;
        frame.textureViews = java.util.Arrays.copyOf(textures, textureCount);
        if (latest != null) latest.free();
        latest = frame;
        lastCaptureFrame = net.irisshaders.iris.uniforms.SystemTimeUniforms.COUNTER.getAsInt();
        if (!loggedFirst && quad > 0) {
            loggedFirst = true;
            RTBridge.LOGGER.info("[RTBridge] Ray tracing: entities from the shadow pass ({} quads, {} textures; bounds {} {} {} .. {} {} {} around the camera)",
                    quad, textureCount, Math.round(minX), Math.round(minY), Math.round(minZ), Math.round(maxX), Math.round(maxY), Math.round(maxZ));
        }
    }

    /** The draw's render type if it is a solid entity surface with float positions / texture coordinates in quads. */
    private static PreparedRenderType usable(StagedVertexBuffer.Draw draw) {
        PreparedRenderType type = drawTypes.get(draw);
        if (type == null) return null;
        StagedDrawAccessor d = (StagedDrawAccessor) draw;
        String name = type.name();
        boolean solid = SOLID_TYPES.contains(name);
        if (loggedTypes.add(name))
            RTBridge.LOGGER.info("[RTBridge] Ray tracing: shadow pass render type '{}' ({}, {})", name, d.rtBridge$primitiveTopology(),
                    solid ? "into the RT scene" : "skipped");
        if (!solid || d.rtBridge$primitiveTopology() != PrimitiveTopology.QUADS) return null;
        VertexFormat format = d.rtBridge$format();
        if (!format.contains("Position") || !format.contains("UV0")) return null;
        if (format.getElement("Position").format() != GpuFormat.RGB32_FLOAT || format.getElement("UV0").format() != GpuFormat.RG32_FLOAT) return null;
        return type;
    }
}
