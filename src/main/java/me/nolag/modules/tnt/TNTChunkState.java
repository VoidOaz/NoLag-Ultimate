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

    Set<UUID> entities() {
        return entities;
    }
}
