package me.nolag.modules.world;

import java.util.TreeMap;

/**
 * Counts in-flight world lifecycle operations and the recovery protection window that follows
 * them.
 *
 * <p>Every operation registers its start timestamp, so a stuck ticket cannot keep the guard
 * "busy" forever: {@link #abandonOlderThan(long, long)} drops operations older than a hard cap.
 * Without that sweep a leaked ticket leaves {@code activeOperations > 0} and every adaptive
 * feature that reads {@link #isProtected(long)} stays switched off for the rest of the uptime.</p>
 *
 * <p>All methods are synchronized; callers may be region threads (Folia) or the global thread.</p>
 */
public final class WorldOperationGuard {

    private final TreeMap<Long, Integer> activeStarts = new TreeMap<>();
    private int activeOperations;
    private long protectionUntilNanos = Long.MIN_VALUE;
    private boolean hasProtectionDeadline;

    public synchronized void beginOperation(long startNanos) {
        activeOperations++;
        activeStarts.merge(startNanos, 1, Integer::sum);
    }

    public synchronized void finishOperation(long startNanos, long nowNanos, long recoveryNanos) {
        if (!removeStart(startNanos) || activeOperations <= 0) {
            return;
        }
        activeOperations--;
        if (activeOperations == 0) {
            protectFor(nowNanos, recoveryNanos);
        }
    }

    public synchronized void cancelOperation(long startNanos) {
        if (!removeStart(startNanos) || activeOperations <= 0) {
            return;
        }
        activeOperations--;
    }

    /**
     * Drops operations that are older than {@code maxAgeNanos}. Returns the number of dropped
     * operations; callers should log and close the matching tickets.
     */
    public synchronized int abandonOlderThan(long nowNanos, long maxAgeNanos) {
        int abandoned = 0;
        while (!activeStarts.isEmpty()) {
            long oldest = activeStarts.firstKey();
            if (nowNanos - oldest < maxAgeNanos) {
                break;
            }
            Integer count = activeStarts.remove(oldest);
            if (count == null) {
                break;
            }
            abandoned += count;
        }
        if (abandoned > 0) {
            activeOperations = Math.max(0, activeOperations - abandoned);
        }
        return abandoned;
    }

    public synchronized void reset() {
        activeStarts.clear();
        activeOperations = 0;
        protectionUntilNanos = Long.MIN_VALUE;
        hasProtectionDeadline = false;
    }

    public synchronized void protectFor(long nowNanos, long durationNanos) {
        if (durationNanos <= 0L) {
            return;
        }
        long requestedUntil = nowNanos + durationNanos;
        if (!hasProtectionDeadline || requestedUntil - protectionUntilNanos > 0L) {
            protectionUntilNanos = requestedUntil;
            hasProtectionDeadline = true;
        }
    }

    public synchronized boolean isOperationRunning() {
        return activeOperations > 0;
    }

    /**
     * Age-bounded variant: an operation older than {@code hardCapNanos} is treated as abandoned
     * and no longer counts as running.
     */
    public synchronized boolean isOperationRunning(long nowNanos, long hardCapNanos) {
        if (activeOperations <= 0) {
            return false;
        }
        if (activeStarts.isEmpty()) {
            return true;
        }
        return nowNanos - activeStarts.firstKey() < hardCapNanos;
    }

    public synchronized boolean isProtected(long nowNanos) {
        return isOperationRunning() || getRemainingProtectionNanos(nowNanos) > 0L;
    }

    public synchronized int getActiveOperationCount() {
        return activeOperations;
    }

    /** Oldest registration timestamp, or {@code 0} when no operation is running. */
    public synchronized long getOldestOperationStartNanos() {
        return activeStarts.isEmpty() ? 0L : activeStarts.firstKey();
    }

    public synchronized long getRemainingProtectionNanos(long nowNanos) {
        if (!hasProtectionDeadline) {
            return 0L;
        }
        long remaining = protectionUntilNanos - nowNanos;
        if (remaining <= 0L) {
            hasProtectionDeadline = false;
            protectionUntilNanos = Long.MIN_VALUE;
            return 0L;
        }
        return remaining;
    }

    private boolean removeStart(long startNanos) {
        Integer count = activeStarts.get(startNanos);
        if (count == null) {
            return false;
        }
        if (count <= 1) {
            activeStarts.remove(startNanos);
        } else {
            activeStarts.put(startNanos, count - 1);
        }
        return true;
    }
}
