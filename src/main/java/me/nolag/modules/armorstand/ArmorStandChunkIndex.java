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
import java.util.function.Supplier;

/**
 * Per-chunk Armor Stand counter.
 *
 * <p>All state is guarded by one lock. Before this rewrite the counter used synchronized methods,
 * a second init lock and two {@link java.util.concurrent.atomic.AtomicBoolean} flags, so a
 * concurrent {@code syncChunk} could mark a replaced (orphan) counter as initialized and report a
 * count of zero. That silently disabled the per-chunk limit. With a single lock the read, the
 * snapshot, the re-registration and the active-counter check are one atomic step.</p>
 */
public final class ArmorStandChunkIndex {

    /** Keeps insertion order so {@link #trimToSize} can evict the oldest chunk counters. */
    private final Map<ChunkKey, ChunkCounter> chunks = new LinkedHashMap<>();
    private final Map<UUID, ChunkKey> entityChunks = new LinkedHashMap<>();
    private final Object lock = new Object();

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
        // The snapshot is collected outside the lock: it reads live world state.
        Collection<UUID> initial = initialEntities == null ? null : initialEntities.get();
        synchronized (lock) {
            ChunkCounter existing = chunks.get(key);
            if (existing != null && existing.initialized) {
                return existing.entities.size();
            }
            ChunkCounter counter = counter(key);
            if (!counter.initialized) {
                if (initial != null) {
                    for (UUID entityId : initial) {
                        if (entityId != null) {
                            registerLocked(entityId, key);
                        }
                    }
                }
                counter.initialized = true;
            }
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

    /**
     * Replaces the tracked set of one chunk with the live entity ids and returns the verified
     * active size. The result never comes from a counter that has been replaced concurrently.
     */
    public int syncChunk(ChunkKey key, Collection<UUID> liveEntityIds) {
        if (key == null) {
            return 0;
        }
        Set<UUID> live = liveEntityIds == null || liveEntityIds.isEmpty()
                ? Set.of()
                : new HashSet<>(liveEntityIds);
        synchronized (lock) {
            ChunkCounter counter = counter(key);
            counter.entities.removeIf(trackedId -> {
                if (live.contains(trackedId)) {
                    return false;
                }
                entityChunks.remove(trackedId, key);
                return true;
            });
            for (UUID liveId : live) {
                if (liveId != null) {
                    registerLocked(liveId, key);
                }
            }
            counter.initialized = true;
            ChunkCounter active = chunks.get(key);
            return active == null ? 0 : active.entities.size();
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
            for (UUID entityId : removed.entities) {
                entityChunks.remove(entityId, key);
            }
            removed.entities.clear();
            return size;
        }
    }

    public int unloadWorld(UUID worldId) {
        if (worldId == null) {
            return 0;
        }
        synchronized (lock) {
            int removed = 0;
            Iterator<ChunkKey> iterator = chunks.keySet().iterator();
            while (iterator.hasNext()) {
                ChunkKey key = iterator.next();
                if (worldId.equals(key.worldId())) {
                    ChunkCounter counter = chunks.get(key);
                    if (counter != null) {
                        removed += counter.entities.size();
                        for (UUID entityId : counter.entities) {
                            entityChunks.remove(entityId, key);
                        }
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
        }
    }

    public int trackedChunkCount() {
        synchronized (lock) {
            return chunks.size();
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

    /**
     * Drops counters that hold no entities and then caps the map size by evicting the oldest
     * entries. Empty counters used to survive forever because the cleanup condition required the
     * counter to be uninitialized, which never happens after the first seed.
     */
    public int trimToSize(int maxChunks) {
        int removed = 0;
        synchronized (lock) {
            Iterator<Map.Entry<ChunkKey, ChunkCounter>> iterator = chunks.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<ChunkKey, ChunkCounter> entry = iterator.next();
                if (!entry.getValue().isEmpty()) {
                    continue;
                }
                iterator.remove();
                removed++;
            }
            int limit = Math.max(0, maxChunks);
            if (limit > 0 && chunks.size() > limit) {
                Iterator<Map.Entry<ChunkKey, ChunkCounter>> evict = chunks.entrySet().iterator();
                while (evict.hasNext() && chunks.size() > limit) {
                    Map.Entry<ChunkKey, ChunkCounter> entry = evict.next();
                    for (UUID entityId : entry.getValue().entities) {
                        entityChunks.remove(entityId, entry.getKey());
                    }
                    evict.remove();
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
        return counter(key).entities.add(entityId);
    }

    private void detachLocked(UUID entityId, ChunkKey key) {
        ChunkCounter old = chunks.get(key);
        if (old == null) {
            return;
        }
        old.entities.remove(entityId);
        if (old.entities.isEmpty()) {
            chunks.remove(key);
        }
    }

    private ChunkCounter counter(ChunkKey key) {
        ChunkCounter counter = chunks.get(key);
        if (counter == null) {
            counter = new ChunkCounter();
            chunks.put(key, counter);
        }
        return counter;
    }

    /**
     * Chunk coordinate key. The hash is computed once: the record used to recalculate it on every
     * map operation, and these keys are looked up on every Armor Stand event.
     */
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
