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

/** Distant Horizons' render sections: their opaque quads for the RT scene (DhCapture), before DH uploads them. */
@Mixin(value = LodBufferContainer.class, remap = false)
abstract class LodBufferContainerMixin {
    @Shadow @Final public DhApiVec3i minCornerBlockPos;

    @Inject(method = "tryMakeAndUploadBuffersAsync", at = @At("HEAD"), remap = false)
    private static void rtBridge$capture(long pos, IClientLevelWrapper level, ArrayList<ByteBuffer> opaque, ArrayList<ByteBuffer> transparent,
                                         EDhApiTerrainVertexFormat format, CallbackInfoReturnable<CompletableFuture<LodBufferContainer>> cir) {
        DhCapture.beginUpload(opaque, format.bytesPerVertex, DhSectionPos.getMinCornerBlockX(pos), DhSectionPos.getMinCornerBlockZ(pos),
                DhSectionPos.getBlockWidth(pos));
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
