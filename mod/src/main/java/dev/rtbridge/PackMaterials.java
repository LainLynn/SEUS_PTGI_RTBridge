package dev.rtbridge;

/**
 * The patched SEUS pack's voxel material codes, computed from a block's mc_Entity id (block.properties) exactly like
 * the pack's shadow.vsh does for its path tracing voxels. The ray traced GI hands these codes to the pack's lighting
 * pass, which treats them like voxel hits (light sources, directional light blocks, block shapes...).
 *
 * 30 = ordinary block, 31 = light-emitting block, 32..35 = directional light blocks, 36 = redstone-like glow,
 * 37 = stained glass, 38 = leaves, 39 = ice, 40..253 = shaped blocks, 241 = small light source (torches, lanterns,
 * candles...: the pack's GI rays pass through them and pick up their glow).
 */
final class PackMaterials {
    static final int ORDINARY = 30;
    static final int GLOW_SOURCE = 241;
    static final int STAINED_GLASS = 37;
    /** Not a pack code: geometry every ray passes through untouched (water). */
    static final int PASS_THROUGH = 255;

    private PackMaterials() {
    }

    /** Iris packs a vertex's block id as ((id + 1) << 1) | renderTypeBit; 0 = no id. */
    static int blockIdFromVertex(int packed) {
        return (packed >>> 1) - 1;
    }

    static int voxelMaterial(int id) {
        int m = ORDINARY;
        if (id == 74) m = 36;
        if (id == 79 || id == 90 || id == 95 || id == 160 || id == 165) m = 37;
        if (id == 18 || id == 161) m = 38;
        if (id == 20) m = 39;
        if ((id >= 50 && id <= 53) || id == 76 || id == 93 || id == 117 || id == 138 || (id >= 147 && id <= 150)
                || (id >= 185 && id <= 192) || (id >= 197 && id <= 199)) m = GLOW_SOURCE;
        if (id == 10 || id == 11 || id == 89 || id == 91 || id == 92 || id == 124 || id == 169
                || (id >= 181 && id <= 184) || id == 213 || id == 1001) m = 31;
        if (id == 1001) m = GLOW_SOURCE;
        // GLOWING_LAPIS_LAZULI_BLOCK, GLOWING_REDSTONE_BLOCK, GLOWING_EMERALD_BLOCK (on by default in the pack)
        if (id == 22 || id == 152 || id == 133) m = 31;
        if (id >= 193 && id <= 196) m = id - 161;
        if (id >= 256 && id <= 469) m = id - 216;
        return m;
    }
}
