package me.jellysquid.mods.sodium.client.render.chunk.cull.graph;

import me.jellysquid.mods.sodium.client.render.chunk.data.ChunkRenderData;
import me.jellysquid.mods.sodium.client.util.math.FrustumExtended;
import me.jellysquid.mods.sodium.common.util.DirectionUtil;
import net.minecraft.client.renderer.chunk.SetVisibility;
import net.minecraft.util.EnumFacing;

public class ChunkGraphNode {
    private static final long DEFAULT_VISIBILITY_DATA = calculateVisibilityData(ChunkRenderData.EMPTY.getOcclusionData());
    private static final float FRUSTUM_EPSILON = 1.0f /* block model margin */ + 0.125f /* epsilon */;

    /**
     * Adjacent sections, stored directly so the culler's inner loop can traverse the graph without an enum lookup.
     * The culler lives in the same package and reads these fields directly.
     */
    ChunkGraphNode adjacentDown;
    ChunkGraphNode adjacentUp;
    ChunkGraphNode adjacentNorth;
    ChunkGraphNode adjacentSouth;
    ChunkGraphNode adjacentWest;
    ChunkGraphNode adjacentEast;

    private int adjacentMask;

    private final int id;
    private final int chunkX, chunkY, chunkZ;

    private int lastVisibleFrame = -1;

    private long visibilityData;
    private short cullingState;

    /**
     * True when this section has something the render-list pass must process: draw data, a pending
     * rebuild, or a pending translucency sort. Empty sections without one of those are still
     * traversed by the BFS (their visibility data is needed), but are not returned to
     * {@link me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderManager#iterateChunks}.
     */
    private boolean renderable;

    public ChunkGraphNode(int chunkX, int chunkY, int chunkZ, int id) {
        this.chunkX = chunkX;
        this.chunkY = chunkY;
        this.chunkZ = chunkZ;
        this.id = id;

        this.visibilityData = DEFAULT_VISIBILITY_DATA;
    }

    public ChunkGraphNode getConnectedNode(EnumFacing dir) {
        switch (dir) {
            case DOWN:
                return this.adjacentDown;
            case UP:
                return this.adjacentUp;
            case NORTH:
                return this.adjacentNorth;
            case SOUTH:
                return this.adjacentSouth;
            case WEST:
                return this.adjacentWest;
            case EAST:
                return this.adjacentEast;
            default:
                return null;
        }
    }

    public int getAdjacentMask() {
        return this.adjacentMask;
    }

    public void setLastVisibleFrame(int frame) {
        this.lastVisibleFrame = frame;
    }

    public int getLastVisibleFrame() {
        return this.lastVisibleFrame;
    }

    public boolean isRenderable() {
        return this.renderable;
    }

    public void setRenderable(boolean renderable) {
        this.renderable = renderable;
    }

    public int getChunkX() {
        return this.chunkX;
    }

    public int getChunkY() {
        return this.chunkY;
    }

    public int getChunkZ() {
        return this.chunkZ;
    }

    public void setAdjacentNode(EnumFacing dir, ChunkGraphNode node) {
        int bit = 1 << dir.ordinal();

        switch (dir) {
            case DOWN:
                this.adjacentDown = node;
                break;
            case UP:
                this.adjacentUp = node;
                break;
            case NORTH:
                this.adjacentNorth = node;
                break;
            case SOUTH:
                this.adjacentSouth = node;
                break;
            case WEST:
                this.adjacentWest = node;
                break;
            case EAST:
                this.adjacentEast = node;
                break;
        }

        if (node != null) {
            this.adjacentMask |= bit;
        } else {
            this.adjacentMask &= ~bit;
        }
    }

    public void setOcclusionData(SetVisibility occlusionData) {
        this.visibilityData = calculateVisibilityData(occlusionData);
    }

    private static long calculateVisibilityData(SetVisibility occlusionData) {
        long visibilityData = 0;

        for (EnumFacing from : DirectionUtil.ALL_DIRECTIONS) {
            for (EnumFacing to : DirectionUtil.ALL_DIRECTIONS) {
                if (occlusionData == null || occlusionData.isVisible(from, to)) {
                    visibilityData |= (1L << ((from.ordinal() << 3) + to.ordinal()));
                }
            }
        }

        return visibilityData;
    }

    // The culling state stores two inner states: a visited-directions mask and a visitable-directions mask.
    // When a node is popped from the queue, the visited mask is ANDed with the visitable mask to obtain the
    // directions the search may continue into. When a node is first visited, the inbound direction is masked
    // off from the visited mask and the visitable mask is updated with the node's visibility data for that
    // inbound direction.
    public short computeQueuePop() {
        short retVal = (short) (this.cullingState & (((this.cullingState >> 8) & 0xFF) | 0xFF00));
        this.cullingState = 0;
        return retVal;
    }

    public void updateCullingState(int inbound, short parent) {
        this.cullingState |= (this.visibilityData >> (inbound << 3)) & 0xFF;
        this.cullingState &= ~(1 << (inbound + 8));
        // The BFS never backtracks, so this is only a defensive mask.
        this.cullingState &= parent | 0x00FF;
    }

    public void setCullingState(short parent) {
        this.cullingState = (short) (parent & 0xFF00);
    }

    public void resetCullingState() {
        this.cullingState = -1;
    }

    public int getId() {
        return this.id;
    }

    public boolean isCulledByFrustum(FrustumExtended frustum) {
        float x = this.getOriginX();
        float y = this.getOriginY();
        float z = this.getOriginZ();

        return !frustum.fastAabbTest(x - FRUSTUM_EPSILON, y - FRUSTUM_EPSILON, z - FRUSTUM_EPSILON,
                x + 16.0f + FRUSTUM_EPSILON, y + 16.0f + FRUSTUM_EPSILON, z + 16.0f + FRUSTUM_EPSILON);
    }

    /**
     * @return The x-coordinate of the origin position of this chunk render
     */
    public int getOriginX() {
        return this.chunkX << 4;
    }

    /**
     * @return The y-coordinate of the origin position of this chunk render
     */
    public int getOriginY() {
        return this.chunkY << 4;
    }

    /**
     * @return The z-coordinate of the origin position of this chunk render
     */
    public int getOriginZ() {
        return this.chunkZ << 4;
    }

    /**
     * @return The squared distance from the center of this chunk in the world to the center of the block position
     * given by {@param pos}
     */
    public double getSquaredDistance(double x, double y, double z) {
        double xDist = x - (this.getOriginX() + 8.0D);
        double yDist = y - (this.getOriginY() + 8.0D);
        double zDist = z - (this.getOriginZ() + 8.0D);

        return (xDist * xDist) + (yDist * yDist) + (zDist * zDist);
    }
}
