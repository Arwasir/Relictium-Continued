package me.jellysquid.mods.sodium.client.render.chunk.cull.graph;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import me.jellysquid.mods.sodium.client.render.chunk.cull.ChunkCuller;
import me.jellysquid.mods.sodium.client.util.math.ChunkSectionPos;
import me.jellysquid.mods.sodium.client.util.math.FrustumExtended;
import me.jellysquid.mods.sodium.common.util.DirectionUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.SetVisibility;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;

import java.util.Comparator;

public class ChunkGraphCuller implements ChunkCuller {
    private static final int DIRECTION_DOWN = 1 << EnumFacing.DOWN.ordinal();
    private static final int DIRECTION_UP = 1 << EnumFacing.UP.ordinal();
    private static final int DIRECTION_NORTH = 1 << EnumFacing.NORTH.ordinal();
    private static final int DIRECTION_SOUTH = 1 << EnumFacing.SOUTH.ordinal();
    private static final int DIRECTION_WEST = 1 << EnumFacing.WEST.ordinal();
    private static final int DIRECTION_EAST = 1 << EnumFacing.EAST.ordinal();

    private final Long2ObjectMap<ChunkGraphNode> nodes = new Long2ObjectOpenHashMap<>();

    private final ChunkGraphIterationQueue visible = new ChunkGraphIterationQueue();
    private final ObjectArrayList<ChunkGraphNode> bestNodes = new ObjectArrayList<>();
    private final IntArrayList renderableIds = new IntArrayList(8192);
    private final World world;
    private final int renderDistance;

    private FrustumExtended frustum;
    private boolean useOcclusionCulling;

    private int activeFrame = 0;
    private int centerChunkX, centerChunkY, centerChunkZ;

    /**
     * Number of nodes visited by the last BFS, including empty sections without a pending
     * rebuild. {@link #computeVisible} returns only the renderable subset.
     */
    private int lastCandidateCount;

    private boolean useFogCulling;
    private double fogCutoffSq;
    private double fogCameraX, fogCameraZ;

    // TEMPORARY diagnostics for [CULL]; no behavior change.
    private boolean lastSearchUsedFallback;
    private int lastFallbackCount;
    private boolean lastSearchOcclusionCulling;

    public ChunkGraphCuller(World world, int renderDistance) {
        this.world = world;
        this.renderDistance = renderDistance;
    }

    public boolean usedFallbackInLastSearch() {
        return this.lastSearchUsedFallback;
    }

    public int getLastFallbackCount() {
        return this.lastFallbackCount;
    }

    public boolean usedOcclusionCullingInLastSearch() {
        return this.lastSearchOcclusionCulling;
    }

    public int getLastCandidateCount() {
        return this.lastCandidateCount;
    }

    @Override
    public void setFogCulling(boolean enabled, double cutoffSq) {
        this.useFogCulling = enabled;
        this.fogCutoffSq = cutoffSq;
    }

    private boolean isWithinFog(ChunkGraphNode node) {
        if (!this.useFogCulling) {
            return true;
        }

        double dx = (node.getOriginX() + 8.0D) - this.fogCameraX;
        double dz = (node.getOriginZ() + 8.0D) - this.fogCameraZ;

        return (dx * dx) + (dz * dz) < this.fogCutoffSq;
    }

    @Override
    public IntArrayList computeVisible(Vec3d cameraPos, FrustumExtended frustum, int frame, boolean spectator) {
        this.initSearch(cameraPos, frustum, frame, spectator);

        ChunkGraphIterationQueue queue = this.visible;

        for (int i = 0; i < queue.size(); i++) {
            ChunkGraphNode node = queue.getNode(i);
            int cullData = node.computeQueuePop() & 0xFFFF;

            int connections = node.getAdjacentMask();

            if (this.useOcclusionCulling) {
                connections &= cullData;
            }

            if (connections == 0) {
                continue;
            }

            if ((connections & DIRECTION_DOWN) != 0 && this.isWithinRenderDistance(node.adjacentDown)) {
                this.bfsEnqueue(node.adjacentDown, EnumFacing.UP.ordinal(), cullData);
            }

            if ((connections & DIRECTION_UP) != 0 && this.isWithinRenderDistance(node.adjacentUp)) {
                this.bfsEnqueue(node.adjacentUp, EnumFacing.DOWN.ordinal(), cullData);
            }

            if ((connections & DIRECTION_NORTH) != 0 && this.isWithinRenderDistance(node.adjacentNorth)) {
                this.bfsEnqueue(node.adjacentNorth, EnumFacing.SOUTH.ordinal(), cullData);
            }

            if ((connections & DIRECTION_SOUTH) != 0 && this.isWithinRenderDistance(node.adjacentSouth)) {
                this.bfsEnqueue(node.adjacentSouth, EnumFacing.NORTH.ordinal(), cullData);
            }

            if ((connections & DIRECTION_WEST) != 0 && this.isWithinRenderDistance(node.adjacentWest)) {
                this.bfsEnqueue(node.adjacentWest, EnumFacing.EAST.ordinal(), cullData);
            }

            if ((connections & DIRECTION_EAST) != 0 && this.isWithinRenderDistance(node.adjacentEast)) {
                this.bfsEnqueue(node.adjacentEast, EnumFacing.WEST.ordinal(), cullData);
            }
        }

        this.lastCandidateCount = this.visible.size();

        return this.renderableIds;
    }

    private boolean isWithinRenderDistance(ChunkGraphNode adj) {
        int x = Math.abs(adj.getChunkX() - this.centerChunkX);
        int z = Math.abs(adj.getChunkZ() - this.centerChunkZ);

        return x <= this.renderDistance && z <= this.renderDistance;
    }

    private void initSearch(Vec3d cameraPos, FrustumExtended frustum, int frame, boolean spectator) {
        this.activeFrame = frame;
        this.frustum = frustum;
        this.useOcclusionCulling = Minecraft.getMinecraft().renderChunksMany;

        this.visible.clear();
        this.renderableIds.clear();
        this.fogCameraX = cameraPos.x;
        this.fogCameraZ = cameraPos.z;
        this.lastSearchUsedFallback = false;
        this.lastFallbackCount = 0;

        int blockX = MathHelper.floor(cameraPos.x);
        int blockY = MathHelper.floor(cameraPos.y);
        int blockZ = MathHelper.floor(cameraPos.z);

        int chunkX = blockX >> 4;
        int chunkY = blockY >> 4;
        int chunkZ = blockZ >> 4;

        this.centerChunkX = chunkX;
        this.centerChunkY = chunkY;
        this.centerChunkZ = chunkZ;

        ChunkGraphNode rootNode = this.getNode(chunkX, chunkY, chunkZ);

        if (rootNode != null) {
            rootNode.resetCullingState();
            rootNode.setLastVisibleFrame(frame);

            if (spectator && this.world.getBlockState(new BlockPos(blockX, blockY, blockZ)).isOpaqueCube()) {
                this.useOcclusionCulling = false;
            }

            this.visible.add(rootNode);

            if (rootNode.isRenderable() && this.isWithinFog(rootNode)) {
                this.renderableIds.add(rootNode.getId());
            }
        } else {
            chunkY = MathHelper.clamp(chunkY, 0, 15);
            this.lastSearchUsedFallback = true;

            ObjectArrayList<ChunkGraphNode> bestNodes = this.bestNodes;
            bestNodes.clear();

            for (int x2 = -this.renderDistance; x2 <= this.renderDistance; ++x2) {
                for (int z2 = -this.renderDistance; z2 <= this.renderDistance; ++z2) {
                    ChunkGraphNode node = this.getNode(chunkX + x2, chunkY, chunkZ + z2);

                    if (node == null || node.isCulledByFrustum(frustum)) {
                        continue;
                    }

                    node.resetCullingState();
                    node.setLastVisibleFrame(frame);

                    bestNodes.add(node);
                }
            }

            bestNodes.sort(Comparator.comparingDouble(node -> node.getSquaredDistance(cameraPos.x, cameraPos.y, cameraPos.z)));
            this.lastFallbackCount = bestNodes.size();

            for (ChunkGraphNode node : bestNodes) {
                this.visible.add(node);

                if (node.isRenderable() && this.isWithinFog(node)) {
                    this.renderableIds.add(node.getId());
                }
            }
        }

        this.lastSearchOcclusionCulling = this.useOcclusionCulling;
    }

    private void bfsEnqueue(ChunkGraphNode node, int inbound, int parentalData) {
        if (node.getLastVisibleFrame() == this.activeFrame) {
            node.updateCullingState(inbound, (short) parentalData);
            return;
        }

        node.setLastVisibleFrame(this.activeFrame);

        if (node.isCulledByFrustum(this.frustum)) {
            return;
        }

        node.setCullingState((short) parentalData);
        node.updateCullingState(inbound, (short) parentalData);

        this.visible.add(node);

        if (node.isRenderable() && this.isWithinFog(node)) {
            this.renderableIds.add(node.getId());
        }
    }

    private void connectNeighborNodes(ChunkGraphNode node) {
        for (EnumFacing dir : DirectionUtil.ALL_DIRECTIONS) {
            ChunkGraphNode adj = this.findAdjacentNode(node, dir);

            if (adj != null) {
                adj.setAdjacentNode(dir.getOpposite(), node);
            }

            node.setAdjacentNode(dir, adj);
        }
    }

    private void disconnectNeighborNodes(ChunkGraphNode node) {
        for (EnumFacing dir : DirectionUtil.ALL_DIRECTIONS) {
            ChunkGraphNode adj = node.getConnectedNode(dir);

            if (adj != null) {
                adj.setAdjacentNode(dir.getOpposite(), null);
            }

            node.setAdjacentNode(dir, null);
        }
    }

    private ChunkGraphNode findAdjacentNode(ChunkGraphNode node, EnumFacing dir) {
        return this.getNode(node.getChunkX() + dir.getXOffset(), node.getChunkY() + dir.getYOffset(), node.getChunkZ() + dir.getZOffset());
    }

    private ChunkGraphNode getNode(int x, int y, int z) {
        return this.nodes.get(ChunkSectionPos.asLong(x, y, z));
    }

    @Override
    public void onSectionStateChanged(int x, int y, int z, SetVisibility occlusionData) {
        ChunkGraphNode node = this.getNode(x, y, z);

        if (node != null) {
            node.setOcclusionData(occlusionData);
        }
    }

    @Override
    public void onSectionRenderStateChanged(int x, int y, int z, boolean renderable) {
        ChunkGraphNode node = this.getNode(x, y, z);

        if (node != null) {
            node.setRenderable(renderable);
        }
    }

    @Override
    public void onSectionLoaded(int x, int y, int z, int id) {
        ChunkGraphNode node = new ChunkGraphNode(x, y, z, id);
        ChunkGraphNode prev;

        if ((prev = this.nodes.put(ChunkSectionPos.asLong(x, y, z), node)) != null) {
            this.disconnectNeighborNodes(prev);
        }

        this.connectNeighborNodes(node);
    }

    @Override
    public void onSectionUnloaded(int x, int y, int z) {
        ChunkGraphNode node = this.nodes.remove(ChunkSectionPos.asLong(x, y, z));

        if (node != null) {
            this.disconnectNeighborNodes(node);
        }
    }

    @Override
    public boolean isSectionVisible(int x, int y, int z) {
        ChunkGraphNode render = this.getNode(x, y, z);

        if (render == null) {
            return false;
        }

        return render.getLastVisibleFrame() == this.activeFrame;
    }
}
