package me.jellysquid.mods.sodium.client.render.chunk.shader;

import me.jellysquid.mods.sodium.client.gl.attribute.GlVertexFormat;
import me.jellysquid.mods.sodium.client.gl.shader.GlProgram;
import me.jellysquid.mods.sodium.client.gl.shader.GlShader;
import me.jellysquid.mods.sodium.client.gl.device.RenderDevice;
import me.jellysquid.mods.sodium.client.gl.shader.ShaderLoader;
import me.jellysquid.mods.sodium.client.gl.shader.ShaderType;
import me.jellysquid.mods.sodium.client.gl.shader.IShaderPipeline;
import me.jellysquid.mods.sodium.client.gl.shader.ShaderPipelineManager;
import me.jellysquid.mods.sodium.client.gl.compat.FogHelper;
import me.jellysquid.mods.sodium.client.model.vertex.type.ChunkVertexType;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkGraphicsState;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderBackend;
import me.jellysquid.mods.sodium.client.render.chunk.format.ChunkMeshAttribute;
import me.jellysquid.mods.sodium.client.render.chunk.passes.BlockRenderPass;
import net.minecraft.util.ResourceLocation;

import java.util.EnumMap;

public abstract class ChunkRenderShaderBackend<T extends ChunkGraphicsState>
        implements ChunkRenderBackend<T> {
    private final EnumMap<ChunkFogMode, ChunkProgram> programs = new EnumMap<>(ChunkFogMode.class);

    protected final ChunkVertexType vertexType;
    protected final GlVertexFormat<ChunkMeshAttribute> vertexFormat;

    protected ChunkProgram activeProgram;
    private BlockRenderPass activePass;

    public ChunkRenderShaderBackend(ChunkVertexType vertexType) {
        this.vertexType = vertexType;
        this.vertexFormat = vertexType.getCustomVertexFormat();
    }

    private ChunkProgram createShader(RenderDevice device, ChunkFogMode fogMode, GlVertexFormat<ChunkMeshAttribute> vertexFormat) {
        GlShader vertShader;
        GlShader fragShader;

        try {
            vertShader = ShaderLoader.loadShader(device, ShaderType.VERTEX,
                    new ResourceLocation("relictium", "chunk_gl20.v.glsl"), fogMode.getDefines());
        } catch (Exception e) {
            throw new RuntimeException("Failed to load vertex shader for chunk rendering (fog mode: " + fogMode + ")", e);
        }

        try {
            fragShader = ShaderLoader.loadShader(device, ShaderType.FRAGMENT,
                    new ResourceLocation("relictium", "chunk_gl20.f.glsl"), fogMode.getDefines());
        } catch (Exception e) {
            vertShader.delete();
            throw new RuntimeException("Failed to load fragment shader for chunk rendering (fog mode: " + fogMode + ")", e);
        }

        try {
            return GlProgram.builder(new ResourceLocation("relictium", "chunk_shader"))
                    .attachShader(vertShader)
                    .attachShader(fragShader)
                    .bindAttribute("a_Pos", ChunkShaderBindingPoints.POSITION)
                    .bindAttribute("a_Color", ChunkShaderBindingPoints.COLOR)
                    .bindAttribute("a_TexCoord", ChunkShaderBindingPoints.TEX_COORD)
                    .bindAttribute("a_LightCoord", ChunkShaderBindingPoints.LIGHT_COORD)
                    .bindAttribute("d_ModelOffset", ChunkShaderBindingPoints.MODEL_OFFSET)
                    .build((name, handle) -> new ChunkProgram(device, name, handle, fogMode.getFactory()));
        } finally {
            vertShader.delete();
            fragShader.delete();
        }
    }

    @Override
    public final void createShaders(RenderDevice device) {
        IShaderPipeline pipeline = ShaderPipelineManager.getActivePipeline();
        if (pipeline != null) {
            pipeline.createShaders(device);
            return;
        }

        this.programs.put(ChunkFogMode.NONE, this.createShader(device, ChunkFogMode.NONE, this.vertexFormat));
        this.programs.put(ChunkFogMode.LINEAR, this.createShader(device, ChunkFogMode.LINEAR, this.vertexFormat));
        this.programs.put(ChunkFogMode.EXP2, this.createShader(device, ChunkFogMode.EXP2, this.vertexFormat));
    }

    @Override
    public void begin() {
        begin(BlockRenderPass.SOLID);
    }

    /**
     * Begin rendering with the given block render pass.
     * If a custom pipeline (e.g. shader mod) is active, delegates to it.
     */
    public void begin(BlockRenderPass pass) {
        IShaderPipeline pipeline = ShaderPipelineManager.getActivePipeline();
        if (pipeline != null) {
            this.activePass = pass;
            pipeline.begin(pass);

            // Render-logic parity with upstream Sodium: bind and set up the active program even
            // when a custom pipeline is active. A shader mod (e.g. Oculus) swaps activeProgram
            // to its own program before this runs; without one, activeProgram stays null and
            // the bind is skipped.
            if (this.activeProgram != null) {
                this.activeProgram.bind();
                this.activeProgram.setup(this.vertexType.getModelScale(), this.vertexType.getTextureScale());
            }
            return;
        }

        ChunkFogMode fogMode = FogHelper.getFogMode();
        this.activeProgram = this.programs.get(fogMode);

        if (this.activeProgram == null) {
            this.activeProgram = this.programs.get(ChunkFogMode.NONE);
        }

        if (this.activeProgram == null) {
            throw new IllegalStateException("No chunk shader program available for fog mode: " + fogMode);
        }

        this.activeProgram.bind();
        this.activeProgram.setup(this.vertexType.getModelScale(), this.vertexType.getTextureScale());
    }

    @Override
    public void end() {
        IShaderPipeline pipeline = ShaderPipelineManager.getActivePipeline();
        if (pipeline != null) {
            pipeline.end(this.activePass);
            this.activePass = null;
            return;
        }

        this.activeProgram.unbind();
        this.activeProgram = null;
    }

    @Override
    public void delete() {
        IShaderPipeline pipeline = ShaderPipelineManager.getActivePipeline();
        if (pipeline != null) {
            pipeline.delete();
            return;
        }

        for (ChunkProgram shader : this.programs.values()) {
            shader.delete();
        }
    }

    @Override
    public ChunkVertexType getVertexType() {
        IShaderPipeline pipeline = ShaderPipelineManager.getActivePipeline();
        if (pipeline != null) {
            return pipeline.getVertexType();
        }
        return this.vertexType;
    }

    /**
     * Returns the active program, or null if using a custom pipeline.
     */
    public ChunkProgram getActiveProgram() {
        return this.activeProgram;
    }

    /**
     * Returns the active render pass, or null if not currently rendering.
     */
    public BlockRenderPass getActivePass() {
        return this.activePass;
    }
}
