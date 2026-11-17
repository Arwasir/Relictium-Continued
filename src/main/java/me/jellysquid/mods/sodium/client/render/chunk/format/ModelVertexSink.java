package me.jellysquid.mods.sodium.client.render.chunk.format;

import me.jellysquid.mods.sodium.client.model.vertex.VertexSink;

public interface ModelVertexSink extends VertexSink {
    /**
     * Writes a quad vertex to this sink.
     * @param x The x-position of the vertex
     * @param y The y-position of the vertex
     * @param z The z-position of the vertex
     * @param color The ABGR-packed color of the vertex
     * @param u The u-texture of the vertex
     * @param v The y-texture of the vertex
     * @param light The packed light-map coordinates of the vertex
     */
    void writeQuad(float x, float y, float z, int color, float u, float v, int light);

    /**
     * Publishes the block context for the next quads written to this sink. Formats without the
     * OptiFine/Iris extended attributes ignore this; the extended terrain format uses it to fill
     * {@code mc_Entity} and {@code at_midBlock}.
     *
     * @param blockId The material id (pack {@code block.properties} id, or the raw block id)
     * @param renderType The ShadersMod render type (-1 for blocks, 1 for fluids)
     * @param localX The block-local x position within the chunk section
     * @param localY The block-local y position within the chunk section
     * @param localZ The block-local z position within the chunk section
     */
    default void setBlockContext(short blockId, short renderType, int localX, int localY, int localZ) {
        // Not every vertex format carries the extended attributes.
    }
}
