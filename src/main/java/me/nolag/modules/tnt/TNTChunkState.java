package me.nolag.modules.tnt;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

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

    int count() {
        return entities.size() + overflow;
    }

    void addOverflow() {
        overflow++;
    }

    boolean decrementOverflow() {
        if (overflow > 0) {
            overflow--;
            return true;
        }
        return false;
    }

    void capOverflowTo(int maxOverflow) {
        int safeMax = Math.max(0, maxOverflow);
        if (overflow > safeMax) {
            overflow = safeMax;
        }
    }

    int overflow() {
        return overflow;
    }

    Set<UUID> entities() {
        return entities;
    }
}
