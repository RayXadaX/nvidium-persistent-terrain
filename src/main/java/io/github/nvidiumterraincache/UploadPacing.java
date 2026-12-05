package io.github.nvidiumterraincache;

import java.util.Arrays;
import java.util.Locale;

final class UploadPacing {
    private static final long NS_PER_MS = 1_000_000L;
    private static final int KIB = 1024;
    private static final int MINIMUM = 128 * KIB;
    private final long opened = System.nanoTime();
    private final long[] intervals = new long[256];
    private int sampleCount;
    private long previousFrame;
    private long firstUpload;
    private long firstDistantUpload;
    private long lastCommit;
    private double baseline;
    private int bytes;
    private int liveBuilds;
    private long refreshStats;
    private String slowFrames = "";

    int next(CacheSettings settings, long now) {
        int ceiling = settings.uploadKiB() * KIB;
        if (bytes == 0) bytes = Math.min(ceiling, 768 * KIB);
        long delta = previousFrame == 0 ? 0 : now - previousFrame;
        previousFrame = now;
        if (delta > 0 && delta < 250 * NS_PER_MS) {
            intervals[sampleCount++ & (intervals.length - 1)] = delta;
            if (baseline == 0) baseline = delta;
            baseline += (delta - baseline) * (delta < baseline ? 0.09 : 0.005);
        }
        if (!settings.adaptive()) {
            bytes = ceiling;
        } else if (liveBuilds >= 12 || lastCommit > 2 * NS_PER_MS
                || (delta > 0 && delta < 250 * NS_PER_MS && delta > baseline * 1.40 + 2 * NS_PER_MS)) {
            bytes = Math.max(MINIMUM, bytes * 3 / 4);
        } else if (lastCommit < NS_PER_MS && liveBuilds < 4) {
            bytes = Math.min(ceiling, bytes + 48 * KIB);
        }
        lastCommit = 0;
        liveBuilds = 0;
        return Math.min(ceiling, bytes);
    }

    void liveBuild() {
        liveBuilds++;
    }

    void uploaded(boolean distant) {
        if (firstUpload == 0) firstUpload = System.nanoTime() - opened;
        if (distant && firstDistantUpload == 0) firstDistantUpload = System.nanoTime() - opened;
    }

    void committed(long elapsedNs) {
        lastCommit = elapsedNs;
    }

    String frameStats() {
        long now = System.nanoTime();
        if (now - refreshStats >= 500 * NS_PER_MS) {
            long[] ordered = Arrays.copyOf(intervals, Math.min(sampleCount, intervals.length));
            Arrays.sort(ordered);
            slowFrames = ordered.length == 0 ? "" : String.format(Locale.ROOT, "frame p95/p99 %.1f/%.1f ms",
                    percentile(ordered, 0.95) / (double) NS_PER_MS, percentile(ordered, 0.99) / (double) NS_PER_MS);
            refreshStats = now;
        }
        return slowFrames;
    }

    private static long percentile(long[] sorted, double fraction) {
        return sorted[(int) Math.ceil(sorted.length * fraction) - 1];
    }

    String latency() {
        return "first upload " + millis(firstUpload) + " / distant " + millis(firstDistantUpload);
    }

    private static String millis(long value) {
        return value == 0 ? "—" : (value / NS_PER_MS) + " ms";
    }
}
