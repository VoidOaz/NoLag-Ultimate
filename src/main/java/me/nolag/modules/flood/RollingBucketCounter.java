package me.nolag.modules.flood;

import me.nolag.util.WeightedRollingCounter;

final class RollingBucketCounter {

    private final WeightedRollingCounter delegate;

    RollingBucketCounter(int bucketCount, long bucketNanos) {
        this.delegate = new WeightedRollingCounter(bucketCount, bucketNanos);
    }

    void reset() {
        delegate.reset();
    }

    void record(long now, int amount) {
        delegate.record(now, amount);
    }

    int total(long now, long windowNanos) {
        return delegate.total(now, windowNanos);
    }
}
