package me.nolag.modules.physics;

import me.nolag.util.WeightedRollingCounter;

public final class RedstoneActivityWindow {

    private static final int BUCKET_COUNT = 8;
    private static final long DEFAULT_WINDOW_NANOS = 2_000_000_000L;

    private WeightedRollingCounter counter;
    private long configuredWindowNanos;
    private long lastSeenNanos;
    private long firstObservedEmptyNanos = Long.MIN_VALUE;
    private boolean retired;
    private boolean hasSample;

    public RedstoneActivityWindow() {
        this.counter = null;
        this.configuredWindowNanos = DEFAULT_WINDOW_NANOS;
    }

    public RedstoneActivityWindow(long windowNanos) {
        long clamped = Math.max(BUCKET_COUNT, windowNanos);
        this.configuredWindowNanos = clamped;
        this.counter = new WeightedRollingCounter(BUCKET_COUNT, Math.max(1L, clamped / BUCKET_COUNT));
    }

    public synchronized void reset(long nowNanos) {
        if (counter != null) {
            counter.reset();
        }
        lastSeenNanos = nowNanos;
        firstObservedEmptyNanos = Long.MIN_VALUE;
        retired = false;
        hasSample = false;
    }

    public synchronized int record(long nowNanos, long windowNanos, int maximumUpdates) {
        if (retired) {
            return -1;
        }
        if (counter == null) {
            long effectiveInitWindow = windowNanos > 0L ? Math.max(BUCKET_COUNT, windowNanos) : configuredWindowNanos;
            configuredWindowNanos = effectiveInitWindow;
            counter = new WeightedRollingCounter(BUCKET_COUNT, Math.max(1L, effectiveInitWindow / BUCKET_COUNT));
        }
        int cap = saturatingCap(maximumUpdates);
        long effectiveWindow = effectiveWindow(windowNanos);
        counter.recordCapped(nowNanos, 1, cap);
        lastSeenNanos = nowNanos;
        firstObservedEmptyNanos = Long.MIN_VALUE;
        hasSample = true;
        return Math.min(cap, counter.total(nowNanos, effectiveWindow));
    }

    public synchronized int getUpdates(long nowNanos, long windowNanos) {
        if (retired || !hasSample || counter == null) {
            return 0;
        }
        return counter.total(nowNanos, effectiveWindow(windowNanos));
    }

    public synchronized int activeBuckets(long nowNanos, long windowNanos) {
        if (retired || !hasSample || counter == null) {
            return 0;
        }
        return counter.activeBucketCount(nowNanos, effectiveWindow(windowNanos));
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
            if (firstObservedEmptyNanos == Long.MIN_VALUE) {
                firstObservedEmptyNanos = nowNanos;
                return false;
            }
            long emptyAge = nowNanos - firstObservedEmptyNanos;
            if (emptyAge > expirationNanos) {
                retired = true;
                return true;
            }
            return false;
        }
        long age = nowNanos - lastSeenNanos;
        if (age < 0L || age <= expirationNanos) {
            return false;
        }
        retired = true;
        return true;
    }

    private long effectiveWindow(long windowNanos) {
        if (windowNanos <= 0L) {
            return configuredWindowNanos;
        }
        long maxCovered = counter.bucketNanos() * BUCKET_COUNT;
        return Math.min(windowNanos, maxCovered);
    }

    private static int saturatingCap(int maximumUpdates) {
        long cap = (long) maximumUpdates + 1L;
        if (cap < 1L) {
            cap = 1L;
        }
        return (int) Math.min(Integer.MAX_VALUE, cap);
    }
}
