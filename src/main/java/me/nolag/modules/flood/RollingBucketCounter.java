package me.nolag.modules.flood;

import java.util.Arrays;

final class RollingBucketCounter {
    private final long[] bucketIds;
    private final int[] counts;
    private final long bucketNanos;

    RollingBucketCounter(int bucketCount, long bucketNanos) {
        if (bucketNanos <= 0L) {
            throw new IllegalArgumentException("bucketNanos must be positive");
        }
        this.bucketIds = new long[Math.max(4, bucketCount)];
        this.counts = new int[this.bucketIds.length];
        this.bucketNanos = bucketNanos;
        Arrays.fill(this.bucketIds, Long.MIN_VALUE);
    }

    void record(long now, int amount) {
        long bucketId = Math.floorDiv(now, bucketNanos);
        int index = Math.floorMod(bucketId, bucketIds.length);
        if (bucketIds[index] != bucketId) {
            bucketIds[index] = bucketId;
            counts[index] = 0;
        }
        counts[index] = saturatingAdd(counts[index], amount);
    }

    int total(long now, long windowNanos) {
        long currentBucket = Math.floorDiv(now, bucketNanos);
        long bucketSpan = Math.max(1L, (windowNanos + bucketNanos - 1L) / bucketNanos);
        long total = 0L;
        for (int i = 0; i < bucketIds.length; i++) {
            long id = bucketIds[i];
            if (id == Long.MIN_VALUE || currentBucket - id >= bucketSpan || id > currentBucket) {
                continue;
            }
            total += counts[i];
            if (total >= Integer.MAX_VALUE - 1L) {
                return Integer.MAX_VALUE - 1;
            }
        }
        return (int) total;
    }

    private static int saturatingAdd(int current, int increment) {
        if (increment <= 0) return current;
        return (int) Math.min(Integer.MAX_VALUE - 1L, (long) current + increment);
    }
}
