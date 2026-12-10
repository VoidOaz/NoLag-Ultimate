package me.nolag.modules.tnt;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Per-chunk explosive bookkeeping. Callers hold {@code TNTProtectionModule.trackingLock}, so the
 * entity set is exposed as a live view and is not copied.
 */
final class TNTChunkState {
    private final Set<UUID> entities = new HashSet<>();
    private int overflow;

    void register(UUID entityId) {
        if (entityId != null) {
            entities.add(entityId);
        }
    }

    void unregister(UUID entityId) {
        if (entityId != null) {
            entities.remove(entityId);
        }
    }

    /**
     * Counts tracked entities plus entities that could not be tracked because the global entity cap
     * was reached. The overflow part keeps the per-chunk limit enforced without a UUID entry.
     */
    int count() {
        return entities.size() + overflow;
    }

    void addOverflow() {
        overflow++;
    }

    /** Live view; the caller must hold the module tracking lock. */
    Set<UUID> entities() {
        return entities;
    }
}
