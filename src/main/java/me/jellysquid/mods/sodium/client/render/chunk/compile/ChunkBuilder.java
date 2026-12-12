package me.jellysquid.mods.sodium.client.render.chunk.compile;

import it.unimi.dsi.fastutil.objects.Reference2ReferenceLinkedOpenHashMap;
import io.themade4.relictium.Relictium;
import me.jellysquid.mods.sodium.client.gl.device.RenderDevice;
import me.jellysquid.mods.sodium.client.model.vertex.type.ChunkVertexType;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkGraphicsState;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderBackend;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderContainer;
import me.jellysquid.mods.sodium.client.render.chunk.passes.BlockRenderPassManager;
import me.jellysquid.mods.sodium.client.render.chunk.tasks.ChunkRenderBuildTask;
import me.jellysquid.mods.sodium.client.render.chunk.tasks.ChunkRenderEmptyBuildTask;
import me.jellysquid.mods.sodium.client.render.chunk.tasks.ChunkRenderRebuildTask;
import me.jellysquid.mods.sodium.client.render.chunk.tasks.ChunkRenderTranslucencySortTask;
import me.jellysquid.mods.sodium.client.render.pipeline.context.ChunkRenderCacheLocal;
import me.jellysquid.mods.sodium.client.util.FrameProfiler;
import me.jellysquid.mods.sodium.client.util.task.CancellationSource;
import me.jellysquid.mods.sodium.client.world.WorldSlice;
import me.jellysquid.mods.sodium.client.world.cloned.ChunkRenderContext;
import me.jellysquid.mods.sodium.client.world.cloned.ClonedChunkSectionCache;
import me.jellysquid.mods.sodium.common.util.collections.DequeDrain;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.util.ReportedException;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.LinkedTransferQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public class ChunkBuilder<T extends ChunkGraphicsState> {
    /**
     * The maximum number of jobs that can be queued for a given worker thread.
     */
    private static final int TASK_QUEUE_LIMIT_PER_WORKER = 2;

    private static final Logger LOGGER = LogManager.getLogger("ChunkBuilder");

    // LinkedTransferQueue is the JDK's high-throughput MPMC queue: workers block in take()
    // without a shared monitor, and submission is a single CAS-free offer. The deque size is
    // tracked separately because counting a concurrent queue is an O(n) traversal.
    private final LinkedTransferQueue<WrappedTask<T>> buildQueue = new LinkedTransferQueue<>();
    private final AtomicInteger buildQueueSize = new AtomicInteger();

    private final Deque<ChunkBuildResult<T>> uploadQueue = new ConcurrentLinkedDeque<>();
    private final Deque<Throwable> failureQueue = new ConcurrentLinkedDeque<>();
    private final Reference2ReferenceLinkedOpenHashMap<ChunkRenderContainer<T>, ChunkBuildResult<T>> uploadFilterMap =
            new Reference2ReferenceLinkedOpenHashMap<>();

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicInteger activeWorkers = new AtomicInteger();
    private final List<Thread> threads = new ArrayList<>();

    private ClonedChunkSectionCache sectionCache;

    private World world;
    private Vec3d cameraPosition = Vec3d.ZERO;
    private BlockRenderPassManager renderPassManager;

    private final int limitThreads;
    private final ChunkVertexType vertexType;
    private final ChunkRenderBackend<T> backend;

    public ChunkBuilder(ChunkVertexType vertexType, ChunkRenderBackend<T> backend) {
        this.vertexType = vertexType;
        this.backend = backend;
        this.limitThreads = getThreadCount();
    }

    /**
     * Returns the remaining number of build tasks which should be scheduled this frame. If an attempt is made to
     * spawn more tasks than the budget allows, it will block until resources become available.
     *
     * <p>The per-worker admission limit is raised when a large rebuild backlog exists: the render
     * thread prepares every task (and its 27-section slice) before a worker can start, so a fixed
     * limit of 2 per worker caps drain throughput at ~1.4k tasks/s while workers sit idle.</p>
     */
    public int getSchedulingBudget(int backlog) {
        int perWorker = backlog > 256 ? 8 : TASK_QUEUE_LIMIT_PER_WORKER;

        return Math.max(0, (this.limitThreads * perWorker) - this.buildQueueSize.get());
    }

    public int getBuildQueueSize() {
        return this.buildQueueSize.get();
    }

    public int getActiveWorkerCount() {
        return this.activeWorkers.get();
    }

    /**
     * Spawns a number of work-stealing threads to process results in the build queue. If the builder is already
     * running, this method does nothing and exits.
     */
    public void startWorkers() {
        if (this.running.getAndSet(true)) {
            return;
        }

        if (!this.threads.isEmpty()) {
            throw new IllegalStateException("Threads are still alive while in the STOPPED state");
        }

        Minecraft client = Minecraft.getMinecraft();

        for (int i = 0; i < this.limitThreads; i++) {
            ChunkBuildBuffers buffers = new ChunkBuildBuffers(this.vertexType, this.renderPassManager);
            ChunkRenderCacheLocal pipeline = new ChunkRenderCacheLocal(client, this.world);

            WorkerRunnable worker = new WorkerRunnable(buffers, pipeline);

            Thread thread = new Thread(worker, "Chunk Render Task Executor #" + i);
            thread.setPriority(Math.max(0, Thread.NORM_PRIORITY - 2));
            thread.start();

            this.threads.add(thread);
        }

        LOGGER.info("Started {} worker threads", this.threads.size());
    }

    /**
     * Notifies all worker threads to stop and blocks until all workers terminate. After the workers have been shut
     * down, all tasks are cancelled and the pending queues are cleared. If the builder is already stopped, this
     * method does nothing and exits.
     */
    public void stopWorkers() {
        if (!this.running.getAndSet(false)) {
            return;
        }

        if (this.threads.isEmpty()) {
            throw new IllegalStateException("No threads are alive but the executor is in the RUNNING state");
        }

        LOGGER.info("Stopping worker threads");

        // Interrupt blocked workers: take() wakes immediately, sees running == false and exits.
        for (Thread thread : this.threads) {
            thread.interrupt();
        }

        // Wait for every remaining thread to terminate
        for (Thread thread : this.threads) {
            try {
                thread.join();
            } catch (InterruptedException ignored) {
            }
        }

        this.threads.clear();

        // Drop any pending work queues and cancel futures
        this.uploadQueue.clear();
        this.failureQueue.clear();

        for (WrappedTask<?> job : this.buildQueue) {
            job.future.cancel(true);
        }

        this.buildQueue.clear();
        this.buildQueueSize.set(0);

        this.world = null;
        this.sectionCache = null;
    }

    public void cleanupSectionCache() {
        this.sectionCache.cleanup();
    }

    /**
     * Prevent sort updates from taking priority over rebuild updates in the upload queue.
     */
    public Iterator<ChunkBuildResult<T>> filterChunkBuilds(Iterator<ChunkBuildResult<T>> uploadIterator) {
        // Reuse the filter map: this runs once per frame that has completed uploads
        // (up to 24 results), and a fresh map/iterator was pure per-frame garbage.
        // Only the render thread calls this method and consumes the returned
        // iterator inside performPendingUploads before the next call.
        Reference2ReferenceLinkedOpenHashMap<ChunkRenderContainer<T>, ChunkBuildResult<T>> map = this.uploadFilterMap;
        map.clear();

        while (uploadIterator.hasNext()) {
            ChunkBuildResult<T> result = uploadIterator.next();
            ChunkRenderContainer<T> section = result.render;

            ChunkBuildResult<T> oldResult = map.get(section);

            // Allow a result to replace the previous result in the map if one of the following conditions hold:
            // * There is no previous upload in the queue
            // * The new upload replaces more render types than the old one (in practice, is a rebuild while the other is a sort)
            if(oldResult == null || result.passesToUpload.length >= oldResult.passesToUpload.length) {
                map.put(section, result);
            }
        }

        return map.values().iterator();
    }

    public static final int MAX_UPLOADS_PER_FRAME = 24;

    private static final int INITIAL_UPLOAD_BUDGET = 4;
    private static final long UPLOAD_BUDGET_NANOS = 3_000_000L;

    /**
     * How many results the next upload batch may drain. This is feedback-controlled from the
     * measured duration of the previous batch: a single batch of 24 large meshes was measured
     * at 21.29 ms in the Nether load, while the render thread itself only needs a few results
     * per frame to keep the workers busy.
     */
    private int uploadBudget = INITIAL_UPLOAD_BUDGET;

    /**
     * Processes a bounded number of pending build task uploads using the chunk render backend.
     * A loading burst can produce thousands of completed meshes; draining all of them in one
     * frame was measured at 40 ms.
     */
    public boolean performPendingUploads() {
        if (this.uploadQueue.isEmpty()) {
            return false;
        }

        long start = System.nanoTime();

        this.backend.upload(RenderDevice.INSTANCE.createCommandList(),
                filterChunkBuilds(new DequeDrain<>(this.uploadQueue, this.uploadBudget)));

        long elapsed = System.nanoTime() - start;

        // Scale the next batch down to the target, or grow it slowly while uploads are cheap.
        // The FIFO order and the upload-filter semantics are unchanged.
        if (elapsed > UPLOAD_BUDGET_NANOS) {
            long scaled = (long) this.uploadBudget * UPLOAD_BUDGET_NANOS / elapsed;
            this.uploadBudget = (int) Math.max(1L, Math.min(MAX_UPLOADS_PER_FRAME, scaled));
        } else {
            this.uploadBudget = Math.min(MAX_UPLOADS_PER_FRAME, this.uploadBudget + 1);
        }

        return true;
    }

    public void handleFailures() {
        Iterator<Throwable> errorIterator = new DequeDrain<>(this.failureQueue);

        if (errorIterator.hasNext()) {
            // If there is any exception from the build failure queue, throw it
            Throwable ex = errorIterator.next();

            if (ex instanceof ReportedException) {
                // Propagate CrashExceptions directly to provide extra information
                throw (ReportedException) ex;
            } else {
                throw new RuntimeException("Chunk build failed", ex);
            }
        }
    }

    public CompletableFuture<ChunkBuildResult<T>> schedule(ChunkRenderBuildTask<T> task) {
        if (!this.running.get()) {
            throw new IllegalStateException("Executor is stopped");
        }

        WrappedTask<T> job = new WrappedTask<>(task);

        this.buildQueue.offer(job);
        this.buildQueueSize.incrementAndGet();

        return job.future;
    }

    /**
     * Sets the current camera position of the player used for task prioritization.
     */
    public void setCameraPosition(double x, double y, double z) {
        this.cameraPosition = new Vec3d(x, y, z);
    }

    /**
     * Returns the current camera position of the player used for task prioritization.
     */
    public Vec3d getCameraPosition() {
        return this.cameraPosition;
    }

    /**
     * @return True if the build queue is empty
     */
    public boolean isBuildQueueEmpty() {
        return this.buildQueueSize.get() == 0;
    }

    /**
     * Initializes this chunk builder for the given world. If the builder is already running (which can happen during
     * a world teleportation event), the worker threads will first be stopped and all pending tasks will be discarded
     * before being started again.
     * @param world The world instance
     * @param renderPassManager The render pass manager used for the world
     */
    public void init(WorldClient world, BlockRenderPassManager renderPassManager) {
        if (world == null) {
            throw new NullPointerException("World is null");
        }

        this.stopWorkers();

        this.world = world;
        this.renderPassManager = renderPassManager;
        this.sectionCache = new ClonedChunkSectionCache(this.world);

        this.startWorkers();
    }

    /**
     * Returns the "optimal" number of threads to be used for chunk build tasks. This is always at least one thread,
     * but can be up to the number of available processor threads on the system.
     */
    private static int getOptimalThreadCount() {
        return MathHelper.clamp(Math.max(getMaxThreadCount() / 3, getMaxThreadCount() - 6), 1, 10);
    }

    private static int getThreadCount() {
        int requested = Relictium.options().performance.chunkBuilderThreads;
        return requested == 0 ? getOptimalThreadCount() : Math.min(requested, getMaxThreadCount());
    }

    private static int getMaxThreadCount() {
        return Runtime.getRuntime().availableProcessors();
    }

    private void handleCompletion(CompletableFuture<ChunkBuildResult<T>> future) {
        future.whenComplete((res, ex) -> {
            if (ex != null) {
                this.failureQueue.add(ex);
            } else if (res != null) {
                this.enqueueUpload(res);
            }
        });
    }

    /**
     * Creates a rebuild task and defers it to the work queue. When the task is completed, it will be moved onto the
     * completed uploads queued which will then be drained during the next available synchronization point with the
     * main thread.
     * @param render The render to rebuild
     */
    public void deferRebuild(ChunkRenderContainer<T> render) {
        handleCompletion(this.scheduleRebuildTaskAsync(render));
    }

    /**
     * Creates a rebuild task and defers it to the work queue. When the task is completed, it will be moved onto the
     * completed uploads queued which will then be drained during the next available synchronization point with the
     * main thread.
     * @param render The render to rebuild
     */
    public void deferSort(ChunkRenderContainer<T> render) {
        handleCompletion(this.scheduleSortTaskAsync(render));
    }


    /**
     * Enqueues the build task result to the pending result queue to be later processed during the next available
     * synchronization point on the main thread.
     * @param result The build task's result
     */
    private void enqueueUpload(ChunkBuildResult<T> result) {
        this.uploadQueue.add(result);
    }

    /**
     * Schedules the rebuild task asynchronously on the worker pool, returning a future wrapping the task.
     * @param render The render to rebuild
     */
    public CompletableFuture<ChunkBuildResult<T>> scheduleRebuildTaskAsync(ChunkRenderContainer<T> render) {
        return this.schedule(this.createRebuildTask(render));
    }

    /**
     * Schedules the rebuild task asynchronously on the worker pool, returning a future wrapping the task.
     * @param render The render to rebuild
     */
    public CompletableFuture<ChunkBuildResult<T>> scheduleSortTaskAsync(ChunkRenderContainer<T> render) {
        return this.schedule(this.createSortTask(render));
    }

    /**
     * Creates a task to rebuild the geometry of a {@link ChunkRenderContainer}.
     * @param render The render to rebuild
     */
    private ChunkRenderBuildTask<T> createRebuildTask(ChunkRenderContainer<T> render) {
        render.cancelRebuildTask();

        ChunkRenderContext context = WorldSlice.prepare(this.world, render.getChunkPos(), this.sectionCache);

        if (context == null) {
            return new ChunkRenderEmptyBuildTask<>(render);
        } else {
            return new ChunkRenderRebuildTask<>(render, context, render.getRenderOrigin()).withCameraPosition(this.cameraPosition);
        }
    }

    private ChunkRenderBuildTask<T> createSortTask(ChunkRenderContainer<T> render) {
        render.cancelRebuildTask();

        return new ChunkRenderTranslucencySortTask<>(render, render.getRenderOrigin(), this.cameraPosition);
    }

    public void onChunkDataChanged(int x, int y, int z) {
        this.sectionCache.invalidate(x, y, z);
    }

    private class WorkerRunnable implements Runnable {
        private final AtomicBoolean running = ChunkBuilder.this.running;

        // The re-useable build buffers used by this worker for building chunk meshes
        private final ChunkBuildBuffers bufferCache;

        // Making this thread-local provides a small boost to performance by avoiding the overhead in synchronizing
        // caches between different CPU cores
        private final ChunkRenderCacheLocal cache;

        public WorkerRunnable(ChunkBuildBuffers bufferCache, ChunkRenderCacheLocal cache) {
            this.bufferCache = bufferCache;
            this.cache = cache;
        }

        @Override
        public void run() {
            // Run until the chunk builder shuts down
            while (this.running.get()) {
                WrappedTask<T> job = this.getNextJob();

                // If the job is null or no longer valid, keep searching for a task
                if (job == null || job.isCancelled()) {
                    continue;
                }

                ChunkBuildResult<T> result;

                long buildStart = FrameProfiler.beginBuild();

                ChunkBuilder.this.activeWorkers.incrementAndGet();

                try {
                    // Perform the build task with this worker's local resources and obtain the result
                    result = job.task.performBuild(this.cache, this.bufferCache, job);
                } catch (Throwable e) {
                    // Propagate any exception from chunk building
                    job.future.completeExceptionally(e);
                    Relictium.logger().error("Chunk build failed", e);
                    continue;
                } finally {
                    ChunkBuilder.this.activeWorkers.decrementAndGet();
                    // TEMPORARY [FRAME]: include cancelled attempts that reached performBuild.
                    if (FrameProfiler.isEnabled()) {
                        FrameProfiler.endBuild(buildStart, job.task instanceof ChunkRenderRebuildTask ? FrameProfiler.BuildKind.REBUILD
                                : job.task instanceof ChunkRenderTranslucencySortTask ? FrameProfiler.BuildKind.SORT
                                : job.task instanceof ChunkRenderEmptyBuildTask ? FrameProfiler.BuildKind.EMPTY
                                : FrameProfiler.BuildKind.OTHER);
                    }
                    job.task.releaseResources();
                }

                // The result can be null if the task is cancelled
                if (result != null) {
                    // Notify the future that the result is now available
                    job.future.complete(result);
                } else if (!job.isCancelled()) {
                    // If the job wasn't cancelled and no result was produced, we've hit a bug
                    job.future.completeExceptionally(new RuntimeException("No result was produced by the task"));
                }
            }
        }

        /**
         * Returns the next task which this worker can work on, blocking until one becomes available.
         */
        private WrappedTask<T> getNextJob() {
            WrappedTask<T> job = ChunkBuilder.this.buildQueue.poll();

            if (job == null) {
                try {
                    job = ChunkBuilder.this.buildQueue.take();
                } catch (InterruptedException e) {
                    return null;
                }
            }

            if (job != null) {
                ChunkBuilder.this.buildQueueSize.decrementAndGet();
            }

            return job;
        }
    }

    private static class WrappedTask<T extends ChunkGraphicsState> implements CancellationSource {
        private final ChunkRenderBuildTask<T> task;
        private final CompletableFuture<ChunkBuildResult<T>> future;

        private WrappedTask(ChunkRenderBuildTask<T> task) {
            this.task = task;
            this.future = new CompletableFuture<>();
        }

        @Override
        public boolean isCancelled() {
            return this.future.isCancelled();
        }
    }
}
