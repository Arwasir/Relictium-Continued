package me.jellysquid.mods.sodium.client.render.chunk.backends.multidraw;

import it.unimi.dsi.fastutil.objects.ObjectArrayFIFOQueue;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import me.jellysquid.mods.sodium.client.gl.arena.GlBufferArena;
import me.jellysquid.mods.sodium.client.gl.arena.GlBufferSegment;
import me.jellysquid.mods.sodium.client.gl.attribute.GlVertexAttribute;
import me.jellysquid.mods.sodium.client.gl.attribute.GlVertexAttributeBinding;
import me.jellysquid.mods.sodium.client.gl.attribute.GlVertexAttributeFormat;
import me.jellysquid.mods.sodium.client.gl.buffer.*;
import me.jellysquid.mods.sodium.client.gl.device.DrawCommandList;
import me.jellysquid.mods.sodium.client.gl.func.GlFunctions;
import me.jellysquid.mods.sodium.client.gl.device.CommandList;
import me.jellysquid.mods.sodium.client.gl.device.RenderDevice;
import me.jellysquid.mods.sodium.client.gl.tessellation.GlPrimitiveType;
import me.jellysquid.mods.sodium.client.gl.tessellation.GlTessellation;
import me.jellysquid.mods.sodium.client.gl.tessellation.TessellationBinding;
import me.jellysquid.mods.sodium.client.gl.util.BufferSlice;
import me.jellysquid.mods.sodium.client.model.quad.properties.ModelQuadFacing;
import me.jellysquid.mods.sodium.client.model.vertex.type.ChunkVertexType;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkCameraContext;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderContainer;
import me.jellysquid.mods.sodium.client.render.chunk.compile.ChunkBuildResult;
import me.jellysquid.mods.sodium.client.render.chunk.data.ChunkMeshData;
import me.jellysquid.mods.sodium.client.render.chunk.data.ChunkRenderData;
import me.jellysquid.mods.sodium.client.render.chunk.format.ChunkAttributeBindings;
import me.jellysquid.mods.sodium.client.render.chunk.format.ChunkMeshAttribute;
import me.jellysquid.mods.sodium.client.render.chunk.lists.ChunkRenderListIterator;
import me.jellysquid.mods.sodium.client.render.chunk.passes.BlockRenderPass;
import me.jellysquid.mods.sodium.client.render.chunk.region.ChunkRegion;
import me.jellysquid.mods.sodium.client.render.chunk.region.ChunkRegionManager;
import me.jellysquid.mods.sodium.client.render.chunk.shader.ChunkRenderShaderBackend;
import me.jellysquid.mods.sodium.client.render.chunk.shader.ChunkShaderBindingPoints;
import io.themade4.relictium.Relictium;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.util.Util;
import net.minecraft.util.text.TextFormatting;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shader-based chunk renderer which makes use of a custom memory allocator on top of large buffer objects to allow
 * for draw call batching without buffer switching.
 *
 * The biggest bottleneck after setting up vertex attribute state is the sheer number of buffer switches and draw calls
 * being performed. In vanilla, the game uses one buffer for every chunk section, which means we need to bind, setup,
 * and draw every chunk individually.
 *
 * In order to reduce the number of these calls, we need to firstly reduce the number of buffer switches. We do this
 * through sub-dividing the world into larger "chunk regions" which then have one large buffer object in OpenGL. From
 * here, we can allocate slices of this buffer to each individual chunk and then only bind it once before drawing. Then,
 * our draw calls can simply point to individual sections within the buffer by manipulating the offset and count
 * parameters.
 *
 * However, an unfortunate consequence is that if we run out of space in a buffer, we need to re-allocate the entire
 * storage, which can take a ton of time! With old OpenGL 2.1 code, the only way to do this would be to copy the buffer's
 * memory from the graphics card over the host bus into CPU memory, allocate a new buffer, and then copy it back over
 * the bus and into graphics card. For reasons that should be obvious, this is extremely inefficient and requires the
 * CPU and GPU to be synchronized.
 *
 * If we make use of more modern OpenGL 3.0 features, we can avoid this transfer over the memory bus and instead just
 * perform the copy between buffers in GPU memory with the aptly named "copy buffer" function. It's still not blazing
 * fast, but it's much better than what we're stuck with in older versions. We can help prevent these re-allocations by
 * sizing our buffers to be a bit larger than what we expect all the chunk data to be, but this wastes memory.
 *
 * In the initial implementation, this solution worked fine enough, but the amount of time being spent on uploading
 * chunks to the large buffers was now a magnitude more than what it was before all of this and it made chunk updates
 * *very* slow. It took some tinkering to figure out what was going wrong here, but at least on the NVIDIA drivers, it
 * seems that updating sub-regions of buffer memory hits some kind of slow path. A workaround for this problem is to
 * create a scratch buffer object and upload the chunk data there *first*, re-allocating the storage each time. Then,
 * you can copy the contents of the scratch buffer into the chunk region buffer, rise and repeat. I'm not happy with
 * this solution, but it performs surprisingly well across all hardware I tried.
 *
 * With both of these changes, the amount of CPU time taken by rendering chunks linearly decreases with the reduction
 * in buffer bind/setup/draw calls. Using the default settings of 4x2x4 chunk region buffers, the number of calls can be
 * reduced up to a factor of ~32x.
 */
public class MultidrawChunkRenderBackend extends ChunkRenderShaderBackend<MultidrawGraphicsState> {
    private final ChunkRegionManager<MultidrawGraphicsState> bufferManager;

    private final ObjectArrayList<ChunkRegion<MultidrawGraphicsState>> pendingBatches = new ObjectArrayList<>();
    private final ObjectArrayFIFOQueue<ChunkRegion<MultidrawGraphicsState>> pendingUploads = new ObjectArrayFIFOQueue<>();

    private final GlMutableBuffer uploadBuffer;
    private final GlMutableBuffer uniformBuffer;
    private final GlMutableBuffer commandBuffer;

    private final ChunkDrawParamsVector uniformBufferBuilder;
    private final IndirectCommandBufferVector commandClientBufferBuilder;

    public MultidrawChunkRenderBackend(RenderDevice device, ChunkVertexType vertexType) {
        super(vertexType);

        this.bufferManager = new ChunkRegionManager<>(device);

        try (CommandList commands = device.createCommandList()) {
            this.uploadBuffer = commands.createMutableBuffer(GlBufferUsage.GL_STREAM_DRAW);
            this.uniformBuffer = commands.createMutableBuffer(GlBufferUsage.GL_STATIC_DRAW);
            this.commandBuffer = isWindowsIntelDriver() ? null : commands.createMutableBuffer(GlBufferUsage.GL_STREAM_DRAW);
        }

        this.uniformBufferBuilder = ChunkDrawParamsVector.create(2048);
        this.commandClientBufferBuilder = IndirectCommandBufferVector.create(2048);
    }

    @Override
    public void upload(CommandList commandList, Iterator<ChunkBuildResult<MultidrawGraphicsState>> queue) {
    	if(queue != null) {
            this.setupUploadBatches(queue);
        }

        commandList.bindBuffer(GlBufferTarget.ARRAY_BUFFER, this.uploadBuffer);

        while (!this.pendingUploads.isEmpty()) {
            ChunkRegion<MultidrawGraphicsState> region = this.pendingUploads.dequeue();

            GlBufferArena arena = region.getBufferArena();
            GlBuffer buffer = arena.getBuffer();

            ObjectArrayList<ChunkBuildResult<MultidrawGraphicsState>> uploadQueue = region.getUploadQueue();
            arena.prepareBuffer(commandList, getUploadQueuePayloadSize(uploadQueue));

            for (ChunkBuildResult<MultidrawGraphicsState> result : uploadQueue) {
                ChunkRenderContainer<MultidrawGraphicsState> render = result.render;
                ChunkRenderData data = result.data;

                for (BlockRenderPass pass : result.passesToUpload) {
                    MultidrawGraphicsState graphics = render.getGraphicsState(pass);

                    // De-allocate the existing buffer arena for this render
                    // This will allow it to be cheaply re-allocated just below
                    if (graphics != null) {
                        graphics.delete(commandList);
                    }

                    ChunkMeshData meshData = data.getMesh(pass);

                    if (meshData.hasVertexData()) {
                        VertexData upload = meshData.takeVertexData();

                        commandList.uploadData(this.uploadBuffer, upload.buffer);

                        GlBufferSegment segment = arena.uploadBuffer(commandList, this.uploadBuffer, 0, upload.buffer.capacity());

                        MultidrawGraphicsState graphicsState = new MultidrawGraphicsState(render, region, segment, meshData, this.vertexFormat);
                        if(pass.isTranslucent()) {
                            upload.buffer.limit(upload.buffer.capacity());
                            upload.buffer.position(0);

                            graphicsState.setTranslucencyData(upload.buffer);
                        }
                        render.setGraphicsState(pass, graphicsState);
                    } else {
                        render.setGraphicsState(pass, null);
                    }
                }

                render.setData(data);
            }

            // Check if the tessellation needs to be updated
            // This happens whenever the backing buffer object for the arena changes, or if it hasn't already been created
            if (region.getTessellation() == null || buffer != arena.getBuffer()) {
                if (region.getTessellation() != null) {
                    commandList.deleteTessellation(region.getTessellation());
                }

                region.setTessellation(this.createRegionTessellation(commandList, arena.getBuffer()));
            }

            uploadQueue.clear();
        }

        commandList.invalidateBuffer(this.uploadBuffer);
    }

    private GlTessellation createRegionTessellation(CommandList commandList, GlBuffer buffer) {
        return commandList.createTessellation(GlPrimitiveType.QUADS, new TessellationBinding[] {
                new TessellationBinding(buffer, ChunkAttributeBindings.withExtendedAttributes(this.vertexFormat,
                        new GlVertexAttributeBinding[] {
                        new GlVertexAttributeBinding(ChunkShaderBindingPoints.POSITION,
                                this.vertexFormat.getAttribute(ChunkMeshAttribute.POSITION)),
                        new GlVertexAttributeBinding(ChunkShaderBindingPoints.COLOR,
                                this.vertexFormat.getAttribute(ChunkMeshAttribute.COLOR)),
                        new GlVertexAttributeBinding(ChunkShaderBindingPoints.TEX_COORD,
                                this.vertexFormat.getAttribute(ChunkMeshAttribute.TEXTURE)),
                        new GlVertexAttributeBinding(ChunkShaderBindingPoints.LIGHT_COORD,
                                this.vertexFormat.getAttribute(ChunkMeshAttribute.LIGHT))
                }), false),
                new TessellationBinding(this.uniformBuffer, new GlVertexAttributeBinding[] {
                        new GlVertexAttributeBinding(ChunkShaderBindingPoints.MODEL_OFFSET,
                                new GlVertexAttribute(GlVertexAttributeFormat.FLOAT, 4, false, 0, 0))
                }, true)
        });
    }

    private boolean reverseRegions = false;
    private ChunkCameraContext regionCamera;

    // TEMPORARY DEBUG: count of visible chunk states per pass, to distinguish an empty render
    // list (no draw calls issued) from draw calls that produce no fragments.
    private static int irisDrawDebugCount = 0;
    private static int irisDrawDebugLoggedProg = -1;
    private static long irisDrawDebugLastLogTime = 0L;

    // TEMPORARY DEBUG: check of the block atlas binding on unit 0 right after the
    // multidraw, plus the value of the "tex" sampler uniform in the active terrain program,
    // the depth/VAO/buffer state at draw time, the attribute/uniform locations in the
    // program, the atlas completeness, the first indirect commands (CPU vs GL readback),
    // and the context profile. Capped at one log per 5 seconds (a per-program cap is
    // useless here because the terrain passes alternate between two program handles).
    private static long irisAtlasBindingLastLogTime = 0L;

    private void iris$logAtlasBindingOnce(long pointer, int count, int errBefore) {
        long now = System.currentTimeMillis();
        if (now - irisAtlasBindingLastLogTime < 5000L) {
            return;
        }
        irisAtlasBindingLastLogTime = now;
        int prog = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);

        try {
            int atlasId = Minecraft.getMinecraft().getTextureMapBlocks().getGlTextureId();

            // The terrain shader may name its block-atlas sampler "texture", "tex" or "gtexture"
            // (IrisSamplers.addLevelSamplers binds all three to ALBEDO_TEXTURE_UNIT = 0).
            int texLoc = -1;
            String texName = null;
            for (String name : new String[]{"texture", "tex", "gtexture"}) {
                int loc = GL20.glGetUniformLocation(prog, name);
                if (loc >= 0) {
                    texLoc = loc;
                    texName = name;
                    break;
                }
            }

            int texSamplerUnit = -1;
            if (texLoc >= 0) {
                IntBuffer uniBuf = BufferUtils.createIntBuffer(1);
                GL20.glGetUniform(prog, texLoc, uniBuf);
                texSamplerUnit = uniBuf.get(0);
            }

            // Read the texture bound on the sampler's unit (fall back to unit 0 if no sampler
            // found) plus the atlas completeness while that unit is active.
            int unit = texSamplerUnit >= 0 ? texSamplerUnit : 0;
            int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
            GL13.glActiveTexture(GL13.GL_TEXTURE0 + unit);
            int boundOnUnit = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            int maxLevel = GL11.glGetTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL);
            int minFilter = GL11.glGetTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER);
            int magFilter = GL11.glGetTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER);
            int baseW = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH);
            int baseH = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT);
            GL13.glActiveTexture(prevActive);

            // State at draw time: depth test/write, VAO/VBO/EBO, and the first GL error after
            // the multidraw call (GL_INVALID_OPERATION from a broken draw, GL_INVALID_VALUE
            // from a negative draw count, etc.).
            boolean depthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
            int depthWrite = GL11.glGetInteger(GL11.GL_DEPTH_WRITEMASK);
            int vao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
            int vbo = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
            int ebo = GL11.glGetInteger(GL15.GL_ELEMENT_ARRAY_BUFFER_BINDING);

            // The indirect-draw command buffer: is a buffer bound to GL_DRAW_INDIRECT_BUFFER
            // (required for the long-pointer multidraw variant), is it the command buffer, and
            // is it large enough for the commands of this region (pointer + count * 16)?
            int indirectBuf = GL11.glGetInteger(0x8F43); // GL_DRAW_INDIRECT_BUFFER_BINDING (not in LWJGL 2's GL31)
            int cmdBuf = this.commandBuffer == null ? -1 : this.commandBuffer.handle();
            int cmdBufSize = -1;
            if (indirectBuf != 0) {
                cmdBufSize = GL15.glGetBufferParameteri(0x8F3F, GL15.GL_BUFFER_SIZE); // GL_DRAW_INDIRECT_BUFFER
            }
            long needBytes = pointer + (long) count * 16L;

            // Object validity: a deleted VAO/VBO/program makes the draw fail with
            // GL_INVALID_OPERATION even though the handles look plausible.
            boolean vaoValid = GL30.glIsVertexArray(vao);
            boolean vboValid = GL15.glIsBuffer(vbo);
            boolean progValid = GL20.glIsProgram(prog);

            int err = GL11.glGetError();

            // First four indirect commands as written by the CPU-side batcher (count,
            // instanceCount, first, baseInstance per command) vs the same bytes read back
            // from the GL buffer, to prove the upload landed and the command data is sane.
            ByteBuffer cmdCpu = this.commandClientBufferBuilder.getBuffer();
            int cpuBytes = cmdCpu.limit();
            int[] cmdCpuArr = new int[8];
            int[] cmdGlArr = new int[8];
            boolean cmdDumpOk = cpuBytes >= 64 && cmdBufSize >= 64;
            if (cmdDumpOk) {
                for (int i = 0; i < 8; i++) {
                    cmdCpuArr[i] = cmdCpu.getInt(i * 4);
                }
                ByteBuffer readback = BufferUtils.createByteBuffer(64).order(cmdCpu.order());
                GL15.glGetBufferSubData(0x8F3F, 0L, readback);
                readback.rewind();
                for (int i = 0; i < 8; i++) {
                    cmdGlArr[i] = readback.getInt();
                }
            }

            // Mapped-buffer state (GL_BUFFER_MAPPED) for the indirect buffer and the buffer
            // bound to ARRAY_BUFFER, plus the context profile (core vs compatibility) and
            // the GL version string.
            int mappedIndirect = indirectBuf != 0 ? GL15.glGetBufferParameteri(0x8F3F, 0x88FE) : -1;
            int mappedVbo = vbo != 0 ? GL15.glGetBufferParameteri(GL15.GL_ARRAY_BUFFER, 0x88FE) : -1;
            int profileMask = GL11.glGetInteger(0x9126); // GL_CONTEXT_PROFILE_MASK
            String glVersion = GL11.glGetString(GL11.GL_VERSION);

            // Attribute locations in the active program vs the VAO binding points 0..4
            // (POSITION, COLOR, TEX_COORD, LIGHT_COORD, MODEL_OFFSET). A -1 or mismatched
            // location means the shader reads the wrong attribute (e.g. iris_TexCoord).
            int aPos = GL20.glGetAttribLocation(prog, "iris_Pos");
            int aColor = GL20.glGetAttribLocation(prog, "iris_Color");
            int aTex = GL20.glGetAttribLocation(prog, "iris_TexCoord");
            int aNormal = GL20.glGetAttribLocation(prog, "iris_Normal");
            int aModelOffset = GL20.glGetAttribLocation(prog, "iris_ModelOffset");
            int aEntity = GL20.glGetAttribLocation(prog, "mc_Entity");
            int aMidTex = GL20.glGetAttribLocation(prog, "mc_midTexCoord");

            // Uniform locations used by the patched terrain shader.
            int uModelScale = GL20.glGetUniformLocation(prog, "u_ModelScale");
            int uTextureScale = GL20.glGetUniformLocation(prog, "u_TextureScale");
            int uModelView = GL20.glGetUniformLocation(prog, "iris_ModelViewMatrix");
            int uModelOffset = GL20.glGetUniformLocation(prog, "iris_ModelOffset");
            int uSpriteBounds = GL20.glGetUniformLocation(prog, "spriteBounds");
            int uMVP = GL20.glGetUniformLocation(prog, "u_ModelViewProjectionMatrix");

            String samplerInfo = texLoc >= 0
                    ? texName + " unit=" + texSamplerUnit + " boundOnUnit=" + boundOnUnit
                    + " atlasId=" + atlasId + " match=" + (boundOnUnit == atlasId)
                    : "NOT FOUND";

            Relictium.logger().info("[ATLAS BIND] prog={} sampler={} depthTest={} depthWrite={} vao={} vbo={} ebo={} errBefore={} err={} attribs(pos/col/tex/nrm/moff/ent/mid)={}/{}/{}/{}/{}/{}/{} uniforms(scale/tscale/mv/moff/sb/mvp)={}/{}/{}/{}/{}/{} atlas(maxLvl/min/mag/w/h)={}/{}/{}/{}/{} indirectBuf={} cmdBuf={} cmdBufSize={} needBytes={} vaoValid={} vboValid={} progValid={} cmdCpu0={}/{}/{}/{} cmdGl0={}/{}/{}/{} mappedInd={} mappedVbo={} profile={} glVer={}",
                    prog, samplerInfo,
                    depthTest, depthWrite, vao, vbo, ebo, errBefore, err,
                    aPos, aColor, aTex, aNormal, aModelOffset, aEntity, aMidTex,
                    uModelScale, uTextureScale, uModelView, uModelOffset, uSpriteBounds, uMVP,
                    maxLevel, minFilter, magFilter, baseW, baseH,
                    indirectBuf, cmdBuf, cmdBufSize, needBytes, vaoValid, vboValid, progValid,
                    cmdCpuArr[0], cmdCpuArr[1], cmdCpuArr[2], cmdCpuArr[3],
                    cmdGlArr[0], cmdGlArr[1], cmdGlArr[2], cmdGlArr[3],
                    mappedIndirect, mappedVbo, profileMask, glVersion);
        } catch (Throwable t) {
            Relictium.logger().info("[ATLAS BIND] error: {}", t.toString());
        }
    }

    /**
     * Sets whether to reverse the order in which regions are drawn (fixes
     */
    public void setReverseRegions(boolean flag) {
        this.reverseRegions = flag;
    }

    @Override
    public void render(CommandList commandList, ChunkRenderListIterator<MultidrawGraphicsState> renders, ChunkCameraContext camera) {
        this.bufferManager.cleanup();

        this.setupDrawBatches(commandList, renders, camera);
        this.buildCommandBuffer();

        if (this.commandBuffer != null) {
            commandList.bindBuffer(GlBufferTarget.DRAW_INDIRECT_BUFFER, this.commandBuffer);
            commandList.uploadData(this.commandBuffer, this.commandClientBufferBuilder.getBuffer());
        }

        long pointer = 0L;
        ByteBuffer pointerBuffer;
        int originalPointerBufferPos = 0;
        if (this.commandBuffer != null) {
            pointerBuffer = null;
        } else {
            pointerBuffer = this.commandClientBufferBuilder.getBuffer();
            originalPointerBufferPos = pointerBuffer.position();
        }

        for (ChunkRegion<?> region : this.pendingBatches) {
            ChunkDrawCallBatcher batch = region.getDrawBatcher();

            if (!batch.isEmpty()) {
	            try (DrawCommandList drawCommandList = commandList.beginTessellating(region.getTessellation())) {
                    int errBefore = GL11.glGetError();
                    if(pointerBuffer == null) {
                        drawCommandList.multiDrawArraysIndirect(pointer, batch.getCount(), 0 /* tightly packed */);
                    } else {
                        drawCommandList.multiDrawArraysIndirect(pointerBuffer, batch.getCount(), 0 /* tightly packed */);
                    }
                    this.iris$logAtlasBindingOnce(pointer, batch.getCount(), errBefore);
	            }
            }

            if(pointerBuffer == null) {
                pointer += batch.getArrayLength();
            } else {
                pointerBuffer.position(pointerBuffer.position() + batch.getArrayLength());
            }
        }
        if (pointerBuffer != null)
            pointerBuffer.position(originalPointerBufferPos);

        this.pendingBatches.clear();
    }

    private static final Comparator<ChunkRegion<?>> REGION_REVERSER = Comparator.<ChunkRegion<?>>comparingDouble(r -> r.camDistance).reversed();

    private void buildCommandBuffer() {
        this.commandClientBufferBuilder.begin();

        if(this.reverseRegions) {
            ChunkCameraContext camera = this.regionCamera;
            for (ChunkRegion<?> region : this.pendingBatches) {
                float x = camera.getChunkModelOffset(region.getCenterBlockX(), camera.blockOriginX, camera.originX);
                float y = camera.getChunkModelOffset(region.getCenterBlockY(), camera.blockOriginY, camera.originY);
                float z = camera.getChunkModelOffset(region.getCenterBlockZ(), camera.blockOriginZ, camera.originZ);
                region.camDistance = x * x + y * y + z * z;
            }

            this.pendingBatches.sort(REGION_REVERSER);
        }

        for (ChunkRegion<?> region : this.pendingBatches) {
            ChunkDrawCallBatcher batcher = region.getDrawBatcher();
            batcher.end();

            this.commandClientBufferBuilder.pushCommandBuffer(batcher);
        }

        this.commandClientBufferBuilder.end();
    }

    private void setupUploadBatches(Iterator<ChunkBuildResult<MultidrawGraphicsState>> renders) {
        while (renders.hasNext()) {
            ChunkBuildResult<MultidrawGraphicsState> result = renders.next();
            
            if(result == null) {
                continue;
            }
            
            ChunkRenderContainer<MultidrawGraphicsState> render = result.render;

            ChunkRegion<MultidrawGraphicsState> region = this.bufferManager.getRegion(render.getChunkX(), render.getChunkY(), render.getChunkZ());

            if (region == null) {
                if (result.data.getMeshSize() <= 0) {
                    render.setData(result.data);
                    continue;
                }

                region = this.bufferManager.getOrCreateRegion(render.getChunkX(), render.getChunkY(), render.getChunkZ());
            }

            ObjectArrayList<ChunkBuildResult<MultidrawGraphicsState>> uploadQueue = region.getUploadQueue();

            if (uploadQueue.isEmpty()) {
                this.pendingUploads.enqueue(region);
            }

            uploadQueue.add(result);
        }
    }

    private void setupDrawBatches(CommandList commandList, ChunkRenderListIterator<MultidrawGraphicsState> it, ChunkCameraContext camera) {
        this.uniformBufferBuilder.reset();
        this.regionCamera = camera;

        int drawCount = 0;

        while (it.hasNext()) {
            MultidrawGraphicsState state = it.getGraphicsState();
            int visible = it.getVisibleFaces();

            int index = drawCount++;
            float x = camera.getChunkModelOffset(state.getX(), camera.blockOriginX, camera.originX);
            float y = camera.getChunkModelOffset(state.getY(), camera.blockOriginY, camera.originY);
            float z = camera.getChunkModelOffset(state.getZ(), camera.blockOriginZ, camera.originZ);

            this.uniformBufferBuilder.pushChunkDrawParams(x, y, z);

            ChunkRegion<MultidrawGraphicsState> region = state.getRegion();
            ChunkDrawCallBatcher batch = region.getDrawBatcher();

            if (!batch.isBuilding()) {
                batch.begin();

                this.pendingBatches.add(region);
            }

            int mask = 0b1;

            for (int i = 0; i < ModelQuadFacing.COUNT; i++) {
                if ((visible & mask) != 0) {
                    long part = state.getModelPart(i);

                    batch.addIndirectDrawCall(BufferSlice.unpackStart(part), BufferSlice.unpackLength(part), index, 1);
                }

                mask <<= 1;
            }

            it.advance();
        }

        // TEMPORARY DEBUG: re-fires on program change (e.g. after a shader reload) so a
        // post-reload drop to drawCount=0 is visible. Capped to once per program per 5 s.
        int prog = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        long now = System.currentTimeMillis();
        if (irisDrawDebugCount < 40 || (prog != irisDrawDebugLoggedProg && now - irisDrawDebugLastLogTime > 5000L)) {
            Relictium.logger().info("[DRAW COUNT] drawCount={} pendingBatches={} uniformBytes={} prog={}",
                    drawCount, this.pendingBatches.size(), this.uniformBufferBuilder.getBuffer().remaining(), prog);
            irisDrawDebugCount++;
            irisDrawDebugLoggedProg = prog;
            irisDrawDebugLastLogTime = now;
        }

        commandList.uploadData(this.uniformBuffer, this.uniformBufferBuilder.getBuffer());
    }

    private static int getUploadQueuePayloadSize(List<ChunkBuildResult<MultidrawGraphicsState>> queue) {
        int size = 0;

        for (ChunkBuildResult<MultidrawGraphicsState> result : queue) {
            size += result.data.getMeshSize();
        }

        return size;
    }

    @Override
    public void delete() {
        super.delete();

        try (CommandList commands = RenderDevice.INSTANCE.createCommandList()) {
            commands.deleteBuffer(this.uploadBuffer);
            commands.deleteBuffer(this.uniformBuffer);

            if (this.commandBuffer != null) {
                commands.deleteBuffer(this.commandBuffer);
            }
        }

        this.bufferManager.delete();

        this.commandClientBufferBuilder.delete();
        this.uniformBufferBuilder.delete();
    }

    @Override
    public Class<MultidrawGraphicsState> getGraphicsStateType() {
        return MultidrawGraphicsState.class;
    }

    public static boolean isSupported(boolean disableDriverBlacklist) {
        if (!disableDriverBlacklist && isKnownBrokenIntelDriver()) {
            return false;
        }

        return GlFunctions.isVertexArraySupported() &&
                GlFunctions.isBufferCopySupported() &&
                GlFunctions.isIndirectMultiDrawSupported() &&
                GlFunctions.isInstancedArraySupported();
    }

    // https://www.intel.com/content/www/us/en/support/articles/000005654/graphics.html
    private static final Pattern INTEL_BUILD_MATCHER = Pattern.compile("(\\d.\\d.\\d) - Build (\\d+).(\\d+).(\\d+).(\\d+)");

    private static final String INTEL_VENDOR_NAME = "Intel";

    /**
     * Determines whether or not the current OpenGL renderer is an integrated Intel GPU on Windows.
     * These drivers on Windows are known to fail when using command buffers.
     */
    private static boolean isWindowsIntelDriver() {
        // We only care about Windows
        // The open-source drivers on Linux are not known to have driver bugs with indirect command buffers
        if (Util.getOSType() != Util.EnumOS.WINDOWS) {
            return false;
        }

        // Check to see if the GPU vendor is Intel
        return Objects.equals(GlStateManager.glGetString(GL11.GL_VENDOR), INTEL_VENDOR_NAME);
    }

    /**
     * Determines whether or not the current OpenGL renderer is an old integrated Intel GPU (prior to Skylake/Gen8) on
     * Windows. These drivers on Windows are unsupported and known to create significant trouble with the multi-draw
     * renderer.
     */
    private static boolean isKnownBrokenIntelDriver() {
        if (!isWindowsIntelDriver()) {
            return false;
        }

        String version = GlStateManager.glGetString(GL11.GL_VERSION);

        // The returned version string may be null in the case of an error
        if (version == null) {
            return false;
        }

        Matcher matcher = INTEL_BUILD_MATCHER.matcher(version);

        // If the version pattern doesn't match, assume we're dealing with something special
        if (!matcher.matches()) {
            return false;
        }

        // Anything with a major build of >=100 is GPU Gen8 or newer
        // The fourth group is the major build number
        return Integer.parseInt(matcher.group(4)) < 100;
    }

    @Override
    public String getRendererName() {
        return "Multidraw";
    }

    @Override
    public List<String> getDebugStrings() {
        List<String> list = new ArrayList<>();
        list.add(String.format("Active Buffers: %s", this.bufferManager.getAllocatedRegionCount()));
        list.add(String.format("Submission Mode: %s", this.commandBuffer != null ?
                TextFormatting.AQUA + "Buffer" : TextFormatting.LIGHT_PURPLE + "Client Memory"));

        return list;
    }
}
