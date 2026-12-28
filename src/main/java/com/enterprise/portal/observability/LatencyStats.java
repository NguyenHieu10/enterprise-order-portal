package com.enterprise.portal.observability;

import java.util.Arrays;
import java.util.List;

/**
 * Immutable latency distribution summary (in milliseconds) computed from monotonic nanosecond samples.
 */
public record LatencyStats(
        int count,
        double minMs,
        double avgMs,
        double p50Ms,
        double p95Ms,
        double p99Ms,
        double maxMs) {

    private static final double NANOS_PER_MILLI = 1_000_000.0;

    public static LatencyStats fromNanos(List<Long> samplesNanos) {
        if (samplesNanos == null || samplesNanos.isEmpty()) {
            throw new IllegalArgumentException("samplesNanos must not be null or empty");
        }

        int n = samplesNanos.size();
        long[] sorted = new long[n];
        double sumNanos = 0.0;
        for (int i = 0; i < n; i++) {
            Long sample = samplesNanos.get(i);
            if (sample == null || sample < 0L) {
                throw new IllegalArgumentException("Every latency sample must be non-null and non-negative");
            }
            sorted[i] = sample;
            sumNanos += sample;
        }
        // Sắp xếp trên mảng bản sao nguyên thủy để không đột biến danh sách gốc của caller
        Arrays.sort(sorted);

        double minMs = toRoundedMs(sorted[0]);
        double avgMs = toRoundedMs(sumNanos / n);
        double p50Ms = toRoundedMs(percentileNearestRank(sorted, 0.50));
        double p95Ms = toRoundedMs(percentileNearestRank(sorted, 0.95));
        double p99Ms = toRoundedMs(percentileNearestRank(sorted, 0.99));
        double maxMs = toRoundedMs(sorted[n - 1]);

        return new LatencyStats(n, minMs, avgMs, p50Ms, p95Ms, p99Ms, maxMs);
    }

    private static long percentileNearestRank(long[] sorted, double percentile) {
        int n = sorted.length;
        int index = Math.min(n - 1, Math.max(0, (int) Math.ceil(percentile * n) - 1));
        return sorted[index];
    }

    private static double toRoundedMs(double nanos) {
        return Math.round((nanos / NANOS_PER_MILLI) * 100.0) / 100.0;
    }
}
