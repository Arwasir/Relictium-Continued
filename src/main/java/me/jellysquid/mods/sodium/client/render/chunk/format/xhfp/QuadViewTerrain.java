package me.jellysquid.mods.sodium.client.render.chunk.format.xhfp;

import me.jellysquid.mods.sodium.client.util.CompatMemoryUtil;

import java.nio.ByteBuffer;

/**
 * Reads the quad that was just written into the extended terrain vertex buffer, so the face
 * normal and tangent can be computed from the same encoded data the shader will receive.
 * Positions are re-normalized to the 0..32 range and texture coordinates to 0..1.
 */
public abstract class QuadViewTerrain implements ChunkQuadView {
    long writePointer;
    int stride;

    private static float normalizeVertexTextureShortAsFloat(short value) {
        return (value & 0xFFFF) * (1.0f / 32768.0f);
    }

    private static float normalizeVertexPositionShortAsFloat(short value) {
        return (value & 0xFFFF) * (1.0f / 65535.0f);
    }

    @Override
    public float x(int index) {
        return normalizeVertexPositionShortAsFloat(getShort(writePointer - stride * (3L - index)));
    }

    @Override
    public float y(int index) {
        return normalizeVertexPositionShortAsFloat(getShort(writePointer + 2 - stride * (3L - index)));
    }

    @Override
    public float z(int index) {
        return normalizeVertexPositionShortAsFloat(getShort(writePointer + 4 - stride * (3L - index)));
    }

    @Override
    public float u(int index) {
        return normalizeVertexTextureShortAsFloat(getShort(writePointer + 12 - stride * (3L - index)));
    }

    @Override
    public float v(int index) {
        return normalizeVertexTextureShortAsFloat(getShort(writePointer + 14 - stride * (3L - index)));
    }

    abstract short getShort(long writePointer);

    public static class QuadViewTerrainUnsafe extends QuadViewTerrain {
        public void setup(long writePointer, int stride) {
            this.writePointer = writePointer;
            this.stride = stride;
        }

        @Override
        short getShort(long writePointer) {
            return CompatMemoryUtil.memGetShort(writePointer);
        }
    }

    public static class QuadViewTerrainNio extends QuadViewTerrain {
        private ByteBuffer buffer;

        public void setup(ByteBuffer buffer, int writeOffset, int stride) {
            this.buffer = buffer;
            this.writePointer = writeOffset;
            this.stride = stride;
        }

        @Override
        short getShort(long writePointer) {
            return buffer.getShort((int) writePointer);
        }
    }
}
