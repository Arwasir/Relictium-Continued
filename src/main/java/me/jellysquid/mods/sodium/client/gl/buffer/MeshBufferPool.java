package me.jellysquid.mods.sodium.client.gl.buffer;

import me.jellysquid.mods.sodium.client.util.FrameProfiler;
import net.minecraft.client.renderer.GLAllocation;

import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Small pool of direct mesh buffers.
 *
 * <p>Chunk workers build every pass of a chunk into a fresh direct buffer, and the render thread
 * uploads it. Before this pool existed every rebuilt pass allocated a new direct buffer, which
 * dominated the loading-time direct-memory churn and helped drive G1 pauses. Buffers are only
 * returned here when the pass does not keep a CPU copy for translucency sorting, so a pooled
 * buffer is never handed out while a retained copy still references it.</p>
 */
public final class MeshBufferPool {
    private static final int MAX_POOLED_BUFFERS = 64;
    private static final long MAX_POOLED_BYTES = 64L * 1024L * 1024L;

    private static final ConcurrentLinkedQueue<ByteBuffer> BUFFERS = new ConcurrentLinkedQueue<>();
    private static final AtomicLong POOLED_BYTES = new AtomicLong();
    private static final AtomicInteger POOLED_COUNT = new AtomicInteger();

    private MeshBufferPool() {
    }

    /**
     * Returns a direct buffer whose capacity is at least {@code length}, with position 0.
     */
    public static ByteBuffer acquire(int length) {
        int wanted = bucketSize(length);

        ByteBuffer best = null;

        for (int i = 0; i < MAX_POOLED_BUFFERS; i++) {
            ByteBuffer candidate = BUFFERS.poll();

            if (candidate == null) {
                break;
            }

            // Keep the count in sync with the queue without calling
            // ConcurrentLinkedQueue.size() (an O(n) traversal) on every mesh.
            POOLED_COUNT.decrementAndGet();

            if (candidate.capacity() < wanted) {
                BUFFERS.offer(candidate);
                POOLED_COUNT.incrementAndGet();
                continue;
            }

            if (best == null || candidate.capacity() < best.capacity()) {
                if (best != null) {
                    BUFFERS.offer(best);
                    POOLED_COUNT.incrementAndGet();
                }

                best = candidate;
                continue;
            }

            BUFFERS.offer(candidate);
            POOLED_COUNT.incrementAndGet();
        }

        if (best != null) {
            POOLED_BYTES.addAndGet(-best.capacity());
            best.clear();

            return best;
        }

        ByteBuffer created = GLAllocation.createDirectByteBuffer(wanted);
        FrameProfiler.addDirectBytes(wanted);

        return created;
    }

    /**
     * Offers a buffer that is no longer referenced by any mesh. Buffers held by a retained
     * translucency copy must not be passed here.
     */
    public static void release(ByteBuffer buffer) {
        if (buffer == null) {
            return;
        }

        int capacity = buffer.capacity();

        if (capacity <= 0 || POOLED_COUNT.get() >= MAX_POOLED_BUFFERS) {
            return;
        }

        if (POOLED_BYTES.get() + capacity > MAX_POOLED_BYTES) {
            return;
        }

        if (POOLED_BYTES.addAndGet(capacity) > MAX_POOLED_BYTES) {
            POOLED_BYTES.addAndGet(-capacity);
            return;
        }

        buffer.clear();
        BUFFERS.offer(buffer);
        POOLED_COUNT.incrementAndGet();
    }

    private static int bucketSize(int length) {
        if (length <= 4096) {
            return 4096;
        }

        int highest = Integer.highestOneBit(length - 1);

        return highest >= (1 << 30) ? length : highest << 1;
    }
}
