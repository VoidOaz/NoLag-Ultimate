package me.nolag.modules.world;

import java.util.TreeMap;

public final class WorldOperationGuard {

    private final TreeMap<Long, Integer> activeStarts = new TreeMap<>();
    private int activeOperations;
    private long protectionUntilNanos = Long.MIN_VALUE;

    public synchronized void beginOperation(long startNanos) {
        activeOperations++;
        activeStarts.merge(startNanos, 1, Integer::sum);
    }

    public synchronized void finishOperation(long startNanos, long nowNanos, long recoveryNanos) {
        if (!removeStart(startNanos)) {
            return;
        }
        activeOperations--;
        if (activeOperations == 0) {
            protectFor(nowNanos, recoveryNanos);
        }
    }

    public synchronized void cancelOperation(long startNanos) {
        if (removeStart(startNanos)) {
            activeOperations--;
        }
    }

    public synchronized int abandonOlderThan(long nowNanos, long maxAgeNanos) {
        int abandoned = 0;
        while (!activeStarts.isEmpty()) {
            long oldest = activeStarts.firstKey();
            if (nowNanos - oldest < maxAgeNanos) {
                break;
            }
            abandoned += activeStarts.remove(oldest);
        }
        activeOperations -= abandoned;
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
        return activeOperations > 0;
    }

    public synchronized boolean isOperationRunning(long nowNanos, long hardCapNanos) {
        return !activeStarts.isEmpty() && nowNanos - activeStarts.firstKey() < hardCapNanos;
    }

    public synchronized boolean isProtected(long nowNanos) {
        return isOperationRunning() || getRemainingProtectionNanos(nowNanos) > 0L;
    }

    public synchronized int getActiveOperationCount() {
        return activeOperations;
    }

    public synchronized long getOldestOperationStartNanos() {
        return activeStarts.isEmpty() ? 0L : activeStarts.firstKey();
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

    private boolean removeStart(long startNanos) {
        Integer count = activeStarts.remove(startNanos);
        if (count == null) {
            return false;
        }
        if (count > 1) {
            activeStarts.put(startNanos, count - 1);
        }
        return true;
    }
}
