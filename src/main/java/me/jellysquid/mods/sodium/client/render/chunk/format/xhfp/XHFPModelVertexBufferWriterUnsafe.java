package me.jellysquid.mods.sodium.client.render.chunk.format.xhfp;

import me.jellysquid.mods.sodium.client.model.vertex.buffer.VertexBufferView;
import me.jellysquid.mods.sodium.client.model.vertex.buffer.VertexBufferWriterUnsafe;
import me.jellysquid.mods.sodium.client.render.chunk.format.DefaultModelVertexFormats;
import me.jellysquid.mods.sodium.client.render.chunk.format.ModelVertexSink;
import me.jellysquid.mods.sodium.client.render.chunk.format.ModelVertexUtil;
import me.jellysquid.mods.sodium.client.util.CompatMemoryUtil;

import static me.jellysquid.mods.sodium.client.render.chunk.format.xhfp.XHFPModelVertexType.STRIDE;

/**
 * Unsafe writer for the extended terrain format. Allocation-free counterpart of
 * {@link XHFPModelVertexBufferWriterNio}.
 */
public class XHFPModelVertexBufferWriterUnsafe extends VertexBufferWriterUnsafe implements ModelVertexSink {
    private final QuadViewTerrain.QuadViewTerrainUnsafe quad = new QuadViewTerrain.QuadViewTerrainUnsafe();

    private int vertexCount;
    private float uSum;
    private float vSum;

    private short blockId = -1;
    private short renderType = -1;
    private int localPosX;
    private int localPosY;
    private int localPosZ;

    public XHFPModelVertexBufferWriterUnsafe(VertexBufferView backingBuffer) {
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
        long i = this.writePointer;

        this.vertexCount++;

        CompatMemoryUtil.memPutShort(i, x);
        CompatMemoryUtil.memPutShort(i + 2, y);
        CompatMemoryUtil.memPutShort(i + 4, z);
        CompatMemoryUtil.memPutInt(i + 8, color);
        CompatMemoryUtil.memPutShort(i + 12, u);
        CompatMemoryUtil.memPutShort(i + 14, v);
        CompatMemoryUtil.memPutShort(i + 16, (short) (light & 0xFFFF));
        CompatMemoryUtil.memPutShort(i + 18, (short) (light >>> 16 & 0xFFFF));

        // mc_Entity: x = block/material id, y = render type. z/w are left to the default (0, 1).
        CompatMemoryUtil.memPutShort(i + 36, materialId);
        CompatMemoryUtil.memPutShort(i + 38, renderType);

        // at_midBlock: block-local vertex position relative to the block centre.
        CompatMemoryUtil.memPutInt(i + 40, packedMidBlock);

        if (this.vertexCount == 4) {
            this.vertexCount = 0;

            // mc_midTexCoord: the midpoint of the quad's UVs, in the same units as the UVs
            // written for gl_MultiTexCoord0.
            float midU = this.uSum * 0.25f;
            float midV = this.vSum * 0.25f;

            CompatMemoryUtil.memPutFloat(i + 20, midU);
            CompatMemoryUtil.memPutFloat(i + 20 - STRIDE, midU);
            CompatMemoryUtil.memPutFloat(i + 20 - STRIDE * 2, midU);
            CompatMemoryUtil.memPutFloat(i + 20 - STRIDE * 3, midU);

            CompatMemoryUtil.memPutFloat(i + 24, midV);
            CompatMemoryUtil.memPutFloat(i + 24 - STRIDE, midV);
            CompatMemoryUtil.memPutFloat(i + 24 - STRIDE * 2, midV);
            CompatMemoryUtil.memPutFloat(i + 24 - STRIDE * 3, midV);

            this.uSum = 0.0f;
            this.vSum = 0.0f;

            this.quad.setup(i, STRIDE);

            int packedNormal = ChunkNormalHelper.computeFaceNormal(this.quad);
            int tangent = ChunkNormalHelper.computeTangent(this.quad, packedNormal);

            CompatMemoryUtil.memPutInt(i + 28, tangent);
            CompatMemoryUtil.memPutInt(i + 28 - STRIDE, tangent);
            CompatMemoryUtil.memPutInt(i + 28 - STRIDE * 2, tangent);
            CompatMemoryUtil.memPutInt(i + 28 - STRIDE * 3, tangent);

            CompatMemoryUtil.memPutInt(i + 32, packedNormal);
            CompatMemoryUtil.memPutInt(i + 32 - STRIDE, packedNormal);
            CompatMemoryUtil.memPutInt(i + 32 - STRIDE * 2, packedNormal);
            CompatMemoryUtil.memPutInt(i + 32 - STRIDE * 3, packedNormal);
        }

        this.advance();
    }
}
