package me.jellysquid.mods.sodium.client.render.chunk.format.hfp;

import me.jellysquid.mods.sodium.client.gl.attribute.GlVertexAttributeFormat;
import me.jellysquid.mods.sodium.client.gl.attribute.GlVertexFormat;
import me.jellysquid.mods.sodium.client.model.vertex.buffer.VertexBufferView;
import me.jellysquid.mods.sodium.client.model.vertex.type.BlittableVertexType;
import me.jellysquid.mods.sodium.client.model.vertex.type.ChunkVertexType;
import me.jellysquid.mods.sodium.client.render.chunk.format.ChunkMeshAttribute;
import me.jellysquid.mods.sodium.client.render.chunk.format.ModelVertexSink;
import net.minecraft.client.renderer.BufferBuilder;

/**
 * Half-precision PBR vertex format with normal and tangent data for shader packs.
 * 28 bytes per vertex.
 *
 * Layout:
 *   POSITION:  UNSIGNED_SHORT x3 (offset 0, scale 32/65536)
 *   COLOR:     UNSIGNED_BYTE x4  (offset 8)
 *   TEXTURE:   UNSIGNED_SHORT x2 (offset 12, scale 1/32768)
 *   LIGHT:     UNSIGNED_SHORT x2 (offset 16)
 *   NORMAL:    BYTE x3           (offset 20, normalized)
 *   TANGENT:   BYTE x4           (offset 23, normalized)
 */
public class HFPModelVertexTypePBR implements ChunkVertexType {
    public static final GlVertexFormat<ChunkMeshAttribute> VERTEX_FORMAT =
            GlVertexFormat.builder(ChunkMeshAttribute.class, 28)
                    .addElement(ChunkMeshAttribute.POSITION, 0, GlVertexAttributeFormat.UNSIGNED_SHORT, 3, false)
                    .addElement(ChunkMeshAttribute.COLOR, 8, GlVertexAttributeFormat.UNSIGNED_BYTE, 4, true)
                    .addElement(ChunkMeshAttribute.TEXTURE, 12, GlVertexAttributeFormat.UNSIGNED_SHORT, 2, false)
                    .addElement(ChunkMeshAttribute.LIGHT, 16, GlVertexAttributeFormat.UNSIGNED_SHORT, 2, true)
                    .addElement(ChunkMeshAttribute.NORMAL, 20, GlVertexAttributeFormat.BYTE, 3, true)
                    .addElement(ChunkMeshAttribute.TANGENT, 23, GlVertexAttributeFormat.BYTE, 4, true)
                    .build();

    public static final float MODEL_SCALE = HFPModelVertexType.MODEL_SCALE;
    public static final float TEXTURE_SCALE = HFPModelVertexType.TEXTURE_SCALE;

    @Override
    public ModelVertexSink createFallbackWriter(BufferBuilder consumer) {
        throw new UnsupportedOperationException();
    }

    @Override
    public ModelVertexSink createBufferWriter(VertexBufferView buffer, boolean direct) {
        // TODO: Implement PBR vertex writers that write normal + tangent data
        throw new UnsupportedOperationException("PBR vertex writers not yet implemented");
    }

    @Override
    public BlittableVertexType<ModelVertexSink> asBlittable() {
        return this;
    }

    @Override
    public GlVertexFormat<ChunkMeshAttribute> getCustomVertexFormat() {
        return VERTEX_FORMAT;
    }

    @Override
    public float getModelScale() {
        return MODEL_SCALE;
    }

    @Override
    public float getTextureScale() {
        return TEXTURE_SCALE;
    }
}
