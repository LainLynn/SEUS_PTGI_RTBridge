package dev.rtbridge;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;

import static org.lwjgl.vulkan.VK10.vkGetPhysicalDeviceProperties;

/**
 * Byte offsets in the RT passes' push constants (the shaders' {@code Params} block): the part RtGiPass and RtShadowPass
 * have in common, the matrices RtRainPass too. Each pass names the rest of its block itself.
 */
final class PushConstants {
    static final int PROJECTION_INVERSE = 0; // mat4
    static final int VIEW_INVERSE = 64;      // mat4
    static final int CAMERA_OFFSET = 128;    // vec4: camera position - TLAS origin, longest ray
    static final int LIGHT = 144;            // vec4: direction to the sun / moon, tan(angular radius) (lit haze: the fog)
    static final int SCREEN = 160;           // vec4: jitter, 1 / width, 1 / height (light cache: the camera's fraction)
    static final int REGION = 176;           // ivec4: width, height, frame, flags
    static final int SECTION_TABLE = 192;    // uvec2: buffer address

    private PushConstants() {
    }

    /** Throws when the device takes fewer bytes of push constants (Vulkan guarantees only 128 before 1.4). */
    static void require(RayTracing rt, int size) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(rt.vk.getPhysicalDevice(), props);
            int limit = props.limits().maxPushConstantsSize();
            if (limit < size) throw new IllegalStateException("push constant limit " + limit + " < " + size);
        }
    }
}
