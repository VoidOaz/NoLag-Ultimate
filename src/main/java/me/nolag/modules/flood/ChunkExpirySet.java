package me.nolag.modules.flood;

import java.util.Arrays;

/**
 * Chunk-keyed expiry set with bounded probing.
 *
 * <p>Every insert and lookup examines at most {@link #MAX_PROBE} slots, so the cost stays O(1)
 * no matter how full the table gets. There is no tombstone bookkeeping: an expired entry is
 * simply reused, and when the probe window holds no free or expired slot the entry with the
 * nearest expiry is replaced. Losing an early entry is acceptable because the set is a
 * best-effort correlation cache, not a persistent record.</p>
 *
 * <p>A chunk never stays protected longer than {@code maxLifetimeNanos} after its window is
 * refreshed again.</p>
 */
final class ChunkExpirySet {

    private static final int MIN_CAPACITY = 32;
    private static final int MAX_CAPACITY = 1 << 16;
    private static final int MAX_PROBE = 8;

    private final long[] keys;
    private final long[] firstSeenAt;
    private final long[] expiresAt;
    private final boolean[] used;
    private final int mask;
    private final long maxLifetimeNanos;
    private int populated;

    ChunkExpirySet(int requestedCapacity, long maxLifetimeNanos) {
        int capacity = MIN_CAPACITY;
        int target = Math.max(MIN_CAPACITY, Math.min(MAX_CAPACITY, requestedCapacity));
        while (capacity < target) {
            capacity <<= 1;
        }
        this.keys = new long[capacity];
        this.firstSeenAt = new long[capacity];
        this.expiresAt = new long[capacity];
        this.used = new boolean[capacity];
        this.mask = capacity - 1;
        this.maxLifetimeNanos = Math.max(1L, maxLifetimeNanos);
    }

    void put(long chunkKey, long nowNanos, long untilNanos) {
        if (untilNanos - nowNanos <= 0L) {
            return;
        }
        int start = mix64ToInt(chunkKey) & mask;
        int victim = start;
        long oldest = Long.MAX_VALUE;
        for (int probe = 0; probe < MAX_PROBE; probe++) {
            int slot = (start + probe) & mask;
            if (!used[slot]) {
                write(slot, chunkKey, nowNanos, untilNanos);
                return;
            }
            if (keys[slot] == chunkKey) {
                refresh(slot, nowNanos, untilNanos);
                return;
            }
            long remaining = expiresAt[slot] - nowNanos;
            if (remaining < oldest) {
                oldest = remaining;
                victim = slot;
            }
        }
        write(victim, chunkKey, nowNanos, untilNanos);
    }

    boolean contains(long chunkKey, long nowNanos) {
        int start = mix64ToInt(chunkKey) & mask;
        for (int probe = 0; probe < MAX_PROBE; probe++) {
            int slot = (start + probe) & mask;
            if (!used[slot]) {
                return false;
            }
            if (keys[slot] == chunkKey) {
                return expiresAt[slot] - nowNanos > 0L;
            }
        }
        return false;
    }

    int liveCount(long nowNanos) {
        if (populated == 0) {
            return 0;
        }
        int live = 0;
        boolean[] slots = used;
        for (int i = 0; i < slots.length; i++) {
            if (slots[i] && expiresAt[i] - nowNanos > 0L) {
                live++;
            }
        }
        return live;
    }

    void clear() {
        Arrays.fill(used, false);
        populated = 0;
    }

    private void refresh(int slot, long nowNanos, long untilNanos) {
        if (expiresAt[slot] - nowNanos <= 0L) {
            firstSeenAt[slot] = nowNanos;
            expiresAt[slot] = untilNanos;
            return;
        }
        long limit = firstSeenAt[slot] + maxLifetimeNanos;
        long merged = Math.max(expiresAt[slot], untilNanos);
        expiresAt[slot] = Math.min(merged, limit);
    }

    private void write(int slot, long chunkKey, long nowNanos, long untilNanos) {
        if (!used[slot]) {
            populated++;
        }
        used[slot] = true;
        keys[slot] = chunkKey;
        firstSeenAt[slot] = nowNanos;
        expiresAt[slot] = untilNanos;
    }

    private static int mix64ToInt(long value) {
        value ^= value >>> 33;
        value *= 0xff51afd7ed558ccdL;
        value ^= value >>> 33;
        value *= 0xc4ceb9fe1a85ec53L;
        value ^= value >>> 33;
        return (int) value;
    }
}
