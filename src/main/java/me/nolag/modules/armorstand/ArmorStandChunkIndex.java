package me.nolag.modules.armorstand;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;

public final class ArmorStandChunkIndex {

    private final Map<ChunkKey, ChunkCounter> chunks = new LinkedHashMap<>(64, 0.75f, true);
    private final Map<UUID, ChunkKey> entityChunks = new LinkedHashMap<>();
    private final Object lock = new Object();
    private int emptyChunkCount;

    public int count(ChunkKey key) {
        if (key == null) {
            return 0;
        }
        synchronized (lock) {
            ChunkCounter counter = chunks.get(key);
            return counter == null ? 0 : counter.entities.size();
        }
    }

    public int initialize(ChunkKey key, Supplier<Collection<UUID>> initialEntities) {
        if (key == null) {
            return 0;
        }
        synchronized (lock) {
            ChunkCounter existing = chunks.get(key);
            if (existing != null && existing.initialized) {
                return existing.entities.size();
            }
            Collection<UUID> initial = initialEntities == null ? null : initialEntities.get();
            ChunkCounter counter = counterLocked(key);
            if (initial != null) {
                for (UUID entityId : initial) {
                    if (entityId != null) {
                        registerLocked(entityId, key);
                    }
                }
            }
            counter.initialized = true;
            return counter.entities.size();
        }
    }

    public boolean isInitialized(ChunkKey key) {
        if (key == null) {
            return false;
        }
        synchronized (lock) {
            ChunkCounter counter = chunks.get(key);
            return counter != null && counter.initialized;
        }
    }

    public int syncChunk(ChunkKey key, Collection<UUID> liveEntityIds) {
        if (key == null) {
            return 0;
        }
        Set<UUID> live = liveEntityIds == null || liveEntityIds.isEmpty()
                ? Set.of()
                : new HashSet<>(liveEntityIds);
        synchronized (lock) {
            ChunkCounter counter = counterLocked(key);
            boolean wasEmptyBeforeRemove = counter.entities.isEmpty();
            counter.entities.removeIf(trackedId -> {
                if (live.contains(trackedId)) {
                    return false;
                }
                entityChunks.remove(trackedId, key);
                return true;
            });
            if (!wasEmptyBeforeRemove && counter.entities.isEmpty()) {
                emptyChunkCount++;
            }
            for (UUID liveId : live) {
                if (liveId != null) {
                    registerLocked(liveId, key);
                }
            }
            counter.initialized = true;
            return counter.entities.size();
        }
    }

    public boolean register(UUID entityId, ChunkKey key) {
        if (entityId == null || key == null) {
            return false;
        }
        synchronized (lock) {
            return registerLocked(entityId, key);
        }
    }

    public boolean unregister(UUID entityId) {
        if (entityId == null) {
            return false;
        }
        synchronized (lock) {
            ChunkKey key = entityChunks.remove(entityId);
            if (key == null) {
                return false;
            }
            detachLocked(entityId, key);
            return true;
        }
    }

    public int unloadChunk(ChunkKey key) {
        if (key == null) {
            return 0;
        }
        synchronized (lock) {
            ChunkCounter removed = chunks.remove(key);
            if (removed == null) {
                return 0;
            }
            int size = removed.entities.size();
            if (size == 0) {
                emptyChunkCount = Math.max(0, emptyChunkCount - 1);
            } else {
                for (UUID entityId : removed.entities) {
                    entityChunks.remove(entityId, key);
                }
                removed.entities.clear();
            }
            return size;
        }
    }

    public int unloadWorld(UUID worldId) {
        if (worldId == null) {
            return 0;
        }
        synchronized (lock) {
            int removed = 0;
            Iterator<Map.Entry<ChunkKey, ChunkCounter>> iterator = chunks.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<ChunkKey, ChunkCounter> entry = iterator.next();
                ChunkKey key = entry.getKey();
                if (worldId.equals(key.worldId())) {
                    ChunkCounter counter = entry.getValue();
                    int count = counter.entities.size();
                    if (count == 0) {
                        emptyChunkCount = Math.max(0, emptyChunkCount - 1);
                    } else {
                        removed += count;
                        for (UUID entityId : counter.entities) {
                            entityChunks.remove(entityId, key);
                        }
                        counter.entities.clear();
                    }
                    iterator.remove();
                }
            }
            return removed;
        }
    }

    public void clear() {
        synchronized (lock) {
            chunks.clear();
            entityChunks.clear();
            emptyChunkCount = 0;
        }
    }

    public int trackedChunkCount() {
        synchronized (lock) {
            return chunks.size();
        }
    }

    public int emptyChunkCount() {
        synchronized (lock) {
            return emptyChunkCount;
        }
    }

    public int trackedEntityCount() {
        synchronized (lock) {
            return entityChunks.size();
        }
    }

    public List<ChunkKey> chunkKeys() {
        synchronized (lock) {
            return new ArrayList<>(chunks.keySet());
        }
    }

    public List<ChunkKey> nonEmptyChunkKeys() {
        synchronized (lock) {
            List<ChunkKey> result = new ArrayList<>();
            for (Map.Entry<ChunkKey, ChunkCounter> entry : chunks.entrySet()) {
                if (!entry.getValue().isEmpty()) {
                    result.add(entry.getKey());
                }
            }
            return result;
        }
    }

    public int trimToSize(int maxChunks) {
        return trimToSize(maxChunks, null);
    }

    public int trimToSize(int maxChunks, Predicate<ChunkKey> loadedCheck) {
        int limit = Math.max(0, maxChunks);
        int maxEmptyAllowed = limit == 0 ? 0 : Math.min(limit, Math.max(64, limit / 4));
        int removed = 0;
        synchronized (lock) {
            if (chunks.size() <= limit && emptyChunkCount <= maxEmptyAllowed) {
                return 0;
            }
            if (emptyChunkCount > maxEmptyAllowed || (limit > 0 && chunks.size() > limit && emptyChunkCount > 0)) {
                int targetEmpty = (limit > 0 && chunks.size() > limit)
                        ? Math.max(0, emptyChunkCount - (chunks.size() - limit))
                        : maxEmptyAllowed;
                int emptyCap = Math.min(maxEmptyAllowed, targetEmpty);
                Iterator<Map.Entry<ChunkKey, ChunkCounter>> emptyIterator = chunks.entrySet().iterator();
                while (emptyIterator.hasNext() && emptyChunkCount > emptyCap) {
                    Map.Entry<ChunkKey, ChunkCounter> entry = emptyIterator.next();
                    if (entry.getValue().isEmpty()) {
                        emptyIterator.remove();
                        emptyChunkCount = Math.max(0, emptyChunkCount - 1);
                        removed++;
                    }
                }
            }
            if (chunks.size() > limit) {
                Iterator<Map.Entry<ChunkKey, ChunkCounter>> lruIterator = chunks.entrySet().iterator();
                while (lruIterator.hasNext() && chunks.size() > limit) {
                    Map.Entry<ChunkKey, ChunkCounter> entry = lruIterator.next();
                    ChunkCounter counter = entry.getValue();
                    if (counter.isEmpty()) {
                        emptyChunkCount = Math.max(0, emptyChunkCount - 1);
                        lruIterator.remove();
                        removed++;
                        continue;
                    }
                    if (loadedCheck == null || loadedCheck.test(entry.getKey())) {
                        continue;
                    }
                    for (UUID entityId : counter.entities) {
                        entityChunks.remove(entityId, entry.getKey());
                    }
                    counter.entities.clear();
                    lruIterator.remove();
                    removed++;
                }
            }
        }
        return removed;
    }

    private boolean registerLocked(UUID entityId, ChunkKey key) {
        ChunkKey previous = entityChunks.put(entityId, key);
        if (previous != null && !previous.equals(key)) {
            detachLocked(entityId, previous);
        }
        ChunkCounter target = counterLocked(key);
        boolean wasEmpty = target.entities.isEmpty();
        boolean added = target.entities.add(entityId);
        if (added && wasEmpty) {
            emptyChunkCount = Math.max(0, emptyChunkCount - 1);
        }
        return true;
    }

    private void detachLocked(UUID entityId, ChunkKey key) {
        ChunkCounter old = chunks.get(key);
        if (old == null) {
            return;
        }
        boolean removed = old.entities.remove(entityId);
        if (removed && old.entities.isEmpty()) {
            if (old.initialized) {
                emptyChunkCount++;
            } else {
                chunks.remove(key);
            }
        }
    }

    private ChunkCounter counterLocked(ChunkKey key) {
        ChunkCounter existing = chunks.get(key);
        if (existing != null) {
            return existing;
        }
        ChunkCounter created = new ChunkCounter();
        chunks.put(key, created);
        emptyChunkCount++;
        return created;
    }

    public static final class ChunkKey {
        private final UUID worldId;
        private final int x;
        private final int z;
        private final int hash;

        public ChunkKey(UUID worldId, int x, int z) {
            if (worldId == null) {
                throw new IllegalArgumentException("worldId cannot be null");
            }
            this.worldId = worldId;
            this.x = x;
            this.z = z;
            this.hash = 31 * (31 * worldId.hashCode() + x) + z;
        }

        public UUID worldId() {
            return worldId;
        }

        public int x() {
            return x;
        }

        public int z() {
            return z;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof ChunkKey key)) {
                return false;
            }
            return x == key.x && z == key.z && worldId.equals(key.worldId);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public String toString() {
            return x + "," + z + "@" + worldId;
        }
    }

    private static final class ChunkCounter {
        private final Set<UUID> entities = new HashSet<>(4);
        private boolean initialized;

        private boolean isEmpty() {
            return entities.isEmpty();
        }
    }
}
