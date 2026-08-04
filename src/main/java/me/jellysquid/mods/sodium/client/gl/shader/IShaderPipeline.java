package me.jellysquid.mods.sodium.client.gl.shader;

import me.jellysquid.mods.sodium.client.gl.device.RenderDevice;
import me.jellysquid.mods.sodium.client.model.vertex.type.ChunkVertexType;
import me.jellysquid.mods.sodium.client.render.chunk.passes.BlockRenderPass;

/**
 * Abstraction interface for the chunk shader pipeline.
 * Implementations can replace Sodium's built-in shader system (e.g., shader packs).
 *
 * When no pipeline is set, Sodium uses its own default ChunkRenderShaderBackend.
 */
public interface IShaderPipeline {

    /**
     * Called once to create and compile all shader programs.
     * @param device The GL render device
     */
    void createShaders(RenderDevice device);

    /**
     * Called before rendering begins for a given block render pass.
     * Implementations should bind their shader program and set up all required GL state.
     * @param pass The block render pass being rendered
     */
    void begin(BlockRenderPass pass);

    /**
     * Called after rendering ends for a given block render pass.
     * Implementations should unbind their shader program and restore GL state.
     * @param pass The block render pass that was rendered
     */
    void end(BlockRenderPass pass);

    /**
     * Deletes all GL resources owned by this pipeline (shader programs, textures, etc.).
     */
    void delete();

    /**
     * Returns the vertex type used by this pipeline for chunk mesh data.
     */
    ChunkVertexType getVertexType();

    /**
     * Returns whether this pipeline is ready to render (shaders compiled, resources allocated).
     */
    boolean isReady();
}
