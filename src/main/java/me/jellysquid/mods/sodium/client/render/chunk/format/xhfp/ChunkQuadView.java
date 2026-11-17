package me.jellysquid.mods.sodium.client.render.chunk.format.xhfp;

/**
 * Read-only view over the four vertices of a quad in the extended terrain format. Used by the
 * normal/tangent computation after the fourth vertex has been written.
 */
public interface ChunkQuadView {
    float x(int index);

    float y(int index);

    float z(int index);

    float u(int index);

    float v(int index);
}
