package me.nolag.modules.flood;

import java.util.Arrays;

final class FluidFlowCellTable {

    private static final int MIN_CAPACITY = 64;
    private static final int MAX_CAPACITY = 1 << 20;
    private static final int SAMPLE_SIZE = 8;

    final long[] keys;
    final FlowCell[] values;
    final boolean[] used;
    final int mask;
    private final int maxLoad;
    private final int sampleStep;
    private long evictionCursor;
    private int trimCursor;
    int size;

    FluidFlowCellTable(int requestedCapacity) {
        int requested = Math.max(1, Math.min(MAX_CAPACITY / 3, requestedCapacity));
        int capacity = MIN_CAPACITY;
        int target = requested * 3;
        while (capacity < target) {
            capacity <<= 1;
        }
        this.keys = new long[capacity];
        this.values = new FlowCell[capacity];
        this.used = new boolean[capacity];
        this.mask = capacity - 1;
        this.maxLoad = capacity / 2;
        this.sampleStep = Math.max(1, ((capacity / SAMPLE_SIZE) - 1) | 1);
    }

    int capacity() {
        return values.length;
    }

    FlowCell getOrCreate(long key, int maxEntries) {
        int slot = findSlot(key);
        if (used[slot]) {
            return values[slot];
        }
        int limit = Math.max(1, Math.min(maxEntries, maxLoad));
        FlowCell cell = null;
        if (size >= limit) {
            cell = evictOneForReuse();
            slot = findSlot(key);
            if (used[slot]) {
                return values[slot];
            }
        }
        if (cell == null) {
            cell = new FlowCell();
        } else {
            cell.reset();
        }
        used[slot] = true;
        keys[slot] = key;
        values[slot] = cell;
        size++;
        return cell;
    }

    void trimTo(int maxEntries) {
        int limit = Math.max(1, Math.min(maxEntries, maxLoad));
        int budget = 64;
        while (size > limit && budget-- > 0) {
            evictOne();
        }
    }

    void removeAt(int index) {
        if (!used[index]) {
            return;
        }
        int hole = index;
        int next = (hole + 1) & mask;
        while (used[next]) {
            int home = mix64ToInt(keys[next]) & mask;
            if (((next - home) & mask) >= ((next - hole) & mask)) {
                keys[hole] = keys[next];
                values[hole] = values[next];
                hole = next;
            }
            next = (next + 1) & mask;
        }
        used[hole] = false;
        values[hole] = null;
        size--;
    }

    void trimExpired(long now, long ttlNanos) {
        trimExpiredStep(now, ttlNanos, values.length);
    }

    void trimExpiredStep(long now, long ttlNanos, int maxSlotsToScan) {
        if (size == 0) {
            trimCursor = 0;
            return;
        }
        int budget = Math.max(1, Math.min(values.length, maxSlotsToScan));
        int scanned = 0;
        while (scanned < budget && size > 0) {
            int slot = trimCursor & mask;
            if (used[slot]) {
                FlowCell cell = values[slot];
                if (cell.lastEventNanos == Long.MIN_VALUE || now - cell.lastEventNanos > ttlNanos) {
                    removeAt(slot);
                    if (!used[slot]) {
                        trimCursor = (trimCursor + 1) & mask;
                    }
                } else {
                    trimCursor = (trimCursor + 1) & mask;
                }
            } else {
                trimCursor = (trimCursor + 1) & mask;
            }
            scanned++;
        }
        if (size == 0) {
            trimCursor = 0;
        }
    }

    FluidFlowCellTable resized(int newRequestedCapacity) {
        FluidFlowCellTable next = new FluidFlowCellTable(newRequestedCapacity);
        if (size == 0) {
            return next;
        }
        int targetLimit = Math.max(1, Math.min(newRequestedCapacity, next.maxLoad));
        while (size > targetLimit) {
            evictOne();
        }
        for (int i = 0; i < values.length; i++) {
            if (!used[i]) {
                continue;
            }
            long key = keys[i];
            int slot = next.findSlot(key);
            next.used[slot] = true;
            next.keys[slot] = key;
            next.values[slot] = values[i];
            next.size++;
        }
        return next;
    }

    void clear() {
        Arrays.fill(used, false);
        Arrays.fill(values, null);
        size = 0;
        evictionCursor = 0L;
        trimCursor = 0;
    }

    private void evictOne() {
        evictOneForReuse();
    }

    private FlowCell evictOneForReuse() {
        if (size <= 0) {
            return null;
        }
        int start = mix64ToInt(evictionCursor++ * 0x9E3779B97F4A7C15L) & mask;
        int oldestIndex = -1;
        long oldest = Long.MAX_VALUE;
        for (int i = 0; i < SAMPLE_SIZE; i++) {
            int slot = (start + i * sampleStep) & mask;
            if (!used[slot]) {
                continue;
            }
            long lastEvent = values[slot].lastEventNanos;
            if (lastEvent < oldest) {
                oldest = lastEvent;
                oldestIndex = slot;
            }
        }
        if (oldestIndex >= 0) {
            FlowCell victim = values[oldestIndex];
            removeAt(oldestIndex);
            return victim;
        }
        int fallback = mix64ToInt(evictionCursor++ * 0x9E3779B97F4A7C15L) & mask;
        for (int i = 0; i <= mask; i++) {
            int slot = (fallback + i) & mask;
            if (used[slot]) {
                FlowCell victim = values[slot];
                removeAt(slot);
                return victim;
            }
        }
        return null;
    }

    private int findSlot(long key) {
        int index = mix64ToInt(key) & mask;
        while (used[index] && keys[index] != key) {
            index = (index + 1) & mask;
        }
        return index;
    }

    private static int mix64ToInt(long value) {
        value ^= value >>> 33;
        value *= 0xff51afd7ed558ccdL;
        value ^= value >>> 33;
        value *= 0xc4ceb9fe1a85ec53L;
        value ^= value >>> 33;
        return (int) value;
    }

    static final class FlowCell {
        final RollingBucketCounter flowCounter = new RollingBucketCounter(24, 250_000_000L);
        final RollingBucketCounter sourceCounter = new RollingBucketCounter(44, 250_000_000L);
        long nextAnalysisNanos = Long.MIN_VALUE;
        long lastEventNanos = Long.MIN_VALUE;

        FlowCell() {
        }

        void reset() {
            flowCounter.reset();
            sourceCounter.reset();
            nextAnalysisNanos = Long.MIN_VALUE;
            lastEventNanos = Long.MIN_VALUE;
        }

        void record(long now) {
            flowCounter.record(now, 1);
            lastEventNanos = now;
        }

        int burstCount(long now, long windowNanos) {
            return flowCounter.total(now, windowNanos);
        }

        int sourceSignals(long now, long windowNanos) {
            return sourceCounter.total(now, windowNanos);
        }

        void recordSource(long now) {
            sourceCounter.record(now, 1);
            lastEventNanos = now;
        }
    }
}
