package me.jellysquid.mods.sodium.client.render.chunk.format.xhfp;

/**
 * Packing helpers for the per-quad data of the extended terrain format.
 */
public final class ChunkVertexData {
    /**
     * Render type written to {@code mc_Entity.y} for normal block geometry.
     */
    public static final short BLOCK_RENDER_TYPE = -1;

    /**
     * Render type written to {@code mc_Entity.y} for fluids. Matches the pre-1.8 ShadersMod
     * behaviour every OptiFine-era pack is written against.
     */
    public static final short FLUID_RENDER_TYPE = 1;

    private ChunkVertexData() {
    }

    /**
     * Packs the vertex position relative to the block centre into the three bytes of
     * {@code at_midBlock}. The fourth byte is reserved for the block light value.
     */
    public static int computeMidBlock(float x, float y, float z, int localPosX, int localPosY, int localPosZ) {
        return packMidBlock(
                localPosX + 0.5f - x,
                localPosY + 0.5f - y,
                localPosZ + 0.5f - z
        );
    }

    private static int packMidBlock(float x, float y, float z) {
        return ((int) (x * 64.0f) & 0xFF)
                | (((int) (y * 64.0f) & 0xFF) << 8)
                | (((int) (z * 64.0f) & 0xFF) << 16);
    }
}
