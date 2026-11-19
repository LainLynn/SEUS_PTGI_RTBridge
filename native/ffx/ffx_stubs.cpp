// Built on every platform.
// The VK backend's interface table references AMD's frame-interpolation swapchain, which we do not use (the mod
// presents through its own present thread). Only the FSR3 wrapper context calls it; we use the components directly.
#include <FidelityFX/host/backends/vk/ffx_vk.h>

FFX_API FfxErrorCode ffxSetFrameGenerationConfigToSwapchainVK(FfxFrameGenerationConfig const *) {
    return FFX_ERROR_INVALID_ARGUMENT;
}
