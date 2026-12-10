package me.nolag.modules.flood;

import java.util.Arrays;

/**
 * Open-addressing table of per-chunk flow cells.
 *
 * <p>The table keeps its load factor at or below 50% so a probe stays short even when the
 * configured entry limit is used fully. Eviction samples a few slots instead of scanning the
 * whole table, which keeps inserts O(1) while the table is full.</p>
 */
final class FluidFlowCellTable {

    private static final int MIN_CAPACITY = 64;
    private static final int MAX_CAPACITY = 1 << 20;
    private static final int SAMPLE_SIZE = 8;
    private static final int SAMPLE_STEP = 131;

    final long[] keys;
    final FlowCell[] values;
    final boolean[] used;
    final int mask;
    private final int maxLoad;
    private long evictionCursor;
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
    }

    FlowCell getOrCreate(long key, int maxEntries) {
        int slot = findSlot(key);
        if (used[slot]) {
            return values[slot];
        }
        int limit = Math.max(1, Math.min(Math.max(1, maxEntries), maxLoad));
        if (size >= limit) {
            evictOne();
            slot = findSlot(key);
            if (used[slot]) {
                return values[slot];
            }
        }
        FlowCell cell = new FlowCell();
        used[slot] = true;
        keys[slot] = key;
        values[slot] = cell;
        size++;
        return cell;
    }

    void trimTo(int maxEntries) {
        int limit = Math.max(1, Math.min(Math.max(1, maxEntries), maxLoad));
        int budget = 64;
        while (size > limit && budget-- > 0) {
            evictOne();
        }
    }

    void removeAt(int index) {
        if (!used[index]) return;
        used[index] = false;
        values[index] = null;
        size--;
        int next = (index + 1) & mask;
        while (used[next]) {
            long key = keys[next];
            FlowCell value = values[next];
            used[next] = false;
            values[next] = null;
            size--;
            int destination = findSlot(key);
            used[destination] = true;
            keys[destination] = key;
            values[destination] = value;
            size++;
            next = (next + 1) & mask;
        }
    }

    void trimExpired(long now, long ttlNanos) {
        int i = 0;
        while (i < values.length) {
            if (!used[i]) {
                i++;
                continue;
            }
            FlowCell cell = values[i];
            if (cell == null || cell.lastEventNanos == Long.MIN_VALUE || now - cell.lastEventNanos > ttlNanos) {
                removeAt(i);
                if (!used[i]) {
                    i++;
                }
            } else {
                i++;
            }
        }
    }

    void clear() {
        Arrays.fill(used, false);
        Arrays.fill(values, null);
        size = 0;
        evictionCursor = 0L;
    }

    private void evictOne() {
        if (size <= 0) {
            return;
        }
        // The cursor moves on every call: seeding from size kept the sample window frozen at
        // steady state, so only the same few slots were ever evicted.
        int start = mix64ToInt(evictionCursor++ * 0x9E3779B97F4A7C15L) & mask;
        int oldestIndex = -1;
        long oldest = Long.MAX_VALUE;
        for (int i = 0; i < SAMPLE_SIZE; i++) {
            int slot = (start + i * SAMPLE_STEP) & mask;
            if (!used[slot] || values[slot] == null) {
                continue;
            }
            long lastEvent = values[slot].lastEventNanos;
            if (lastEvent < oldest) {
                oldest = lastEvent;
                oldestIndex = slot;
            }
        }
        if (oldestIndex >= 0) {
            removeAt(oldestIndex);
            return;
        }
        int fallback = mix64ToInt(evictionCursor++ * 0x9E3779B97F4A7C15L) & mask;
        for (int i = 0; i <= mask; i++) {
            int slot = (fallback + i) & mask;
            if (used[slot]) {
                removeAt(slot);
                return;
            }
        }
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
        final RollingBucketCounter flowCounter = new RollingBucketCounter(20, 250_000_000L);
        final RollingBucketCounter sourceCounter = new RollingBucketCounter(40, 250_000_000L);
        long nextAnalysisNanos = Long.MIN_VALUE;
        long lastEventNanos = Long.MIN_VALUE;

        FlowCell() {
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
