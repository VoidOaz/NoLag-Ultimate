package me.nolag.util;

import java.util.Arrays;

public final class WeightedRollingCounter {

    private final long[] bucketIds;
    private final int[] counts;
    private final long bucketNanos;

    public WeightedRollingCounter(int bucketCount, long bucketNanos) {
        if (bucketNanos <= 0L) {
            throw new IllegalArgumentException("bucketNanos must be positive");
        }
        this.bucketIds = new long[Math.max(4, bucketCount)];
        this.counts = new int[this.bucketIds.length];
        this.bucketNanos = bucketNanos;
        Arrays.fill(this.bucketIds, Long.MIN_VALUE);
    }

    public long bucketNanos() {
        return bucketNanos;
    }

    public int capacity() {
        return bucketIds.length;
    }

    public synchronized void reset() {
        Arrays.fill(this.bucketIds, Long.MIN_VALUE);
        Arrays.fill(this.counts, 0);
    }

    public synchronized void record(long nowNanos, int amount) {
        int index = prepareBucket(Math.floorDiv(nowNanos, bucketNanos));
        counts[index] = saturatingAdd(counts[index], amount);
    }

    public synchronized void recordCapped(long nowNanos, int amount, int perBucketCap) {
        int index = prepareBucket(Math.floorDiv(nowNanos, bucketNanos));
        int next = saturatingAdd(counts[index], amount);
        counts[index] = perBucketCap > 0 ? Math.min(perBucketCap, next) : next;
    }

    private int prepareBucket(long bucketId) {
        int index = Math.floorMod(bucketId, bucketIds.length);
        if (bucketIds[index] != bucketId) {
            bucketIds[index] = bucketId;
            counts[index] = 0;
        }
        return index;
    }

    public synchronized int total(long nowNanos, long windowNanos) {
        if (windowNanos <= 0L) {
            return 0;
        }
        long currentBucket = Math.floorDiv(nowNanos, bucketNanos);
        long elapsedInCurrent = Math.floorMod(nowNanos, bucketNanos);
        long priorNanos = Math.max(0L, windowNanos - elapsedInCurrent);
        long priorFullBuckets = Math.floorDiv(priorNanos, bucketNanos);
        long remainderNanos = priorNanos - priorFullBuckets * bucketNanos;
        int maxBucketSpan = bucketIds.length - 1;
        long maxAge = Math.min(maxBucketSpan, priorFullBuckets + (remainderNanos > 0L ? 1L : 0L));
        double partialWeight = remainderNanos > 0L ? (double) remainderNanos / (double) bucketNanos : 0.0D;

        double total = 0.0D;
        for (int i = 0; i < bucketIds.length; i++) {
            long id = bucketIds[i];
            if (id == Long.MIN_VALUE || id > currentBucket) {
                continue;
            }
            long age = currentBucket - id;
            if (age > maxAge) {
                continue;
            }
            int count = counts[i];
            if (count <= 0) {
                continue;
            }
            if (age == priorFullBuckets + 1L && remainderNanos > 0L) {
                total += count * partialWeight;
            } else if (age <= priorFullBuckets) {
                total += count;
            }
        }
        if (total <= 0.0D) {
            return 0;
        }
        return (int) Math.min(Integer.MAX_VALUE - 1L, Math.round(total));
    }

    public synchronized int activeBucketCount(long nowNanos, long windowNanos) {
        if (windowNanos <= 0L) {
            return 0;
        }
        long currentBucket = Math.floorDiv(nowNanos, bucketNanos);
        long elapsedInCurrent = Math.floorMod(nowNanos, bucketNanos);
        long priorNanos = Math.max(0L, windowNanos - elapsedInCurrent);
        long priorFullBuckets = Math.floorDiv(priorNanos, bucketNanos);
        long remainderNanos = priorNanos - priorFullBuckets * bucketNanos;
        int maxBucketSpan = bucketIds.length - 1;
        long maxAge = Math.min(maxBucketSpan, priorFullBuckets + (remainderNanos > 0L ? 1L : 0L));

        int active = 0;
        for (int i = 0; i < bucketIds.length; i++) {
            long id = bucketIds[i];
            if (id == Long.MIN_VALUE || id > currentBucket) {
                continue;
            }
            long age = currentBucket - id;
            if (age <= maxAge && counts[i] > 0) {
                active++;
            }
        }
        return active;
    }

    private static int saturatingAdd(int current, int increment) {
        if (increment <= 0) {
            return current;
        }
        return (int) Math.min(Integer.MAX_VALUE - 1L, (long) current + increment);
    }
}
