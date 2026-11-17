package me.jellysquid.mods.sodium.client.render.chunk.shader;

import me.jellysquid.mods.sodium.client.gl.shader.GlProgram;
import me.jellysquid.mods.sodium.client.gl.device.RenderDevice;
import me.jellysquid.mods.sodium.client.render.GameRendererContext;
import net.minecraft.client.Minecraft;
import net.minecraft.util.ResourceLocation;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;

import java.nio.FloatBuffer;
import java.util.function.Function;

/**
 * A forward-rendering shader program for chunks.
 * Extended with additional uniforms for shader pack compatibility.
 */
public class ChunkProgram extends GlProgram {
    // Core Sodium uniforms
    private final int uModelViewProjectionMatrix;
    private final int uModelScale;
    private final int uTextureScale;
    private final int uBlockTex;
    private final int uLightTex;

    // Extended uniforms for shader compatibility
    private final int uModelViewMatrix;
    private final int uProjectionMatrix;
    private final int uChunkOffset;
    private final int uCameraPosition;
    private final int uWorldTime;
    private final int uFrameTimeCounter;

    // The fog shader component used by this program in order to setup the appropriate GL state
    private final ChunkShaderFogComponent fogShader;

    protected ChunkProgram(RenderDevice owner, ResourceLocation name, int handle, Function<ChunkProgram, ChunkShaderFogComponent> fogShaderFunction) {
        super(owner, name, handle);

        this.uModelViewProjectionMatrix = this.getUniformLocation("u_ModelViewProjectionMatrix");
        this.uModelScale = this.getUniformLocation("u_ModelScale");
        this.uTextureScale = this.getUniformLocation("u_TextureScale");
        this.uBlockTex = this.getUniformLocation("u_BlockTex");
        this.uLightTex = this.getUniformLocation("u_LightTex");

        // Extended uniforms (gracefully -1 if not present in shader)
        this.uModelViewMatrix = this.getUniformLocation("u_ModelViewMatrix");
        this.uProjectionMatrix = this.getUniformLocation("u_ProjectionMatrix");
        this.uChunkOffset = this.getUniformLocation("u_ChunkOffset");
        this.uCameraPosition = this.getUniformLocation("u_CameraPosition");
        this.uWorldTime = this.getUniformLocation("u_WorldTime");
        this.uFrameTimeCounter = this.getUniformLocation("u_FrameTimeCounter");

        this.fogShader = fogShaderFunction.apply(this);
    }

    public void setup(float modelScale, float textureScale) {
        setup(modelScale, textureScale, 0.0F, 0.0F, 0.0F);
    }

    /**
     * Extended setup that provides chunk world offset for shader compatibility.
     */
    public void setup(float modelScale, float textureScale, float chunkX, float chunkY, float chunkZ) {
        if (this.uBlockTex >= 0) GL20.glUniform1i(this.uBlockTex, 0);
        if (this.uLightTex >= 0) GL20.glUniform1i(this.uLightTex, 1);

        if (this.uModelScale >= 0) GL20.glUniform3f(this.uModelScale, modelScale, modelScale, modelScale);
        if (this.uTextureScale >= 0) GL20.glUniform2f(this.uTextureScale, textureScale, textureScale);

        this.fogShader.setup();

        if (this.uModelViewProjectionMatrix >= 0) {
            GL20.glUniformMatrix4(this.uModelViewProjectionMatrix, false, GameRendererContext.getModelViewProjectionMatrix());
        }

        // Extended uniforms
        if (this.uModelViewMatrix >= 0) {
            GL20.glUniformMatrix4(this.uModelViewMatrix, false, GameRendererContext.getModelViewMatrix());
        }

        if (this.uProjectionMatrix >= 0) {
            GL20.glUniformMatrix4(this.uProjectionMatrix, false, GameRendererContext.getProjectionMatrix());
        }

        if (this.uChunkOffset >= 0) {
            GL20.glUniform3f(this.uChunkOffset, chunkX, chunkY, chunkZ);
        }

        if (this.uCameraPosition >= 0) {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc.getRenderViewEntity() != null) {
                GL20.glUniform3f(this.uCameraPosition,
                        (float) mc.getRenderViewEntity().posX,
                        (float) (mc.getRenderViewEntity().posY + mc.getRenderViewEntity().getEyeHeight()),
                        (float) mc.getRenderViewEntity().posZ);
            }
        }

        if (this.uWorldTime >= 0) {
            if (mc() != null && mc().world != null) {
                GL20.glUniform1f(this.uWorldTime, mc().world.getWorldTime());
            }
        }

        if (this.uFrameTimeCounter >= 0) {
            GL20.glUniform1f(this.uFrameTimeCounter, getFrameTimeCounter());
        }
    }

    private static Minecraft mc() {
        return Minecraft.getMinecraft();
    }

    private static float frameTimeAccum = 0.0F;
    private static long lastFrameTime = System.nanoTime();

    private static float getFrameTimeCounter() {
        long now = System.nanoTime();
        float delta = (now - lastFrameTime) / 1_000_000_000.0F;
        lastFrameTime = now;
        frameTimeAccum += delta;
        return frameTimeAccum;
    }

    /**
     * Override this to provide custom uniform setup (for shader mod subclasses).
     */
    protected void setupExtended() {
        // No-op by default, overridden by shader mods
    }
}
