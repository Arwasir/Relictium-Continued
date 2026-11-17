package me.jellysquid.mods.sodium.client.util;

import io.themade4.relictium.Relictium;
import me.jellysquid.mods.sodium.client.render.chunk.passes.BlockRenderPass;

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

    public static final int PASS_BASE = 16;
    private static final int SECTION_COUNT = PASS_BASE + BlockRenderPass.COUNT;

    private static final boolean ENABLED = Boolean.getBoolean("relictium.frameProfiler");
    private static final long REPORT_INTERVAL = 5_000_000_000L;
    private static final double NANOS_PER_MILLI = 1_000_000.0;

    private static final long[] TOTALS = new long[SECTION_COUNT];
    private static final long[] MAXIMA = new long[SECTION_COUNT];

    private static final LongAdder BUILD_TOTAL = new LongAdder();
    private static final LongAdder BUILD_COUNT = new LongAdder();
    private static final AtomicLong BUILD_MAX = new AtomicLong();
    private static final LongAdder DIRECT_BYTES = new LongAdder();

    private static int frames;
    private static long windowStart;
    private static long frameStart;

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

        if (duration > MAXIMA[section]) {
            MAXIMA[section] = duration;
        }
    }

    public static long beginBuild() {
        return ENABLED ? System.nanoTime() : 0L;
    }

    public static void endBuild(long start) {
        if (!ENABLED || start == 0L) {
            return;
        }

        long duration = System.nanoTime() - start;

        BUILD_TOTAL.add(duration);
        BUILD_COUNT.increment();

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

        TOTALS[FRAME] += duration;

        if (duration > MAXIMA[FRAME]) {
            MAXIMA[FRAME] = duration;
        }

        frames++;

        if (now - windowStart >= REPORT_INTERVAL) {
            report(now);
        }
    }

    private static void report(long now) {
        double frameCount = Math.max(1, frames);
        double frameAverage = average(FRAME, frameCount);
        double updateAverage = average(UPDATE, frameCount);
        double passBeginAverage = average(PASS_BEGIN, frameCount);
        double passRenderAverage = average(PASS_RENDER, frameCount);
        double passEndAverage = average(PASS_END, frameCount);
        double passFlushAverage = average(PASS_FLUSH, frameCount);
        double otherAverage = frameAverage - updateAverage - passBeginAverage - passRenderAverage - passEndAverage - passFlushAverage;

        Relictium.logger().info("[FRAME] frames={} avg={}ms max={}ms | update={} chunkUpdate={} cache={} uploads={} | "
                        + "cull={} (prepare={} search={} add={}) | pass begin={} render={} end={} flush={} | "
                        + "solid={} cutout={} mipped={} translucent={} | draw setup={} commands={} gl={} | other={}ms",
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
                format(average(DRAW_GL, frameCount)), format(otherAverage));

        long builds = BUILD_COUNT.sum();

        Relictium.logger().info("[FRAME] build avg={}ms n={} max={}ms | direct=+{} MiB",
                builds == 0L ? "0.00" : format(BUILD_TOTAL.sum() / (double) builds / NANOS_PER_MILLI),
                builds, format(BUILD_MAX.get() / NANOS_PER_MILLI),
                format(DIRECT_BYTES.sum() / 1048576.0));

        Arrays.fill(TOTALS, 0L);
        Arrays.fill(MAXIMA, 0L);

        frames = 0;
        windowStart = now;

        BUILD_TOTAL.reset();
        BUILD_COUNT.reset();
        BUILD_MAX.set(0L);
        DIRECT_BYTES.reset();
    }

    private static double average(int section, double frameCount) {
        return TOTALS[section] / frameCount / NANOS_PER_MILLI;
    }

    private static String format(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }
}
