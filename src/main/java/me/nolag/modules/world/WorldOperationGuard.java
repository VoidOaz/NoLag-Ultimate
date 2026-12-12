package me.nolag.modules.world;

import java.util.TreeMap;

public final class WorldOperationGuard {

    private static final long DEFAULT_HARD_CAP_NANOS = 120_000_000_000L;

    private final TreeMap<Long, Integer> activeStarts = new TreeMap<>();
    private int activeOperations;
    private long protectionUntilNanos = Long.MIN_VALUE;

    public synchronized void beginOperation(long startNanos) {
        activeStarts.merge(startNanos, 1, Integer::sum);
        syncActiveOperationCount();
    }

    public synchronized void finishOperation(long startNanos, long nowNanos, long recoveryNanos) {
        if (!removeStart(startNanos)) {
            return;
        }
        syncActiveOperationCount();
        if (activeOperations == 0) {
            protectFor(nowNanos, recoveryNanos);
        }
    }

    public synchronized void cancelOperation(long startNanos) {
        if (removeStart(startNanos)) {
            syncActiveOperationCount();
        }
    }

    public synchronized int abandonOlderThan(long nowNanos, long maxAgeNanos) {
        return abandonOlderThan(nowNanos, maxAgeNanos, 0L);
    }

    public synchronized int abandonOlderThan(long nowNanos, long maxAgeNanos, long recoveryNanos) {
        int abandoned = 0;
        while (!activeStarts.isEmpty()) {
            long oldest = activeStarts.firstKey();
            if (nowNanos - oldest < maxAgeNanos) {
                break;
            }
            Integer removedCount = activeStarts.remove(oldest);
            if (removedCount != null && removedCount > 0) {
                abandoned += removedCount;
            }
        }
        syncActiveOperationCount();
        if (abandoned > 0 && activeOperations == 0 && recoveryNanos > 0L) {
            protectFor(nowNanos, recoveryNanos);
        }
        return abandoned;
    }

    public synchronized void reset() {
        activeStarts.clear();
        activeOperations = 0;
        protectionUntilNanos = Long.MIN_VALUE;
    }

    public synchronized void protectFor(long nowNanos, long durationNanos) {
        if (durationNanos <= 0L) {
            return;
        }
        long requestedUntil = nowNanos + durationNanos;
        if (requestedUntil == Long.MIN_VALUE) {
            requestedUntil = Long.MIN_VALUE + 1L;
        }
        if (protectionUntilNanos == Long.MIN_VALUE || requestedUntil - protectionUntilNanos > 0L) {
            protectionUntilNanos = requestedUntil;
        }
    }

    public synchronized boolean isOperationRunning() {
        return activeOperations > 0 && !activeStarts.isEmpty();
    }

    public synchronized boolean isOperationRunning(long nowNanos, long hardCapNanos) {
        return !activeStarts.isEmpty() && nowNanos - activeStarts.firstKey() < hardCapNanos;
    }

    public synchronized boolean isProtected(long nowNanos) {
        return isProtected(nowNanos, DEFAULT_HARD_CAP_NANOS);
    }

    public synchronized boolean isProtected(long nowNanos, long hardCapNanos) {
        return isOperationRunning(nowNanos, hardCapNanos) || getRemainingProtectionNanos(nowNanos) > 0L;
    }

    public synchronized int getActiveOperationCount() {
        return activeOperations;
    }

    public synchronized long getOldestOperationStartNanos() {
        return activeStarts.isEmpty() ? Long.MIN_VALUE : activeStarts.firstKey();
    }

    public synchronized long getRemainingProtectionNanos(long nowNanos) {
        if (protectionUntilNanos == Long.MIN_VALUE) {
            return 0L;
        }
        long remaining = protectionUntilNanos - nowNanos;
        if (remaining <= 0L) {
            protectionUntilNanos = Long.MIN_VALUE;
            return 0L;
        }
        return remaining;
    }

    private void syncActiveOperationCount() {
        int total = 0;
        for (Integer count : activeStarts.values()) {
            if (count != null && count > 0) {
                total += count;
            }
        }
        activeOperations = total;
    }

    private boolean removeStart(long startNanos) {
        Integer count = activeStarts.remove(startNanos);
        if (count == null || count <= 0) {
            return false;
        }
        if (count > 1) {
            activeStarts.put(startNanos, count - 1);
        }
        return true;
    }
}
