package me.nolag.modules.physics;

import java.util.Arrays;

public final class RedstoneActivityWindow {

    private static final int BUCKET_COUNT = 8;

    private final long[] bucketIds = new long[BUCKET_COUNT];
    private final int[] bucketCounts = new int[BUCKET_COUNT];
    private long bucketNanos;
    private long lastSeenNanos;
    private boolean retired;
    private boolean hasSample;

    public RedstoneActivityWindow() {
        Arrays.fill(bucketIds, Long.MIN_VALUE);
    }

    public synchronized int record(long nowNanos, long windowNanos, int maximumUpdates) {
        if (retired) {
            return -1;
        }
        int cap = saturatingCap(maximumUpdates);
        long bucketWidth = bucketWidth(windowNanos);
        long currentBucket = Math.floorDiv(nowNanos, bucketWidth);
        evictStaleBuckets(currentBucket);

        int index = (int) Math.floorMod(currentBucket, BUCKET_COUNT);
        if (bucketIds[index] != currentBucket) {
            bucketIds[index] = currentBucket;
            bucketCounts[index] = 0;
        }
        if (bucketCounts[index] < cap) {
            bucketCounts[index]++;
        }
        lastSeenNanos = nowNanos;
        hasSample = true;
        return totalFor(currentBucket, cap);
    }

    public synchronized int getUpdates(long nowNanos, long windowNanos) {
        if (retired || !hasSample) {
            return 0;
        }
        long bucketWidth = bucketWidth(windowNanos);
        return totalFor(Math.floorDiv(nowNanos, bucketWidth), Integer.MAX_VALUE);
    }

    public synchronized long getLastSeenNanos() {
        return lastSeenNanos;
    }

    public synchronized boolean isRetired() {
        return retired;
    }

    public synchronized boolean retireIfExpired(long nowNanos, long expirationNanos) {
        if (retired) {
            return true;
        }
        if (!hasSample) {
            return false;
        }
        long age = nowNanos - lastSeenNanos;
        if (age < 0L || age <= expirationNanos) {
            return false;
        }
        retired = true;
        return true;
    }

    private long bucketWidth(long windowNanos) {
        long width = Math.max(1L, windowNanos / BUCKET_COUNT);
        if (bucketNanos != width) {
            bucketNanos = width;
            Arrays.fill(bucketIds, Long.MIN_VALUE);
            Arrays.fill(bucketCounts, 0);
            hasSample = false;
        }
        return bucketNanos;
    }

    private void evictStaleBuckets(long currentBucket) {
        for (int i = 0; i < BUCKET_COUNT; i++) {
            long id = bucketIds[i];
            if (id == Long.MIN_VALUE) {
                continue;
            }
            if (id > currentBucket || currentBucket - id >= BUCKET_COUNT) {
                bucketIds[i] = Long.MIN_VALUE;
                bucketCounts[i] = 0;
            }
        }
    }

    private int totalFor(long currentBucket, int cap) {
        long total = 0L;
        for (int i = 0; i < BUCKET_COUNT; i++) {
            long id = bucketIds[i];
            if (id == Long.MIN_VALUE || id > currentBucket || currentBucket - id >= BUCKET_COUNT) {
                continue;
            }
            total += bucketCounts[i];
        }
        return (int) Math.min(cap, total);
    }

    private static int saturatingCap(int maximumUpdates) {
        long cap = (long) maximumUpdates + 1L;
        if (cap < 1L) {
            cap = 1L;
        }
        return (int) Math.min(Integer.MAX_VALUE, cap);
    }
}
