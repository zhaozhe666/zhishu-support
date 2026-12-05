package com.zhishu.support.common.metrics;

import java.util.concurrent.atomic.LongAdder;

/** 固定桶，无请求标签或样本保留；分位值是桶上界，精确分位值由隔离验收计算。 */
public final class BoundedLatency {
    private static final long[] MICROS = {100, 250, 500, 1_000, 2_000, 5_000, 10_000, 20_000,
            50_000, 100_000, 200_000, 500_000, 1_000_000, 2_000_000, 5_000_000, 10_000_000,
            20_000_000, 30_000_000, 60_000_000, 120_000_000, 300_000_000, Long.MAX_VALUE};
    private final LongAdder[] buckets = new LongAdder[MICROS.length];

    public BoundedLatency() {
        for (int i = 0; i < buckets.length; i++) buckets[i] = new LongAdder();
    }

    public void record(long nanos) {
        long micros = Math.max(0, nanos / 1_000);
        for (int i = 0; i < MICROS.length; i++) {
            if (micros <= MICROS[i]) {
                buckets[i].increment();
                return;
            }
        }
    }

    public Snapshot snapshot() {
        long[] counts = new long[buckets.length];
        long total = 0;
        for (int i = 0; i < buckets.length; i++) total += counts[i] = buckets[i].sum();
        return new Snapshot(total, quantile(counts, total, 0.50), quantile(counts, total, 0.95));
    }

    private static double quantile(long[] counts, long total, double fraction) {
        if (total == 0) return 0;
        long threshold = (long) Math.ceil(total * fraction), cumulative = 0;
        for (int i = 0; i < counts.length; i++) {
            if ((cumulative += counts[i]) >= threshold) return MICROS[i] / 1_000.0;
        }
        return 0;
    }

    public record Snapshot(long count, double p50UpperMillis, double p95UpperMillis) {}
}
