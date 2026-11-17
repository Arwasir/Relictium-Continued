package me.jellysquid.mods.sodium.client.render.chunk.format.xhfp;

import me.jellysquid.mods.sodium.client.model.vertex.buffer.VertexBufferView;
import me.jellysquid.mods.sodium.client.model.vertex.buffer.VertexBufferWriterNio;
import me.jellysquid.mods.sodium.client.render.chunk.format.DefaultModelVertexFormats;
import me.jellysquid.mods.sodium.client.render.chunk.format.ModelVertexSink;
import me.jellysquid.mods.sodium.client.render.chunk.format.ModelVertexUtil;

import java.nio.ByteBuffer;

import static me.jellysquid.mods.sodium.client.render.chunk.format.xhfp.XHFPModelVertexType.STRIDE;

/**
 * Safe writer for the extended terrain format.
 *
 * <p>Position/colour/texture/light are written per vertex exactly like
 * {@code HFPModelVertexBufferWriterNio}. The quad-wide data ({@code mc_midTexCoord}, the face
 * normal, the tangent and {@code at_midBlock}) is filled in when the fourth vertex of a quad
 * arrives, because it can only be computed from all four vertices.</p>
 */
public class XHFPModelVertexBufferWriterNio extends VertexBufferWriterNio implements ModelVertexSink {
    private final QuadViewTerrain.QuadViewTerrainNio quad = new QuadViewTerrain.QuadViewTerrainNio();

    private int vertexCount;
    private float uSum;
    private float vSum;

    private short blockId = -1;
    private short renderType = -1;
    private int localPosX;
    private int localPosY;
    private int localPosZ;

    public XHFPModelVertexBufferWriterNio(VertexBufferView backingBuffer) {
        super(backingBuffer, DefaultModelVertexFormats.MODEL_VERTEX_XHFP);
    }

    @Override
    public void setBlockContext(short blockId, short renderType, int localX, int localY, int localZ) {
        this.blockId = blockId;
        this.renderType = renderType;
        this.localPosX = localX;
        this.localPosY = localY;
        this.localPosZ = localZ;
    }

    @Override
    public void writeQuad(float x, float y, float z, int color, float u, float v, int light) {
        this.uSum += u;
        this.vSum += v;

        this.writeQuadInternal(
                ModelVertexUtil.denormalizeVertexPositionFloatAsShort(x),
                ModelVertexUtil.denormalizeVertexPositionFloatAsShort(y),
                ModelVertexUtil.denormalizeVertexPositionFloatAsShort(z),
                color,
                ModelVertexUtil.denormalizeVertexTextureFloatAsShort(u),
                ModelVertexUtil.denormalizeVertexTextureFloatAsShort(v),
                light,
                this.blockId,
                this.renderType,
                ChunkVertexData.computeMidBlock(x, y, z, this.localPosX, this.localPosY, this.localPosZ)
        );
    }

    private void writeQuadInternal(short x, short y, short z, int color, short u, short v, int light,
                                   short materialId, short renderType, int packedMidBlock) {
        int i = this.writeOffset;

        ByteBuffer buffer = this.byteBuffer;

        this.vertexCount++;

        buffer.putShort(i, x);
        buffer.putShort(i + 2, y);
        buffer.putShort(i + 4, z);
        buffer.putInt(i + 8, color);
        buffer.putShort(i + 12, u);
        buffer.putShort(i + 14, v);
        buffer.putShort(i + 16, (short) (light & 0xFFFF));
        buffer.putShort(i + 18, (short) (light >>> 16 & 0xFFFF));

        // mc_Entity: x = block/material id, y = render type. z/w are left to the default (0, 1).
        buffer.putShort(i + 36, materialId);
        buffer.putShort(i + 38, renderType);

        // at_midBlock: block-local vertex position relative to the block centre.
        buffer.putInt(i + 40, packedMidBlock);

        if (this.vertexCount == 4) {
            this.vertexCount = 0;

            // mc_midTexCoord: the midpoint of the quad's UVs, in the same units as the UVs
            // written for gl_MultiTexCoord0.
            float midU = this.uSum * 0.25f;
            float midV = this.vSum * 0.25f;

            buffer.putFloat(i + 20, midU);
            buffer.putFloat(i + 20 - STRIDE, midU);
            buffer.putFloat(i + 20 - STRIDE * 2, midU);
            buffer.putFloat(i + 20 - STRIDE * 3, midU);

            buffer.putFloat(i + 24, midV);
            buffer.putFloat(i + 24 - STRIDE, midV);
            buffer.putFloat(i + 24 - STRIDE * 2, midV);
            buffer.putFloat(i + 24 - STRIDE * 3, midV);

            this.uSum = 0.0f;
            this.vSum = 0.0f;

            this.quad.setup(buffer, i, STRIDE);

            int packedNormal = ChunkNormalHelper.computeFaceNormal(this.quad);
            int tangent = ChunkNormalHelper.computeTangent(this.quad, packedNormal);

            buffer.putInt(i + 28, tangent);
            buffer.putInt(i + 28 - STRIDE, tangent);
            buffer.putInt(i + 28 - STRIDE * 2, tangent);
            buffer.putInt(i + 28 - STRIDE * 3, tangent);

            buffer.putInt(i + 32, packedNormal);
            buffer.putInt(i + 32 - STRIDE, packedNormal);
            buffer.putInt(i + 32 - STRIDE * 2, packedNormal);
            buffer.putInt(i + 32 - STRIDE * 3, packedNormal);
        }

        this.advance();
    }
}
