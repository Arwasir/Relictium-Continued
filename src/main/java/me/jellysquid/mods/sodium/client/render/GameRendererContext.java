package me.jellysquid.mods.sodium.client.render;

import me.jellysquid.mods.sodium.mixin.features.chunk_rendering.AccessorActiveRenderInfo;
import org.lwjgl.BufferUtils;
import repack.joml.Matrix4f;

import java.nio.FloatBuffer;

/**
 * Provides access to camera matrices for shader rendering.
 * Extended with individual matrix accessors for shader mod compatibility.
 */
public class GameRendererContext {
    private static final FloatBuffer bufModelViewProjection = BufferUtils.createFloatBuffer(16);
    private static final FloatBuffer bufModelView = BufferUtils.createFloatBuffer(16);
    private static final FloatBuffer bufProjection = BufferUtils.createFloatBuffer(16);

    // Shadow matrices (set by shader mods when shadow pass is active)
    private static FloatBuffer shadowProjectionMatrix;
    private static FloatBuffer shadowModelViewMatrix;
    private static FloatBuffer shadowModelViewProjectionMatrix;

    /**
     * Obtains a model-view-projection matrix by multiplying the projection matrix with the model-view matrix.
     *
     * @return A float-buffer containing the model-view-projection matrix
     */
    public static FloatBuffer getModelViewProjectionMatrix() {
        Matrix4f matrix = new Matrix4f(AccessorActiveRenderInfo.getProjectionMatrix());
        Matrix4f model = new Matrix4f(AccessorActiveRenderInfo.getModelViewMatrix());
        matrix.mul(model);
        matrix.get(bufModelViewProjection);
        bufModelViewProjection.rewind();

        return bufModelViewProjection;
    }

    /**
     * Returns the current model-view matrix.
     */
    public static FloatBuffer getModelViewMatrix() {
        FloatBuffer src = AccessorActiveRenderInfo.getModelViewMatrix();
        bufModelView.clear();
        src.rewind();
        bufModelView.put(src);
        bufModelView.flip();
        src.rewind();
        return bufModelView;
    }

    /**
     * Returns the current projection matrix.
     */
    public static FloatBuffer getProjectionMatrix() {
        FloatBuffer src = AccessorActiveRenderInfo.getProjectionMatrix();
        bufProjection.clear();
        src.rewind();
        bufProjection.put(src);
        bufProjection.flip();
        src.rewind();
        return bufProjection;
    }

    /**
     * Returns the shadow projection matrix, or null if not available.
     */
    public static FloatBuffer getShadowProjectionMatrix() {
        return shadowProjectionMatrix;
    }

    /**
     * Returns the shadow model-view matrix, or null if not available.
     */
    public static FloatBuffer getShadowModelViewMatrix() {
        return shadowModelViewMatrix;
    }

    /**
     * Returns the shadow model-view-projection matrix, or null if not available.
     */
    public static FloatBuffer getShadowModelViewProjectionMatrix() {
        return shadowModelViewProjectionMatrix;
    }

    /**
     * Sets the shadow matrices. Called by shader mods during shadow pass setup.
     * Pass null to clear shadow matrices.
     */
    public static void setShadowMatrices(FloatBuffer projection, FloatBuffer modelView, FloatBuffer modelViewProjection) {
        shadowProjectionMatrix = projection;
        shadowModelViewMatrix = modelView;
        shadowModelViewProjectionMatrix = modelViewProjection;
    }
}
