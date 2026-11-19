package dev.rtbridge.mixin.dh;

import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.LodBufferContainer;
import com.seibel.distanthorizons.core.render.RenderBufferHandler;
import com.seibel.distanthorizons.core.render.RenderParam;
import com.seibel.distanthorizons.core.util.objects.SortedArraySet;
import dev.rtbridge.DhCapture;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;

/** The render containers Distant Horizons draws (its render list), for the RT scene (DhCapture / RtDh). */
@Mixin(value = RenderBufferHandler.class, remap = false)
abstract class RenderBufferHandlerMixin {
    @Shadow @Final private SortedArraySet<LodBufferContainer> loadedNearToFarBuffers;

    @Inject(method = "buildRenderList", at = @At("RETURN"), remap = false)
    private void rtBridge$activeContainers(RenderParam param, CallbackInfo ci) {
        int n = loadedNearToFarBuffers.size();
        List<Object> list = new ArrayList<>(n);
        for (int i = 0; i < n; i++) list.add(loadedNearToFarBuffers.get(i));
        DhCapture.setActive(list);
    }
}
