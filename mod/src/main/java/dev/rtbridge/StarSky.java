package dev.rtbridge;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import org.lwjgl.system.MemoryUtil;

import java.io.InputStream;
import java.nio.ByteBuffer;

/**
 * The night sky data for the shader pack (lib/StarSky.inc): the Yale Bright Star Catalogue's stars sorted into
 * cube-face cells, and the Milky Way map (NASA SVS Deep Star Maps 2020; Gaia DR2: ESA/Gaia/DPAC), baked offline by
 * tools/sky/bake.py into assets/rtbridge/sky/sky.bin. Written into the pack's bufferObject.8 once per buffer, i.e.
 * once per shader pack (re)load, at the start of the level rendering (no render pass open). Without this the buffer
 * stays zero and the pack keeps the vanilla stars.
 */
public final class StarSky {
    static final int PACK_BUFFER = 8;
    private static final String RESOURCE = "/assets/rtbridge/sky/sky.bin";
    private static ByteBuffer data;
    private static boolean loadFailed, writeFailed;
    private static GpuBuffer written;
    private static int state = -1;

    private StarSky() {
    }

    private static ByteBuffer data() {
        if (data != null || loadFailed) return data;
        try (InputStream in = StarSky.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IllegalStateException(RESOURCE + " missing from the mod jar");
            byte[] bytes = in.readAllBytes();
            data = MemoryUtil.memAlloc(bytes.length).put(bytes).flip();
        } catch (Throwable t) {
            loadFailed = true;
            RTBridge.LOGGER.warn("[RTBridge] Night sky: could not load the star data ({}): the pack keeps the vanilla stars", t.toString());
        }
        return data;
    }

    private static GpuBuffer packBuffer() {
        try {
            if (Iris.getPipelineManager().getPipelineNullable()
                    instanceof IrisRenderingPipeline pipeline && pipeline.getStorageBuffers() != null) {
                var ssbo = pipeline.getStorageBuffers().getBuffer(PACK_BUFFER);
                if (ssbo != null) return ssbo.buffer();
            }
        } catch (Throwable ignored) {
            // no Iris pipeline (yet), or a pack without the buffer
        }
        return null;
    }

    /** Start of the level rendering: a new pack buffer gets the data. */
    public static void beforeLevel() {
        if (writeFailed) return;
        GpuBuffer target = packBuffer();
        if (target == null || target == written) {
            if (target == null && state != 0) {
                state = 0;
                written = null;
            }
            return;
        }
        ByteBuffer d = data();
        if (d == null) return;
        written = target;
        if (target.size() < d.remaining()) {
            RTBridge.LOGGER.warn("[RTBridge] Night sky: the pack's bufferObject.{} has {} bytes, the star data needs {}: vanilla stars",
                    PACK_BUFFER, target.size(), d.remaining());
            return;
        }
        try {
            RenderSystem.getDevice().createCommandEncoder().writeToBuffer(target.slice(0, d.remaining()), d.duplicate());
            state = 1;
            RTBridge.LOGGER.info("[RTBridge] Night sky: {} stars and the Milky Way written to the pack (bufferObject.{}, {} MB)",
                    d.getInt(40), PACK_BUFFER, String.format("%.1f", d.remaining() / 1048576.0));
        } catch (Throwable t) {
            writeFailed = true;
            RTBridge.LOGGER.warn("[RTBridge] Night sky: could not write the star data ({}): the pack keeps the vanilla stars", t.toString());
        }
    }
}
