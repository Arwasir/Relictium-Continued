package me.jellysquid.mods.sodium.client.render.chunk.format;

import me.jellysquid.mods.sodium.client.gl.attribute.GlVertexAttributeBinding;
import me.jellysquid.mods.sodium.client.gl.attribute.GlVertexFormat;
import me.jellysquid.mods.sodium.client.gl.shader.ShaderBindingPoint;
import me.jellysquid.mods.sodium.client.render.chunk.shader.ChunkShaderBindingPoints;

/**
 * Builds the OpenGL vertex-attribute binding list for a chunk tessellation.
 *
 * <p>The base Sodium attributes are always present. The Iris/OptiFine extended attributes
 * ({@code NORMAL}, {@code TANGENT}, {@code MID_TEX_COORD}, {@code BLOCK_ID}, {@code MID_BLOCK})
 * are only carried by the extended terrain vertex format, so each one is bound only when the
 * format actually contains it. Binding an attribute that a format does not carry would call
 * {@code glVertexAttribPointer} with a zero component count and leave an enabled array pointing
 * at no buffer, which makes the draw fail with {@code GL_INVALID_OPERATION}.</p>
 */
public final class ChunkAttributeBindings {
    private static final ChunkMeshAttribute[] EXTENDED_ATTRIBUTES = {
            ChunkMeshAttribute.NORMAL,
            ChunkMeshAttribute.TANGENT,
            ChunkMeshAttribute.MID_TEX_COORD,
            ChunkMeshAttribute.BLOCK_ID,
            ChunkMeshAttribute.MID_BLOCK
    };

    private static final ShaderBindingPoint[] EXTENDED_BINDING_POINTS = {
            ChunkShaderBindingPoints.NORMAL,
            ChunkShaderBindingPoints.TANGENT,
            ChunkShaderBindingPoints.MID_TEX_COORD,
            ChunkShaderBindingPoints.BLOCK_ID,
            ChunkShaderBindingPoints.MID_BLOCK
    };

    private ChunkAttributeBindings() {
    }

    /**
     * Returns a binding array containing {@code base} followed by every extended attribute
     * present in {@code format}. When the format carries no extended attributes (the default
     * HFP/SFP formats) the original array is returned unchanged.
     */
    public static GlVertexAttributeBinding[] withExtendedAttributes(GlVertexFormat<ChunkMeshAttribute> format,
                                                                    GlVertexAttributeBinding[] base) {
        int extra = 0;

        for (ChunkMeshAttribute attribute : EXTENDED_ATTRIBUTES) {
            if (format.hasAttribute(attribute)) {
                extra++;
            }
        }

        if (extra == 0) {
            return base;
        }

        GlVertexAttributeBinding[] bindings = new GlVertexAttributeBinding[base.length + extra];
        System.arraycopy(base, 0, bindings, 0, base.length);

        int index = base.length;

        for (int i = 0; i < EXTENDED_ATTRIBUTES.length; i++) {
            ChunkMeshAttribute attribute = EXTENDED_ATTRIBUTES[i];

            if (format.hasAttribute(attribute)) {
                bindings[index++] = new GlVertexAttributeBinding(EXTENDED_BINDING_POINTS[i],
                        format.getAttribute(attribute));
            }
        }

        return bindings;
    }
}
