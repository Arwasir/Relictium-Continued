package me.jellysquid.mods.sodium.client.gl.shader;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Manages the active shader pipeline for chunk rendering.
 * Shader mods can set a custom pipeline to replace Sodium's built-in shaders.
 *
 * When no custom pipeline is set, Sodium uses its default ChunkRenderShaderBackend.
 */
public class ShaderPipelineManager {
    private static final Logger LOGGER = LogManager.getLogger("ShaderPipelineManager");

    private static IShaderPipeline activePipeline;

    /**
     * Sets the active shader pipeline. Pass null to restore Sodium's default.
     * @param pipeline The pipeline to use, or null for Sodium's default
     */
    public static void setActivePipeline(IShaderPipeline pipeline) {
        if (activePipeline != null && activePipeline != pipeline) {
            LOGGER.info("Replacing existing shader pipeline: {}", activePipeline.getClass().getSimpleName());
            activePipeline.delete();
        }

        activePipeline = pipeline;

        if (pipeline != null) {
            LOGGER.info("Installed shader pipeline: {}", pipeline.getClass().getSimpleName());
        } else {
            LOGGER.info("Restored default Sodium shader pipeline");
        }
    }

    /**
     * Returns the currently active shader pipeline, or null if Sodium's default is being used.
     */
    public static IShaderPipeline getActivePipeline() {
        return activePipeline;
    }

    /**
     * Returns whether a custom shader pipeline is active.
     */
    public static boolean hasActivePipeline() {
        return activePipeline != null && activePipeline.isReady();
    }

    /**
     * Called when the world is unloaded. Cleans up the active pipeline.
     */
    public static void onWorldUnload() {
        if (activePipeline != null) {
            activePipeline.delete();
            activePipeline = null;
        }
    }
}
