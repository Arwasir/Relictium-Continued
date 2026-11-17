package me.jellysquid.mods.sodium.client.render.chunk.format;

public enum ChunkMeshAttribute {
    POSITION,
    COLOR,
    TEXTURE,
    LIGHT,
    NORMAL,
    TANGENT,
    // Iris/OptiFine extended attributes. Appended after the Sodium attributes so the existing
    // ordinals (and therefore every EnumMap-backed GlVertexFormat) stay stable.
    BLOCK_ID,
    MID_TEX_COORD,
    MID_BLOCK
}
