package me.jellysquid.mods.sodium.client.util;

import io.themade4.relictium.Relictium;
import me.jellysquid.mods.sodium.client.render.chunk.passes.BlockRenderPass;

import java.lang.management.BufferPoolMXBean;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Lightweight, opt-in frame profiler.
 *
 * <p>Enable with {@code -Drelictium.frameProfiler=true}. One report is written every five seconds; when disabled,
 * every entry point is a single boolean check and the JIT removes the timing work.</p>
 */
public final class FrameProfiler {
    public static final int FRAME = 0;
    public static final int UPDATE = 1;
    public static final int CHUNK_UPDATE = 2;
    public static final int CACHE = 3;
    public static final int UPLOAD = 4;
    public static final int CULL_TOTAL = 5;
    public static final int CULL_PREPARE = 6;
    public static final int CULL_SEARCH = 7;
    public static final int CULL_ADD = 8;
    public static final int PASS_BEGIN = 9;
    public static final int PASS_RENDER = 10;
    public static final int PASS_END = 11;
    public static final int PASS_FLUSH = 12;
    public static final int DRAW_SETUP = 13;
    public static final int DRAW_COMMANDS = 14;
    public static final int DRAW_GL = 15;
    public static final int TICK = 16;
    public static final int PRESENT = 17;
    public static final int ENTITIES = 18;
    public static final int PARTICLES = 19;

    public static final int PASS_BASE = 20;
    // TEMPORARY [TICK]: append after the pass slots. Scheduled work is outside runTick.
    public static final int TASKS = PASS_BASE + BlockRenderPass.COUNT;
    public static final int TICK_TEXTURES = TASKS + 1;
    public static final int TICK_ENTITIES = TASKS + 2;
    public static final int TICK_SOUND = TASKS + 3;
    public static final int TICK_WORLD = TASKS + 4;
    public static final int TICK_PARTICLES = TASKS + 5;
    private static final int SECTION_COUNT = TICK_PARTICLES + 1;

    private static final boolean ENABLED = Boolean.getBoolean("relictium.frameProfiler");
    private static final long REPORT_INTERVAL = 5_000_000_000L;
    private static final double NANOS_PER_MILLI = 1_000_000.0;

    private static final long[] TOTALS = new long[SECTION_COUNT];
    private static final long[] MAXIMA = new long[SECTION_COUNT];
    private static final long[] CURRENT = new long[SECTION_COUNT];

    private static final int MAX_HITCH_REPORTS = 2;
    private static int hitchReports;

    // TEMPORARY [FRAME] split: count completed worker attempts, not submissions.
    public enum BuildKind {
        REBUILD, SORT, EMPTY, OTHER;

        private final AtomicLong count = new AtomicLong();
        private final AtomicLong nanos = new AtomicLong();
    }
    private static final AtomicLong BUILD_MAX = new AtomicLong();
    private static final LongAdder DIRECT_BYTES = new LongAdder();

    private static int frames;
    private static long searches, candidates, visibleIds;
    private static long windowStart;
    private static long frameStart;

    // Spike histogram: frames at or above these durations, per report window.
    private static final long SPIKE_4_MS = 4_000_000L;
    private static final long SPIKE_10_MS = 10_000_000L;
    private static final long SPIKE_20_MS = 20_000_000L;

    private static int spike4;
    private static int spike10;
    private static int spike20;

    private static final BufferPoolMXBean DIRECT_BUFFER_POOL = findBufferPool("direct");
    private static final BufferPoolMXBean MAPPED_BUFFER_POOL = findBufferPool("mapped");

    private static BufferPoolMXBean findBufferPool(String name) {
        for (BufferPoolMXBean pool : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
            if (name.equals(pool.getName())) {
                return pool;
            }
        }

        return null;
    }

    private FrameProfiler() {
    }

    public static boolean isEnabled() {
        return ENABLED;
    }

    public static long begin() {
        return ENABLED ? System.nanoTime() : 0L;
    }

    public static void add(int section, long start) {
        if (!ENABLED || start == 0L) {
            return;
        }

        long duration = System.nanoTime() - start;

        TOTALS[section] += duration;
        CURRENT[section] += duration;

        if (duration > MAXIMA[section]) {
            MAXIMA[section] = duration;
        }
    }

    public static long beginBuild() {
        return ENABLED ? System.nanoTime() : 0L;
    }

    public static void recordCull(int visited, int returned) {
        if (ENABLED) {
            searches++;
            candidates += visited;
            visibleIds += returned;
        }
    }

    public static void endBuild(long start) {
        endBuild(start, BuildKind.OTHER);
    }

    public static void endBuild(long start, BuildKind kind) {
        if (!ENABLED || start == 0L) {
            return;
        }

        long duration = System.nanoTime() - start;

        kind.nanos.addAndGet(duration);
        kind.count.incrementAndGet();

        long previous;

        while (duration > (previous = BUILD_MAX.get()) && !BUILD_MAX.compareAndSet(previous, duration)) {
            // Retry while another worker reports a larger value.
        }
    }

    public static void addDirectBytes(int bytes) {
        if (ENABLED) {
            DIRECT_BYTES.add(bytes);
        }
    }

    public static void frameStart() {
        if (ENABLED) {
            frameStart = System.nanoTime();

            Arrays.fill(CURRENT, 0L);
            ticks = 0;

            if (windowStart == 0L) {
                windowStart = frameStart;
            }
        }
    }

    public static void frameEnd() {
        if (!ENABLED) {
            return;
        }

        long now = System.nanoTime();

        if (frameStart == 0L) {
            frameStart = now;
            return;
        }

        long duration = now - frameStart;

        if (CURRENT[TICK] > worstTick[TICK]) {
            System.arraycopy(CURRENT, 0, worstTick, 0, SECTION_COUNT);
            worstTicks = ticks;
            worstFrame = duration;
            worstOffset = now - windowStart;
        }

        TOTALS[FRAME] += duration;

        if (duration > MAXIMA[FRAME]) {
            MAXIMA[FRAME] = duration;
        }

        if (duration >= SPIKE_20_MS) {
            spike20++;
        } else if (duration >= SPIKE_10_MS) {
            spike10++;
        } else if (duration >= SPIKE_4_MS) {
            spike4++;
        }

        if (duration >= SPIKE_20_MS) {
            reportHitch(duration);
        }

        frames++;

        if (now - windowStart >= REPORT_INTERVAL) {
            report(now);
        }
    }

    private static void report(long now) {
        reportTick();
        double frameCount = Math.max(1, frames);
        double frameAverage = average(FRAME, frameCount);
        double updateAverage = average(UPDATE, frameCount);
        double tickAverage = average(TICK, frameCount);
        double presentAverage = average(PRESENT, frameCount);
        double entityAverage = average(ENTITIES, frameCount);
        double particleAverage = average(PARTICLES, frameCount);
        double passBeginAverage = average(PASS_BEGIN, frameCount);
        double passRenderAverage = average(PASS_RENDER, frameCount);
        double passEndAverage = average(PASS_END, frameCount);
        double passFlushAverage = average(PASS_FLUSH, frameCount);
        double otherAverage = frameAverage - updateAverage - tickAverage - presentAverage -
                entityAverage - particleAverage -
                passBeginAverage - passRenderAverage - passEndAverage - passFlushAverage;

        Relictium.logger().info("[FRAME] frames={} avg={}ms max={}ms | update={} chunkUpdate={} cache={} uploads={} | "
                        + "cull={} (prepare={} search={} add={}) | pass begin={} render={} end={} flush={} | "
                        + "solid={} cutout={} mipped={} translucent={} | draw setup={} commands={} gl={} | "
                        + "tick={} present={} entity={} particles={} other={}ms",
                frames, format(frameAverage), format(MAXIMA[FRAME] / NANOS_PER_MILLI),
                format(updateAverage), format(average(CHUNK_UPDATE, frameCount)),
                format(average(CACHE, frameCount)), format(average(UPLOAD, frameCount)),
                format(average(CULL_TOTAL, frameCount)), format(average(CULL_PREPARE, frameCount)),
                format(average(CULL_SEARCH, frameCount)), format(average(CULL_ADD, frameCount)),
                format(passBeginAverage), format(passRenderAverage), format(passEndAverage), format(passFlushAverage),
                format(average(PASS_BASE + BlockRenderPass.SOLID.ordinal(), frameCount)),
                format(average(PASS_BASE + BlockRenderPass.CUTOUT.ordinal(), frameCount)),
                format(average(PASS_BASE + BlockRenderPass.CUTOUT_MIPPED.ordinal(), frameCount)),
                format(average(PASS_BASE + BlockRenderPass.TRANSLUCENT.ordinal(), frameCount)),
                format(average(DRAW_SETUP, frameCount)), format(average(DRAW_COMMANDS, frameCount)),
                format(average(DRAW_GL, frameCount)),
                format(tickAverage), format(presentAverage), format(entityAverage), format(particleAverage),
                format(otherAverage));

        long builds = 0L, buildNanos = 0L;
        long buildMax = BUILD_MAX.getAndSet(0L);
        StringBuilder split = new StringBuilder();
        for (BuildKind kind : BuildKind.values()) {
            long count = kind.count.getAndSet(0L);
            long nanos = kind.nanos.getAndSet(0L);
            builds += count;
            buildNanos += nanos;
            split.append(' ').append(kind.name()).append('=').append(count)
                    .append('/').append(format(nanos / NANOS_PER_MILLI)).append("ms");
        }

        long directCount = DIRECT_BUFFER_POOL != null ? DIRECT_BUFFER_POOL.getCount() : -1L;
        long directBytes = DIRECT_BUFFER_POOL != null ? DIRECT_BUFFER_POOL.getMemoryUsed() : 0L;
        long mappedCount = MAPPED_BUFFER_POOL != null ? MAPPED_BUFFER_POOL.getCount() : -1L;
        long mappedBytes = MAPPED_BUFFER_POOL != null ? MAPPED_BUFFER_POOL.getMemoryUsed() : 0L;

        Runtime runtime = Runtime.getRuntime();
        long heapUsed = runtime.totalMemory() - runtime.freeMemory();

        Relictium.logger().info("[FRAME] build avg={}ms n={} max={}ms | direct=+{} MiB | spikes(4-10/10-20/20+ms)={}/{}/{} | "
                        + "heap={}MiB directPool={}buf/{}MiB mappedPool={}buf/{}MiB | tasks(n/ms){} | searches={} candidates={} ids={}",
                builds == 0L ? "0.00" : format(buildNanos / (double) builds / NANOS_PER_MILLI),
                builds, format(buildMax / NANOS_PER_MILLI),
                format(DIRECT_BYTES.sum() / 1048576.0),
                spike4, spike10, spike20,
                format(heapUsed / 1048576.0),
                directCount, format(directBytes / 1048576.0),
                mappedCount, format(mappedBytes / 1048576.0), split.toString(), searches, candidates, visibleIds);
        searches = candidates = visibleIds = 0L;

        Arrays.fill(TOTALS, 0L);
        Arrays.fill(MAXIMA, 0L);

        spike4 = 0;
        spike10 = 0;
        spike20 = 0;
        hitchReports = 0;

        frames = 0;
        windowStart = now;

        DIRECT_BYTES.reset();
    }

    // TEMPORARY [TICK]: one coherent sample, not independent phase maxima.
    private static final long[] worstTick = new long[SECTION_COUNT];
    private static int ticks, worstTicks;
    private static long worstFrame, worstOffset;

    public static void endTick(long start) {
        if (ENABLED) {
            add(TICK, start);
            ticks++;
        }
    }

    private static void reportTick() {
        if (worstTick[TICK] == 0L) {
            return;
        }
        long rest = worstTick[TICK] - worstTick[TICK_TEXTURES] - worstTick[TICK_ENTITIES]
                - worstTick[TICK_SOUND] - worstTick[TICK_WORLD] - worstTick[TICK_PARTICLES];
        Relictium.logger().info("[TICK] offset={}ms frame={} n={} tick={} textures={} entities={} sound={} world={} particles={} rest={} tasks={} tasksMax={}ms",
                format(worstOffset / NANOS_PER_MILLI), format(worstFrame / NANOS_PER_MILLI), worstTicks,
                format(worstTick[TICK] / NANOS_PER_MILLI), format(worstTick[TICK_TEXTURES] / NANOS_PER_MILLI),
                format(worstTick[TICK_ENTITIES] / NANOS_PER_MILLI), format(worstTick[TICK_SOUND] / NANOS_PER_MILLI),
                format(worstTick[TICK_WORLD] / NANOS_PER_MILLI), format(worstTick[TICK_PARTICLES] / NANOS_PER_MILLI),
                format(rest / NANOS_PER_MILLI), format(worstTick[TASKS] / NANOS_PER_MILLI), format(MAXIMA[TASKS] / NANOS_PER_MILLI));
        worstTick[TICK] = 0L;
    }

    /**
     * One bounded line per hitch frame: the phases of that specific frame, not a window average.
     * Two lines per report window at most, so a stutter burst cannot flood the log.
     */
    private static void reportHitch(long frameNanos) {
        if (hitchReports >= MAX_HITCH_REPORTS) {
            return;
        }

        hitchReports++;

        double frame = frameNanos / NANOS_PER_MILLI;
        double tick = CURRENT[TICK] / NANOS_PER_MILLI;
        double present = CURRENT[PRESENT] / NANOS_PER_MILLI;
        double update = CURRENT[UPDATE] / NANOS_PER_MILLI;
        double cull = CURRENT[CULL_TOTAL] / NANOS_PER_MILLI;
        double uploads = CURRENT[UPLOAD] / NANOS_PER_MILLI;
        double entities = CURRENT[ENTITIES] / NANOS_PER_MILLI;
        double particles = CURRENT[PARTICLES] / NANOS_PER_MILLI;
        double drawSetup = CURRENT[DRAW_SETUP] / NANOS_PER_MILLI;
        double drawCommands = CURRENT[DRAW_COMMANDS] / NANOS_PER_MILLI;
        double drawGl = CURRENT[DRAW_GL] / NANOS_PER_MILLI;
        double passes = (CURRENT[PASS_BEGIN] + CURRENT[PASS_RENDER] + CURRENT[PASS_END] + CURRENT[PASS_FLUSH]) / NANOS_PER_MILLI;
        double other = frame - tick - present - update - passes - entities - particles;

        Relictium.logger().info("[HITCH] frame={}ms | tick={} update={} (cull={}) uploads={} | "
                        + "pass={} draw setup={} commands={} gl={} | present={} entity={} particles={} other={}ms",
                format(frame), format(tick), format(update), format(cull), format(uploads),
                format(passes), format(drawSetup), format(drawCommands), format(drawGl),
                format(present), format(entities), format(particles), format(other));
    }

    private static double average(int section, double frameCount) {
        return TOTALS[section] / frameCount / NANOS_PER_MILLI;
    }

    private static String format(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }
}
