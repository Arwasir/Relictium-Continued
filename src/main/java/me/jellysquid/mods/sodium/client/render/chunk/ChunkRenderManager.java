package me.jellysquid.mods.sodium.client.render.chunk;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongCollection;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.objects.ObjectArrayFIFOQueue;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectList;
import io.themade4.relictium.Relictium;
import me.jellysquid.mods.sodium.client.gl.compat.FogHelper;
import me.jellysquid.mods.sodium.client.gl.device.CommandList;
import me.jellysquid.mods.sodium.client.gl.device.RenderDevice;
import me.jellysquid.mods.sodium.client.render.SodiumWorldRenderer;
import me.jellysquid.mods.sodium.client.render.chunk.backends.multidraw.MultidrawChunkRenderBackend;
import me.jellysquid.mods.sodium.client.render.chunk.shader.ChunkRenderShaderBackend;
import me.jellysquid.mods.sodium.client.render.chunk.compile.ChunkBuildResult;
import me.jellysquid.mods.sodium.client.render.chunk.compile.ChunkBuilder;
import me.jellysquid.mods.sodium.client.render.chunk.cull.ChunkCuller;
import me.jellysquid.mods.sodium.client.render.chunk.cull.ChunkFaceFlags;
import me.jellysquid.mods.sodium.client.render.chunk.cull.graph.ChunkGraphCuller;
import me.jellysquid.mods.sodium.client.render.chunk.data.ChunkRenderBounds;
import me.jellysquid.mods.sodium.client.render.chunk.data.ChunkRenderData;
import me.jellysquid.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import me.jellysquid.mods.sodium.client.render.chunk.lists.ChunkRenderListIterator;
import me.jellysquid.mods.sodium.client.render.chunk.passes.BlockRenderPass;
import me.jellysquid.mods.sodium.client.render.chunk.passes.BlockRenderPassManager;
import me.jellysquid.mods.sodium.client.util.FrameProfiler;
import me.jellysquid.mods.sodium.client.util.math.FrustumExtended;
import me.jellysquid.mods.sodium.client.util.math.MathChunkPos;
import me.jellysquid.mods.sodium.client.world.ChunkStatusListener;
import me.jellysquid.mods.sodium.common.util.DirectionUtil;
import me.jellysquid.mods.sodium.common.util.IdTable;
import me.jellysquid.mods.sodium.common.util.collections.FutureDequeDrain;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.concurrent.CompletableFuture;

public class ChunkRenderManager<T extends ChunkGraphicsState> implements ChunkStatusListener {
    /**
     * The maximum distance a chunk can be from the player's camera in order to be eligible for blocking updates.
     */
    private static final double NEARBY_CHUNK_DISTANCE = Math.pow(48, 2.0);

    /**
     * The minimum distance the culling plane can be from the player's camera. This helps to prevent mathematical
     * errors that occur when the fog distance is less than 8 blocks in width, such as when using a blindness potion.
     */
    private static final float FOG_PLANE_MIN_DISTANCE = (float) Math.pow(8.0f, 2.0);

    /**
     * The distance past the fog's far plane at which to begin culling. Distance calculations use the center of each
     * chunk from the camera's position, and as such, special care is needed to ensure that the culling plane is pushed
     * back far enough. I'm sure there's a mathematical formula that should be used here in place of the constant,
     * but this value works fine in testing.
     */
    private static final float FOG_PLANE_OFFSET = 12.0f;

    private final ChunkBuilder<T> builder;
    private final ChunkRenderBackend<T> backend;

    private final Thread renderThread = Thread.currentThread();

    private final Long2ObjectOpenHashMap<ChunkRenderColumn<T>> columns = new Long2ObjectOpenHashMap<>();
    private final IdTable<ChunkRenderContainer<T>> renders = new IdTable<>(16384);

    /*
     * These queues are FIFO on purpose. Oculus mixes into this class and shadows the two
     * rebuild queues as ObjectArrayFIFOQueue for its shadow-pass preservation redirects
     * (MixinChunkRenderManager#reset). Changing the field type silently breaks that mixin
     * and the shadow pass. The sort queue is internal to Relictium, but it uses the same
     * type so the pass rules stay uniform.
     */
    private final ObjectArrayFIFOQueue<ChunkRenderContainer<T>> importantRebuildQueue = new ObjectArrayFIFOQueue<>();
    private final ObjectArrayFIFOQueue<ChunkRenderContainer<T>> rebuildQueue = new ObjectArrayFIFOQueue<>();
    private final ObjectArrayFIFOQueue<ChunkRenderContainer<T>> sortQueue = new ObjectArrayFIFOQueue<>();
    private final ObjectArrayFIFOQueue<ChunkRenderContainer<T>> unloadQueue = new ObjectArrayFIFOQueue<>();

    @SuppressWarnings("unchecked")
    private final ChunkRenderList<T>[] chunkRenderLists = new ChunkRenderList[BlockRenderPass.COUNT];
    private final ObjectList<ChunkRenderContainer<T>> tickableChunks = new ObjectArrayList<>();

    private final ObjectList<TileEntity> visibleBlockEntities = new ObjectArrayList<>();

    private final SodiumWorldRenderer renderer;
    private final WorldClient world;

    private final ChunkCuller culler;
    private final boolean useBlockFaceCulling;

    private float cameraX, cameraY, cameraZ;
    private boolean dirty;

    private int visibleChunkCount;
    private int cullCandidateCount;

    private boolean useFogCulling;
    private double fogRenderCutoff;

    private final boolean translucencySorting;
    private final int translucencyBlockRenderDistance;
    private final double translucencySortThresholdSq;
    
    private boolean alwaysDeferChunkUpdates;

    public ChunkRenderManager(SodiumWorldRenderer renderer, ChunkRenderBackend<T> backend, BlockRenderPassManager renderPassManager, WorldClient world, int renderDistance) {
        this.backend = backend;
        this.renderer = renderer;
        this.world = world;

        this.builder = new ChunkBuilder<>(backend.getVertexType(), this.backend);
        this.builder.init(world, renderPassManager);

        this.dirty = true;

        for (int i = 0; i < this.chunkRenderLists.length; i++) {
            this.chunkRenderLists[i] = new ChunkRenderList<>();
        }

        this.culler = new ChunkGraphCuller(world, renderDistance);
        this.translucencySorting = Relictium.options().advanced.translucencySorting;
        this.translucencyBlockRenderDistance = Math.min(9216, (renderDistance << 4) * (renderDistance << 4));

        float sortThreshold = Relictium.options().advanced.translucencySortThreshold;

        // STATIC sections are sorted once at build time and never enter this queue.
        // DYNAMIC sections still need a fresh order as the camera moves; keep their
        // movement threshold at 1 block so a user setting of 4 blocks cannot leave a
        // dynamic section visually stale. The option remains for diagnostics, but the
        // correctness path is 1 block.
        sortThreshold = 1.0F;

        this.translucencySortThresholdSq = (double) sortThreshold * sortThreshold;

        this.useBlockFaceCulling = Relictium.options().advanced.useBlockFaceCulling;
    }

    public void update(float ticks, FrustumExtended frustum, int frame, boolean spectator) {
        long prepareStart = FrameProfiler.begin();
        long cullPrepareStart = System.nanoTime();

        this.reset();
        this.unloadPending();

        this.setup(ticks);

        FrameProfiler.add(FrameProfiler.CULL_PREPARE, prepareStart);
        this.cullPrepareNanos = System.nanoTime() - cullPrepareStart;

        this.iterateChunks(frustum, frame, spectator);

        this.dirty = false;

        // TEMPORARY diagnostic (cleanup with the [CULL] tag): the regular [FRAME]
        // line only reports the cull sum, which is not enough to tell the fallback
        // search from the visible-list add. One line per 5 s, slow frames only.
        this.logCullSpike(this.cullPrepareNanos + this.cullSearchNanos + this.cullAddNanos);
    }

    private void setup(float ticks) {
        Vec3d pos = this.builder.getCameraPosition();
        this.cameraX = (float) pos.x;
        this.cameraY = (float) pos.y;
        this.cameraZ = (float) pos.z;

        this.useFogCulling = false;
        this.alwaysDeferChunkUpdates = Relictium.options().performance.alwaysDeferChunkUpdates;

        if (Relictium.options().advanced.useFogOcclusion) {
            float dist = FogHelper.getFogCutoff() + FOG_PLANE_OFFSET;

            if (dist != 0.0f) {
                this.useFogCulling = true;
                this.fogRenderCutoff = Math.max(FOG_PLANE_MIN_DISTANCE, dist * dist);
            }
        }

        // Keep the culler's returned list aligned with the same XZ fog plane used by
        // addChunk(). The BFS still marks every visited node for isSectionVisible().
        this.culler.setFogCulling(this.useFogCulling, this.fogRenderCutoff);
    }

    private void iterateChunks(FrustumExtended frustum, int frame, boolean spectator) {
        long searchStart = FrameProfiler.begin();
        long searchStartNanos = System.nanoTime();
        IntArrayList list = this.culler.computeVisible(new Vec3d(cameraX, cameraY, cameraZ), frustum, frame, spectator);
        this.cullSearchNanos = System.nanoTime() - searchStartNanos;
        FrameProfiler.add(FrameProfiler.CULL_SEARCH, searchStart);

        this.cullVisibleCount = list.size();

        if (this.culler instanceof ChunkGraphCuller) {
            this.cullCandidateCount = ((ChunkGraphCuller) this.culler).getLastCandidateCount();
        } else {
            this.cullCandidateCount = this.cullVisibleCount;
        }

        long addStart = FrameProfiler.begin();
        long addStartNanos = System.nanoTime();

        int[] ids = list.elements();
        for (int i = 0, count = list.size(); i < count; i++) {
            this.addChunk(this.renders.get(ids[i]));
        }

        this.cullAddNanos = System.nanoTime() - addStartNanos;
        FrameProfiler.add(FrameProfiler.CULL_ADD, addStart);
        // TEMPORARY [FRAME]: normalize search/add by actual input sizes.
        FrameProfiler.recordCull(this.cullCandidateCount, this.cullVisibleCount);
    }

    // TEMPORARY diagnostic (cleanup with the [CULL] tag).
    private long cullPrepareNanos;
    private long cullSearchNanos;
    private long cullAddNanos;
    private int cullVisibleCount;
    private long lastCullLog;

    private void logCullSpike(long totalNanos) {
        if (totalNanos < 5_000_000L) {
            return;
        }

        long now = System.nanoTime();

        if (now - this.lastCullLog < 5_000_000_000L) {
            return;
        }

        this.lastCullLog = now;

        boolean fallback = false;
        int fallbackCount = 0;
        boolean occlusion = false;

        if (this.culler instanceof ChunkGraphCuller) {
            ChunkGraphCuller graphCuller = (ChunkGraphCuller) this.culler;
            fallback = graphCuller.usedFallbackInLastSearch();
            fallbackCount = graphCuller.getLastFallbackCount();
            occlusion = graphCuller.usedOcclusionCullingInLastSearch();
        }

        Relictium.logger().info("[CULL] total={}ms prepare={}ms search={}ms add={}ms visible={} candidates={} rendered={} occlusion={} fallback={} fallbackCount={}",
                totalNanos / 1.0e6, this.cullPrepareNanos / 1.0e6, this.cullSearchNanos / 1.0e6,
                this.cullAddNanos / 1.0e6, this.cullVisibleCount, this.cullCandidateCount, this.visibleChunkCount,
                occlusion, fallback, fallbackCount);
    }

    private void addChunk(ChunkRenderContainer<T> render) {
        // Empty sections cannot contribute a draw or an entity, and they are not
        // allowed to schedule a translucency sort. Skip them before the rebuild /
        // fog / render-list work; a section that still needs a rebuild must pass
        // through so it can be queued.
        boolean empty = render.isEmpty();
        boolean rebuild = render.needsRebuild();
        if (empty && !rebuild) {
            return;
        }

        // Sections beyond the fog plane never contribute a draw. Do not spend a rebuild or a
        // sort on them: they stay marked and are queued when the camera brings them inside the
        // fog range. In the Nether the EXP2 fog is short, so this removes most of the initial
        // rebuild queue without changing what is rendered.
        if (this.useFogCulling && render.getSquaredDistanceXZ(this.cameraX, this.cameraZ) >= this.fogRenderCutoff) {
            return;
        }

        // Only walk neighboring columns for actual scheduling candidates. Oculus
        // redirects both canRebuild calls to suppress work during shadow passes.
        if (rebuild && render.canRebuild()) {
            render.markTranslucencySort(this.cameraX, this.cameraY, this.cameraZ);

            if (!this.alwaysDeferChunkUpdates && render.needsImportantRebuild()) {
                this.importantRebuildQueue.enqueue(render);
            } else {
                this.rebuildQueue.enqueue(render);
            }
        } else if (!rebuild && render.shouldRebuildForTranslucents()
                && !render.isSortQueued()
                && render.getSquaredDistance(this.cameraX, this.cameraY, this.cameraZ) < this.translucencyBlockRenderDistance
                && render.needsTranslucencySort(this.cameraX, this.cameraY, this.cameraZ, this.translucencySortThresholdSq)
                && render.canRebuild()
                && render.scheduleSort(false)) {
            render.setSortQueued(true);
            render.markTranslucencySort(this.cameraX, this.cameraY, this.cameraZ);
            this.sortQueue.enqueue(render);
        }

        if (!empty) {
            this.addChunkToRenderLists(render);
            this.addEntitiesToRenderLists(render);
        }
    }

    private void addChunkToRenderLists(ChunkRenderContainer<T> render) {
        int visibleFaces = this.computeVisibleFaces(render) & render.getFacesWithData();

        if (visibleFaces == 0) {
            return;
        }

        boolean added = false;
        T[] states = render.getGraphicsStates();

        for (int i = 0; i < states.length; i++) {
            T state = states[i];

            if (state != null) {
                ChunkRenderList<T> list = this.chunkRenderLists[i];
                list.add(state, (this.translucencySorting && BlockRenderPass.VALUES[i].isTranslucent()) ? (ChunkFaceFlags.ALL & render.getFacesWithData()) : visibleFaces);

                added = true;
            }
        }

        if (added) {
            if (render.isTickable()) {
                this.tickableChunks.add(render);
            }

            this.visibleChunkCount++;
        }
    }

    private int computeVisibleFaces(ChunkRenderContainer<T> render) {
        // If chunk face culling is disabled, render all faces
        if (!this.useBlockFaceCulling) {
            return ChunkFaceFlags.ALL;
        }

        ChunkRenderBounds bounds = render.getBounds();

        // Always render groups of vertices not belonging to any given face
        int visibleFaces = ChunkFaceFlags.UNASSIGNED;

        if (this.cameraY > (bounds.y1 - 3)) {
            visibleFaces |= ChunkFaceFlags.UP;
        }

        if (this.cameraY < (bounds.y2 + 3)) {
            visibleFaces |= ChunkFaceFlags.DOWN;
        }

        if (this.cameraX > (bounds.x1 - 3)) {
            visibleFaces |= ChunkFaceFlags.EAST;
        }

        if (this.cameraX < (bounds.x2 + 3)) {
            visibleFaces |= ChunkFaceFlags.WEST;
        }

        if (this.cameraZ > (bounds.z1 - 3)) {
            visibleFaces |= ChunkFaceFlags.SOUTH;
        }

        if (this.cameraZ < (bounds.z2 + 3)) {
            visibleFaces |= ChunkFaceFlags.NORTH;
        }

        return visibleFaces;
    }

    private void addEntitiesToRenderLists(ChunkRenderContainer<T> render) {
        Collection<TileEntity> blockEntities = render.getData().getBlockEntities();

        if (!blockEntities.isEmpty()) {
            this.visibleBlockEntities.addAll(blockEntities);
        }
    }

    public ChunkRenderContainer<T> getRender(int x, int y, int z) {
        ChunkRenderColumn<T> column = this.columns.get(ChunkPos.asLong(x, z));

        if (column == null) {
            return null;
        }

        return column.getRender(y);
    }

    private void reset() {
        this.rebuildQueue.clear();
        this.importantRebuildQueue.clear();

        // Do not clear the sort queue here: Oculus renders a shadow pass that calls
        // update() before the main pass, and clearing it there would discard the sorts
        // queued by the previous main pass. Stale entries are validated when drained.

        this.visibleBlockEntities.clear();

        for (ChunkRenderList<T> list : this.chunkRenderLists) {
            list.reset();
        }

        this.tickableChunks.clear();

        this.visibleChunkCount = 0;
    }

    private void unloadPending() {
        while (!this.unloadQueue.isEmpty()) {
            this.unloadQueue.dequeue()
                    .delete();
        }
    }

    public Collection<TileEntity> getVisibleBlockEntities() {
        return this.visibleBlockEntities;
    }

    @Override
    public void onChunkAdded(int x, int z) {
        this.loadChunk(x, z);
    }

    @Override
    public void onChunkRemoved(int x, int z) {
        this.unloadChunk(x, z);
    }

    private void loadChunk(int x, int z) {
        ChunkRenderColumn<T> column = new ChunkRenderColumn<>(x, z);
        ChunkRenderColumn<T> prev;

        if ((prev = this.columns.put(ChunkPos.asLong(x, z), column)) != null) {
            this.unloadSections(prev);
        }

        this.connectNeighborColumns(column);
        this.loadSections(column);

        this.dirty = true;
    }

    private void unloadChunk(int x, int z) {
        ChunkRenderColumn<T> column = this.columns.remove(ChunkPos.asLong(x, z));

        if (column == null) {
            return;
        }

        this.disconnectNeighborColumns(column);
        this.unloadSections(column);

        this.dirty = true;
    }

    private void loadSections(ChunkRenderColumn<T> column) {
        int x = column.getX();
        int z = column.getZ();

        for (int y = 0; y < 16; y++) {
            ChunkRenderContainer<T> render = this.createChunkRender(column, x, y, z);
            column.setRender(y, render);

            this.culler.onSectionLoaded(x, y, z, render.getId());
            this.culler.onSectionRenderStateChanged(x, y, z, render.needsRebuild() || !render.isEmpty());
        }
    }

    private void unloadSections(ChunkRenderColumn<T> column) {
        int x = column.getX();
        int z = column.getZ();

        for (int y = 0; y < 16; y++) {
            ChunkRenderContainer<T> render = column.getRender(y);

            if (render != null) {
                this.unloadQueue.enqueue(render);
                this.renders.remove(render.getId());
            }

            this.culler.onSectionUnloaded(x, y, z);
        }
    }

    private void connectNeighborColumns(ChunkRenderColumn<T> column) {
        for (EnumFacing dir : DirectionUtil.ALL_DIRECTIONS) {
            ChunkRenderColumn<T> adj = this.getAdjacentColumn(column, dir);

            if (adj != null) {
                adj.setAdjacentColumn(dir.getOpposite(), column);
            }

            column.setAdjacentColumn(dir, adj);
        }
    }

    private void disconnectNeighborColumns(ChunkRenderColumn<T> column) {
        for (EnumFacing dir : DirectionUtil.ALL_DIRECTIONS) {
            ChunkRenderColumn<T> adj = column.getAdjacentColumn(dir);

            if (adj != null) {
                adj.setAdjacentColumn(dir.getOpposite(), null);
            }

            column.setAdjacentColumn(dir, null);
        }
    }

    private ChunkRenderColumn<T> getAdjacentColumn(ChunkRenderColumn<T> column, EnumFacing dir) {
        return this.getColumn(column.getX() + dir.getXOffset(), column.getZ() + dir.getZOffset());
    }

    private ChunkRenderColumn<T> getColumn(int x, int z) {
        return this.columns.get(ChunkPos.asLong(x, z));
    }

    private ChunkRenderContainer<T> createChunkRender(ChunkRenderColumn<T> column, int x, int y, int z) {
        ChunkRenderContainer<T> render = new ChunkRenderContainer<>(this.backend, this.renderer, x, y, z, column);

        net.minecraft.world.chunk.Chunk chunk = this.world.getChunk(x, z);
        ExtendedBlockStorage[] storageArray = chunk.getBlockStorageArray();
        ExtendedBlockStorage array = (storageArray != null && y >= 0 && y < storageArray.length) ? storageArray[y] : null;

        if (array == null || array.isEmpty()) {
            render.setData(ChunkRenderData.EMPTY);
        } else {
            render.scheduleRebuild(false);
        }

        render.setId(this.renders.add(render));

        return render;
    }

    private double lastCameraContextX, lastCameraContextY, lastCameraContextZ;
    private ChunkCameraContext cameraContext;

    private ChunkCameraContext getCameraContext(double x, double y, double z) {
        if (this.cameraContext == null || x != this.lastCameraContextX || y != this.lastCameraContextY || z != this.lastCameraContextZ) {
            this.cameraContext = new ChunkCameraContext(x, y, z);
            this.lastCameraContextX = x;
            this.lastCameraContextY = y;
            this.lastCameraContextZ = z;
        }

        return this.cameraContext;
    }

    public void renderLayer(BlockRenderPass pass, double x, double y, double z) {
        ChunkRenderList<T> chunkRenderList = this.chunkRenderLists[pass.ordinal()];
        ChunkRenderListIterator<T> iterator = chunkRenderList.iterator(pass.isTranslucent());

        RenderDevice device = RenderDevice.INSTANCE;
        CommandList commandList = device.createCommandList();

        long beginStart = FrameProfiler.begin();

        try {
            if (this.backend instanceof ChunkRenderShaderBackend) {
                ((ChunkRenderShaderBackend<?>) this.backend).begin(pass);
            } else {
                this.backend.begin();
            }
            FrameProfiler.add(FrameProfiler.PASS_BEGIN, beginStart);

            // Ensure multidraw regions are ordered appropriately
            if(this.backend instanceof MultidrawChunkRenderBackend) {
                ((MultidrawChunkRenderBackend) this.backend).setReverseRegions(pass.isTranslucent());
            }

            long renderStart = FrameProfiler.begin();
            this.backend.render(commandList, iterator, this.getCameraContext(x, y, z));
            FrameProfiler.add(FrameProfiler.PASS_RENDER, renderStart);
            FrameProfiler.add(FrameProfiler.PASS_BASE + pass.ordinal(), renderStart);

            long endStart = FrameProfiler.begin();
            this.backend.end();
            FrameProfiler.add(FrameProfiler.PASS_END, endStart);
        } catch (Exception e) {
            Relictium.logger().error("Error rendering chunk layer: {}", pass, e);
            try {
                long endStart = FrameProfiler.begin();
                this.backend.end();
                FrameProfiler.add(FrameProfiler.PASS_END, endStart);
            } catch (Exception endException) {
                // Suppress end() errors if begin() already failed
            }
        } finally {
            long flushStart = FrameProfiler.begin();
            commandList.flush();
            FrameProfiler.add(FrameProfiler.PASS_FLUSH, flushStart);
        }
    }

    public void tickVisibleRenders() {
        for (ChunkRenderContainer<T> render : this.tickableChunks) {
            render.tick();
        }
    }

    public boolean isChunkVisible(int x, int y, int z) {
        return this.culler.isSectionVisible(x, y, z);
    }

    public void updateChunks() {
        long cacheStart = FrameProfiler.begin();
        this.builder.cleanupSectionCache();
        FrameProfiler.add(FrameProfiler.CACHE, cacheStart);

        int budget = this.builder.getSchedulingBudget(this.rebuildQueue.size() + this.importantRebuildQueue.size());
        int submitted = 0;

        // Important rebuilds go first, but they are bounded like every other class now. The
        // previous unbounded drain here (plus waiting on their futures) is what produced the
        // multi-hundred-millisecond frames while the Nether streamed in chunks.
        int importantBudget = Math.max(budget, 4);

        while (submitted < importantBudget && !this.importantRebuildQueue.isEmpty()) {
            ChunkRenderContainer<T> render = this.importantRebuildQueue.dequeue();

            if (render == null || !render.needsRebuild() || !render.canRebuild()) {
                continue;
            }

            this.builder.deferRebuild(render);
            this.dirty = true;
            submitted++;
        }

        while (submitted < budget && !this.rebuildQueue.isEmpty()) {
            ChunkRenderContainer<T> render = this.rebuildQueue.dequeue();

            // The entry was queued on a previous frame and may have been rebuilt or
            // unloaded since; both cases are cheap to discard here.
            if (!render.needsRebuild() || !render.canRebuild()) {
                continue;
            }

            this.builder.deferRebuild(render);
            submitted++;
        }

        // always do at least one sort
        boolean sortedAnything = false;
        while ((!sortedAnything || submitted < budget) && !this.sortQueue.isEmpty()) {
            ChunkRenderContainer<T> render = this.sortQueue.dequeue();
            render.setSortQueued(false);

            // A rebuild scheduled after this entry was queued produces fresh sorted data;
            // creating a sort task now would cancel that rebuild in createSortTask().
            if (!render.needsSort() || render.needsRebuild() || !render.canRebuild()) {
                continue;
            }

            this.builder.deferSort(render);
            sortedAnything = true;
            submitted++;
        }

        this.dirty |= submitted > 0;

        long uploadStart = FrameProfiler.begin();

        // Uploads have their own per-frame budget inside the backend; never block the render
        // thread waiting for a build result.
        this.dirty |= this.builder.performPendingUploads();

        this.builder.handleFailures();

        FrameProfiler.add(FrameProfiler.UPLOAD, uploadStart);

        this.logQueueState();
    }

    private long lastQueueLog;

    private void logQueueState() {
        long now = System.nanoTime();

        if (now - this.lastQueueLog < 5_000_000_000L) {
            return;
        }

        this.lastQueueLog = now;

        Relictium.logger().info("[QUEUE] build={} rebuild={} important={} sort={} busy={}",
                this.builder.getBuildQueueSize(), this.rebuildQueue.size(), this.importantRebuildQueue.size(),
                this.sortQueue.size(), this.builder.getActiveWorkerCount());
    }

    public void markDirty() {
        this.dirty = true;
    }

    public boolean isDirty() {
        return this.dirty;
    }

    public void restoreChunks(LongCollection chunks) {
        LongIterator it = chunks.iterator();

        while (it.hasNext()) {
            long pos = it.nextLong();

            this.loadChunk(MathChunkPos.getX(pos), MathChunkPos.getZ(pos));
        }
    }

    public boolean isBuildComplete() {
        return this.builder.isBuildQueueEmpty();
    }

    public void setCameraPosition(double x, double y, double z) {
        this.builder.setCameraPosition(x, y, z);
    }

    public void destroy() {
        this.reset();

        for (ChunkRenderColumn<T> column : this.columns.values()) {
            this.unloadSections(column);
        }

        this.columns.clear();

        this.builder.stopWorkers();
    }

    public int getTotalSections() {
        return this.columns.size() * 16;
    }

    public int getRebuildQueueSize() {
        return this.rebuildQueue.size();
    }

    public int getImportantRebuildQueueSize() {
        return this.importantRebuildQueue.size();
    }

    private void scheduleRebuildOffThread(int x, int y, int z, boolean important) {
        Minecraft.getMinecraft().addScheduledTask(() -> this.scheduleRebuild(x, y, z, important));
    }

    public void scheduleRebuild(int x, int y, int z, boolean important) {
        // Some mods try to schedule rebuilds off the main thread. This is dangerous,
        // but the vanilla renderer seems to tolerate it. Our hashmaps are not thread-safe
        // so the best solution is to do what the server chunk system does and handle this
        // on the main thread.
        if (Thread.currentThread() != renderThread) {
            this.scheduleRebuildOffThread(x, y, z, important);
            return;
        }

        ChunkRenderContainer<T> render = this.getRender(x, y, z);

        if (render != null) {
            // Nearby chunks are always rendered immediately
            important = important || this.isChunkPrioritized(render);

            // Only enqueue chunks for updates if they aren't already enqueued for an update
            //
            // We should avoid rebuilding chunks that aren't visible by using data from the occlusion culler, however
            // that is not currently feasible because occlusion culling data is only ever updated when chunks are
            // rebuilt. Computation of occlusion data needs to be isolated from chunk rebuilds for that to be feasible.
            //
            // TODO: Avoid rebuilding chunks that aren't visible to the player
            boolean changed = render.scheduleRebuild(important);

            if (changed) {
                this.culler.onSectionRenderStateChanged(x, y, z, true);
            }

            if (changed && render.canRebuild()) {
                render.markTranslucencySort(this.cameraX, this.cameraY, this.cameraZ);

                (render.needsImportantRebuild() ? this.importantRebuildQueue : this.rebuildQueue)
                        .enqueue(render);
            }

            this.dirty = true;
        }

        this.builder.onChunkDataChanged(x, y, z);
    }

    public boolean isChunkPrioritized(ChunkRenderContainer<T> render) {
        return render != null && render.getSquaredDistance(this.cameraX, this.cameraY, this.cameraZ) <= NEARBY_CHUNK_DISTANCE;
    }

    public int getVisibleChunkCount() {
        return this.visibleChunkCount;
    }

    public void onChunkRenderUpdates(int x, int y, int z, ChunkRenderData data) {
        this.culler.onSectionStateChanged(x, y, z, data.getOcclusionData());

        ChunkRenderContainer<T> render = this.getRender(x, y, z);
        this.culler.onSectionRenderStateChanged(x, y, z, !data.isEmpty() || (render != null && render.needsRebuild()));
    }
}
