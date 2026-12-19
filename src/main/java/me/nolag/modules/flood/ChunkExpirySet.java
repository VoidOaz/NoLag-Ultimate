package me.nolag.modules.flood;

import java.util.Arrays;

final class ChunkExpirySet {

    private static final int MIN_CAPACITY = 64;
    private static final int MAX_CAPACITY = 1 << 16;
    private static final int MAX_PROBE = 8;
    private static final int EVICTED_HISTORY_SLOTS = 128;
    private static final int EVICTED_STRIDE = 3;

    private final long[] keys;
    private final long[] firstSeenAt;
    private final long[] expiresAt;
    private final boolean[] used;
    private final int mask;
    private final int requestedCapacity;
    private final long maxLifetimeNanos;
    private final boolean trackEvictionHistory;
    private final long[] evictedHistory;

    private int populated;
    private int cachedLiveCount;
    private int sweepCursor;
    private long maxExpiresAt = Long.MIN_VALUE;

    ChunkExpirySet(int requestedCapacity, long maxLifetimeNanos) {
        this(requestedCapacity, maxLifetimeNanos, true);
    }

    ChunkExpirySet(int requestedCapacity, long maxLifetimeNanos, boolean trackEvictionHistory) {
        this.requestedCapacity = Math.max(1, requestedCapacity);
        long expanded = (long) this.requestedCapacity * 2L;
        int target = (int) Math.max(MIN_CAPACITY, Math.min(MAX_CAPACITY, expanded));
        int capacity = MIN_CAPACITY;
        while (capacity < target) {
            capacity <<= 1;
        }
        this.keys = new long[capacity];
        this.firstSeenAt = new long[capacity];
        this.expiresAt = new long[capacity];
        this.used = new boolean[capacity];
        this.mask = capacity - 1;
        this.maxLifetimeNanos = Math.max(1L, maxLifetimeNanos);
        this.trackEvictionHistory = trackEvictionHistory;
        if (trackEvictionHistory) {
            this.evictedHistory = new long[EVICTED_HISTORY_SLOTS * EVICTED_STRIDE];
            for (int i = 1; i < this.evictedHistory.length; i += EVICTED_STRIDE) {
                this.evictedHistory[i] = Long.MIN_VALUE;
            }
        } else {
            this.evictedHistory = null;
        }
    }

    int capacity() {
        return keys.length;
    }

    void put(long chunkKey, long nowNanos, long untilNanos) {
        if (untilNanos - nowNanos <= 0L) {
            return;
        }
        int start = mix64ToInt(chunkKey) & mask;
        int victim = start;
        int firstExpired = -1;
        long oldest = Long.MAX_VALUE;
        for (int probe = 0; probe < MAX_PROBE; probe++) {
            int slot = (start + probe) & mask;
            if (!used[slot]) {
                int targetSlot = firstExpired >= 0 ? firstExpired : slot;
                write(targetSlot, chunkKey, nowNanos, untilNanos);
                return;
            }
            if (keys[slot] == chunkKey) {
                refresh(slot, nowNanos, untilNanos);
                return;
            }
            long remaining = expiresAt[slot] - nowNanos;
            if (remaining <= 0L) {
                if (firstExpired < 0) {
                    firstExpired = slot;
                }
            } else if (remaining < oldest) {
                oldest = remaining;
                victim = slot;
            }
        }
        if (firstExpired >= 0) {
            write(firstExpired, chunkKey, nowNanos, untilNanos);
        } else {
            write(victim, chunkKey, nowNanos, untilNanos);
        }
    }

    boolean contains(long chunkKey, long nowNanos) {
        if (populated == 0 || (maxExpiresAt != Long.MIN_VALUE && nowNanos >= maxExpiresAt)) {
            return false;
        }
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

    int liveCountFast(long nowNanos) {
        if (populated == 0 || (maxExpiresAt != Long.MIN_VALUE && nowNanos >= maxExpiresAt)) {
            return 0;
        }
        return Math.max(0, Math.min(populated, cachedLiveCount));
    }

    int liveCount(long nowNanos) {
        if (populated == 0) {
            cachedLiveCount = 0;
            maxExpiresAt = Long.MIN_VALUE;
            return 0;
        }
        if (maxExpiresAt != Long.MIN_VALUE && nowNanos >= maxExpiresAt) {
            clear();
            return 0;
        }
        int live = 0;
        long highestExpiry = Long.MIN_VALUE;
        for (int i = 0; i < used.length; i++) {
            if (used[i] && expiresAt[i] - nowNanos > 0L) {
                live++;
                if (highestExpiry == Long.MIN_VALUE || expiresAt[i] > highestExpiry) {
                    highestExpiry = expiresAt[i];
                }
            }
        }
        cachedLiveCount = live;
        maxExpiresAt = live == 0 ? Long.MIN_VALUE : highestExpiry;
        return live;
    }

    void sweepExpiredStep(long nowNanos, int maxSlots) {
        if (populated == 0) {
            cachedLiveCount = 0;
            maxExpiresAt = Long.MIN_VALUE;
            return;
        }
        if (maxExpiresAt != Long.MIN_VALUE && nowNanos >= maxExpiresAt) {
            clear();
            return;
        }
        int budget = Math.max(1, Math.min(used.length, maxSlots));
        int scanned = 0;
        while (scanned < budget && populated > 0) {
            int slot = sweepCursor & mask;
            if (used[slot] && expiresAt[slot] - nowNanos <= 0L) {
                removeAt(slot);
                if (!used[slot]) {
                    sweepCursor = (sweepCursor + 1) & mask;
                }
            } else {
                sweepCursor = (sweepCursor + 1) & mask;
            }
            scanned++;
        }
        if (populated == 0) {
            cachedLiveCount = 0;
            maxExpiresAt = Long.MIN_VALUE;
        }
    }

    ChunkExpirySet reconfigure(int newRequestedCapacity, long newMaxLifetimeNanos, long nowNanos) {
        int normalizedCap = Math.max(1, newRequestedCapacity);
        long normalizedLifetime = Math.max(1L, newMaxLifetimeNanos);
        if (normalizedCap == requestedCapacity && normalizedLifetime == maxLifetimeNanos) {
            return this;
        }
        ChunkExpirySet next = new ChunkExpirySet(normalizedCap, normalizedLifetime, trackEvictionHistory);
        if (populated == 0 || (maxExpiresAt != Long.MIN_VALUE && nowNanos >= maxExpiresAt)) {
            return next;
        }
        for (int i = 0; i < used.length; i++) {
            if (used[i] && expiresAt[i] - nowNanos > 0L) {
                next.putMigrated(keys[i], firstSeenAt[i], expiresAt[i], nowNanos);
            }
        }
        return next;
    }

    void clear() {
        Arrays.fill(used, false);
        if (evictedHistory != null) {
            for (int i = 1; i < evictedHistory.length; i += EVICTED_STRIDE) {
                evictedHistory[i] = Long.MIN_VALUE;
            }
        }
        populated = 0;
        cachedLiveCount = 0;
        sweepCursor = 0;
        maxExpiresAt = Long.MIN_VALUE;
    }

    private void putMigrated(long chunkKey, long origFirstSeenAt, long origExpiresAt, long nowNanos) {
        long cappedUntil = Math.min(origExpiresAt, origFirstSeenAt + maxLifetimeNanos);
        if (cappedUntil - nowNanos <= 0L) {
            return;
        }
        int start = mix64ToInt(chunkKey) & mask;
        int victim = start;
        long oldest = Long.MAX_VALUE;
        for (int probe = 0; probe < MAX_PROBE; probe++) {
            int slot = (start + probe) & mask;
            if (!used[slot]) {
                used[slot] = true;
                keys[slot] = chunkKey;
                firstSeenAt[slot] = origFirstSeenAt;
                expiresAt[slot] = cappedUntil;
                populated++;
                cachedLiveCount++;
                updateMaxExpires(cappedUntil);
                return;
            }
            if (keys[slot] == chunkKey) {
                firstSeenAt[slot] = Math.min(firstSeenAt[slot], origFirstSeenAt);
                long merged = Math.max(expiresAt[slot], cappedUntil);
                long finalExpiry = Math.min(merged, firstSeenAt[slot] + maxLifetimeNanos);
                expiresAt[slot] = finalExpiry;
                updateMaxExpires(finalExpiry);
                return;
            }
            long remaining = expiresAt[slot] - nowNanos;
            if (remaining < oldest) {
                oldest = remaining;
                victim = slot;
            }
        }
        keys[victim] = chunkKey;
        firstSeenAt[victim] = origFirstSeenAt;
        expiresAt[victim] = cappedUntil;
        updateMaxExpires(cappedUntil);
    }

    private void refresh(int slot, long nowNanos, long untilNanos) {
        if (expiresAt[slot] - nowNanos <= 0L) {
            long baseFirstSeen = resolveFirstSeen(keys[slot], nowNanos);
            long cappedUntil = Math.min(untilNanos, baseFirstSeen + maxLifetimeNanos);
            if (cappedUntil - nowNanos <= 0L) {
                baseFirstSeen = nowNanos;
                cappedUntil = Math.min(untilNanos, nowNanos + maxLifetimeNanos);
            }
            if (cappedUntil - nowNanos <= 0L) {
                removeAt(slot);
                return;
            }
            firstSeenAt[slot] = baseFirstSeen;
            expiresAt[slot] = cappedUntil;
            cachedLiveCount = Math.min(populated, cachedLiveCount + 1);
            updateMaxExpires(cappedUntil);
            return;
        }
        long limit = firstSeenAt[slot] + maxLifetimeNanos;
        long merged = Math.max(expiresAt[slot], untilNanos);
        long finalExpiry = Math.min(merged, limit);
        expiresAt[slot] = finalExpiry;
        updateMaxExpires(finalExpiry);
    }

    private void write(int slot, long chunkKey, long nowNanos, long untilNanos) {
        boolean wasEmpty = !used[slot];
        boolean wasExpired = !wasEmpty && (expiresAt[slot] - nowNanos <= 0L);
        long baseFirstSeen = resolveFirstSeen(chunkKey, nowNanos);
        long cappedUntil = Math.min(untilNanos, baseFirstSeen + maxLifetimeNanos);
        if (cappedUntil - nowNanos <= 0L) {
            baseFirstSeen = nowNanos;
            cappedUntil = Math.min(untilNanos, nowNanos + maxLifetimeNanos);
        }
        if (cappedUntil - nowNanos <= 0L) {
            if (!wasEmpty && wasExpired) {
                removeAt(slot);
            }
            return;
        }
        if (!wasEmpty && !wasExpired && keys[slot] != chunkKey) {
            recordLiveEviction(keys[slot], firstSeenAt[slot], expiresAt[slot]);
        }
        if (wasEmpty) {
            populated++;
            cachedLiveCount++;
        } else if (wasExpired) {
            cachedLiveCount = Math.min(populated, cachedLiveCount + 1);
        }
        used[slot] = true;
        keys[slot] = chunkKey;
        firstSeenAt[slot] = baseFirstSeen;
        expiresAt[slot] = cappedUntil;
        updateMaxExpires(cappedUntil);
    }

    private void updateMaxExpires(long expiryNanos) {
        if (maxExpiresAt == Long.MIN_VALUE || expiryNanos > maxExpiresAt) {
            maxExpiresAt = expiryNanos;
        }
    }

    private void removeAt(int index) {
        if (!used[index]) {
            return;
        }
        int hole = index;
        int next = (hole + 1) & mask;
        while (used[next]) {
            int home = mix64ToInt(keys[next]) & mask;
            if (((next - home) & mask) >= ((next - hole) & mask)) {
                keys[hole] = keys[next];
                firstSeenAt[hole] = firstSeenAt[next];
                expiresAt[hole] = expiresAt[next];
                hole = next;
            }
            next = (next + 1) & mask;
        }
        used[hole] = false;
        populated--;
        if (cachedLiveCount > populated) {
            cachedLiveCount = populated;
        }
    }

    private void recordLiveEviction(long chunkKey, long firstSeen, long oldExpiresAt) {
        if (!trackEvictionHistory) {
            return;
        }
        int histMask = EVICTED_HISTORY_SLOTS - 1;
        int start = mix64ToInt(chunkKey) & histMask;
        int slot = start;
        for (int probe = 0; probe < 4; probe++) {
            int idx = (start + probe) & histMask;
            int base = idx * EVICTED_STRIDE;
            if (evictedHistory[base + 1] == Long.MIN_VALUE || evictedHistory[base] == chunkKey) {
                slot = idx;
                break;
            }
            if (evictedHistory[base + 2] < evictedHistory[slot * EVICTED_STRIDE + 2]) {
                slot = idx;
            }
        }
        int base = slot * EVICTED_STRIDE;
        evictedHistory[base] = chunkKey;
        evictedHistory[base + 1] = firstSeen;
        evictedHistory[base + 2] = oldExpiresAt;
    }

    private long resolveFirstSeen(long chunkKey, long nowNanos) {
        if (!trackEvictionHistory) {
            return nowNanos;
        }
        int histMask = EVICTED_HISTORY_SLOTS - 1;
        int start = mix64ToInt(chunkKey) & histMask;
        for (int probe = 0; probe < 4; probe++) {
            int idx = (start + probe) & histMask;
            int base = idx * EVICTED_STRIDE;
            long recordedFirstSeen = evictedHistory[base + 1];
            if (recordedFirstSeen == Long.MIN_VALUE) {
                return nowNanos;
            }
            if (evictedHistory[base] == chunkKey) {
                long oldExpiry = evictedHistory[base + 2];
                evictedHistory[base + 1] = Long.MIN_VALUE;
                if (oldExpiry - nowNanos > 0L) {
                    return Math.min(nowNanos, recordedFirstSeen);
                }
                return nowNanos;
            }
        }
        return nowNanos;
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
