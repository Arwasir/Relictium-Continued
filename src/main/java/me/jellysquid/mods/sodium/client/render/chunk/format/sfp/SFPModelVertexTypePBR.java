package me.jellysquid.mods.sodium.client.render.chunk.format.sfp;

import me.jellysquid.mods.sodium.client.gl.attribute.GlVertexAttributeFormat;
import me.jellysquid.mods.sodium.client.gl.attribute.GlVertexFormat;
import me.jellysquid.mods.sodium.client.model.vertex.buffer.VertexBufferView;
import me.jellysquid.mods.sodium.client.model.vertex.type.BlittableVertexType;
import me.jellysquid.mods.sodium.client.model.vertex.type.ChunkVertexType;
import me.jellysquid.mods.sodium.client.render.chunk.format.ChunkMeshAttribute;
import me.jellysquid.mods.sodium.client.render.chunk.format.ModelVertexSink;
import net.minecraft.client.renderer.BufferBuilder;

/**
 * Single-precision PBR vertex format with normal and tangent data for shader packs.
 * 48 bytes per vertex.
 *
 * Layout:
 *   POSITION:  FLOAT x3          (offset 0)
 *   COLOR:     UNSIGNED_BYTE x4  (offset 12)
 *   TEXTURE:   FLOAT x2          (offset 16)
 *   LIGHT:     UNSIGNED_SHORT x2 (offset 24)
 *   NORMAL:    FLOAT x3          (offset 28)
 *   TANGENT:   FLOAT x4          (offset 40)
 */
public class SFPModelVertexTypePBR implements ChunkVertexType {
    public static final GlVertexFormat<ChunkMeshAttribute> VERTEX_FORMAT =
            GlVertexFormat.builder(ChunkMeshAttribute.class, 56)
                    .addElement(ChunkMeshAttribute.POSITION, 0, GlVertexAttributeFormat.FLOAT, 3, false)
                    .addElement(ChunkMeshAttribute.COLOR, 12, GlVertexAttributeFormat.UNSIGNED_BYTE, 4, true)
                    .addElement(ChunkMeshAttribute.TEXTURE, 16, GlVertexAttributeFormat.FLOAT, 2, false)
                    .addElement(ChunkMeshAttribute.LIGHT, 24, GlVertexAttributeFormat.UNSIGNED_SHORT, 2, true)
                    .addElement(ChunkMeshAttribute.NORMAL, 28, GlVertexAttributeFormat.FLOAT, 3, false)
                    .addElement(ChunkMeshAttribute.TANGENT, 40, GlVertexAttributeFormat.FLOAT, 4, false)
                    .build();

    public static final float MODEL_SCALE = SFPModelVertexType.MODEL_SCALE;
    public static final float TEXTURE_SCALE = SFPModelVertexType.TEXTURE_SCALE;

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
