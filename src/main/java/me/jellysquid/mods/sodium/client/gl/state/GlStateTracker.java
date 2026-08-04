package me.jellysquid.mods.sodium.client.gl.state;

import me.jellysquid.mods.sodium.client.gl.array.GlVertexArray;
import me.jellysquid.mods.sodium.client.gl.buffer.GlBuffer;
import me.jellysquid.mods.sodium.client.gl.buffer.GlBufferTarget;
import net.minecraft.client.renderer.GlStateManager;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import java.util.Arrays;

public class GlStateTracker {
    private static final int UNASSIGNED_HANDLE = -1;

    private final int[] bufferState = new int[GlBufferTarget.COUNT];
    private final int[] bufferRestoreState = new int[GlBufferTarget.COUNT];

    private int vertexArrayState;
    private int vertexArrayRestoreState;

    private int programState;
    private int programRestoreState;

    public GlStateTracker() {
        this.clearRestoreState();
    }

    public boolean makeBufferActive(GlBufferTarget target, GlBuffer buffer) {
        return this.makeBufferActive(target, buffer == null ? GlBuffer.NULL_BUFFER_ID : buffer.handle());
    }
    
    private boolean makeBufferActive(GlBufferTarget target, int buffer) {
        int prevBuffer = this.bufferState[target.ordinal()];
        
        if (prevBuffer == UNASSIGNED_HANDLE) {
            this.bufferRestoreState[target.ordinal()] = GlStateManager.glGetInteger(target.getBindingParameter());
        }

        this.bufferState[target.ordinal()] = buffer;

        return prevBuffer != buffer;
    }

    public boolean makeVertexArrayActive(GlVertexArray array) {
        return this.makeVertexArrayActive(array == null ? GlVertexArray.NULL_ARRAY_ID : array.handle());
    }

    private boolean makeVertexArrayActive(int array) {
        int prevArray = this.vertexArrayState;

        if (prevArray == UNASSIGNED_HANDLE) {
            this.vertexArrayRestoreState = GlStateManager.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        }

        this.vertexArrayState = array;

        return prevArray != array;
    }

    public boolean makeProgramActive(int program) {
        int prevProgram = this.programState;

        if (prevProgram == UNASSIGNED_HANDLE) {
            this.programRestoreState = GlStateManager.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        }

        this.programState = program;

        return prevProgram != program;
    }

    public void applyRestoreState() {
        for (int i = 0; i < GlBufferTarget.COUNT; i++) {
            if (this.bufferState[i] != this.bufferRestoreState[i] &&
                    this.bufferRestoreState[i] != UNASSIGNED_HANDLE) {
            	GL15.glBindBuffer(GlBufferTarget.VALUES[i].getTargetParameter(), this.bufferRestoreState[i]);
            }
        }

        if (this.vertexArrayState != this.vertexArrayRestoreState &&
                this.vertexArrayRestoreState != UNASSIGNED_HANDLE) {
            GL30.glBindVertexArray(this.vertexArrayRestoreState);
        }

        if (this.programState != this.programRestoreState &&
                this.programRestoreState != UNASSIGNED_HANDLE) {
            GL20.glUseProgram(this.programRestoreState);
        }
    }

    public void clearRestoreState() {
        Arrays.fill(this.bufferState, UNASSIGNED_HANDLE);
        Arrays.fill(this.bufferRestoreState, UNASSIGNED_HANDLE);

        this.vertexArrayState = UNASSIGNED_HANDLE;
        this.vertexArrayRestoreState = UNASSIGNED_HANDLE;

        this.programState = UNASSIGNED_HANDLE;
        this.programRestoreState = UNASSIGNED_HANDLE;
    }
}
