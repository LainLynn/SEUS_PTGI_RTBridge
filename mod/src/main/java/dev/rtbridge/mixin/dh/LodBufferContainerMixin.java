package dev.rtbridge.mixin.dh;

import com.seibel.distanthorizons.api.enums.rendering.EDhApiTerrainVertexFormat;
import com.seibel.distanthorizons.api.objects.math.DhApiVec3i;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.LodBufferContainer;
import com.seibel.distanthorizons.core.pos.DhSectionPos;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.IClientLevelWrapper;
import dev.rtbridge.DhCapture;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;

/**
 * Distant Horizons' render sections: their opaque quads for the RT scene (DhCapture), before DH uploads them.
 *
 * Two DH generations: up to the Tellus 3.3.5-dev fork the upload takes (opaque, transparent); newer 3.3.5-dev builds
 * (the ones Iris 1.12.1 needs) add a third list, OPAQUE_WITHOUT_SSAO (DH's model quads, e.g. plants). Each handler names
 * its full descriptor, so only the one matching the installed DH applies (defaultRequire 0 skips the other). The
 * without-SSAO list stays out of the RT scene: DH terrain is traced untextured and without alpha test, so plants would
 * become solid quads.
 */
@Mixin(value = LodBufferContainer.class, remap = false)
abstract class LodBufferContainerMixin {
    @Shadow @Final public DhApiVec3i minCornerBlockPos;

    @Inject(method = "tryMakeAndUploadBuffersAsync(JLcom/seibel/distanthorizons/core/wrapperInterfaces/world/IClientLevelWrapper;"
            + "Ljava/util/ArrayList;Ljava/util/ArrayList;Lcom/seibel/distanthorizons/api/enums/rendering/EDhApiTerrainVertexFormat;)"
            + "Ljava/util/concurrent/CompletableFuture;", at = @At("HEAD"), remap = false)
    private static void rtBridge$capture(long pos, IClientLevelWrapper level, ArrayList<ByteBuffer> opaque, ArrayList<ByteBuffer> transparent,
                                         EDhApiTerrainVertexFormat format, CallbackInfoReturnable<CompletableFuture<LodBufferContainer>> cir) {
        rtBridge$begin(pos, opaque, format);
    }

    @Inject(method = "tryMakeAndUploadBuffersAsync(JLcom/seibel/distanthorizons/core/wrapperInterfaces/world/IClientLevelWrapper;"
            + "Ljava/util/ArrayList;Ljava/util/ArrayList;Ljava/util/ArrayList;Lcom/seibel/distanthorizons/api/enums/rendering/EDhApiTerrainVertexFormat;)"
            + "Ljava/util/concurrent/CompletableFuture;", at = @At("HEAD"), remap = false)
    private static void rtBridge$captureWithoutSsao(long pos, IClientLevelWrapper level, ArrayList<ByteBuffer> opaque, ArrayList<ByteBuffer> transparent,
                                                    ArrayList<ByteBuffer> withoutSsao, EDhApiTerrainVertexFormat format,
                                                    CallbackInfoReturnable<CompletableFuture<LodBufferContainer>> cir) {
        rtBridge$begin(pos, opaque, format);
    }

    private static void rtBridge$begin(long pos, ArrayList<ByteBuffer> opaque, EDhApiTerrainVertexFormat format) {
        // the _OFFSET format (Iris 1.12.1 asks for it) carries a sub-block offset + flags at byte 16
        boolean offsets = format == EDhApiTerrainVertexFormat.POS_META_COLOR_MATERIAL_NORMAL_TEXTURE_OFFSET;
        DhCapture.beginUpload(opaque, format.bytesPerVertex, offsets, pos, DhSectionPos.getMinCornerBlockX(pos),
                DhSectionPos.getMinCornerBlockZ(pos), DhSectionPos.getBlockWidth(pos));
    }

    @Inject(method = "<init>", at = @At("RETURN"), remap = false)
    private void rtBridge$attach(CallbackInfo ci) {
        DhCapture.attach(this, minCornerBlockPos.x, minCornerBlockPos.y, minCornerBlockPos.z);
    }

    @Inject(method = "close", at = @At("HEAD"), remap = false)
    private void rtBridge$remove(CallbackInfo ci) {
        DhCapture.remove(this);
    }
}
