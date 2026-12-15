package me.nolag.modules.armorstand;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArmorStandModuleTest {

    @Test
    void cancelsOnlyWhenTheLimitIsReached() {
        assertFalse(ArmorStandModule.shouldCancelPlacement(0, 10));
        assertFalse(ArmorStandModule.shouldCancelPlacement(9, 10));
        assertTrue(ArmorStandModule.shouldCancelPlacement(10, 10));
        assertTrue(ArmorStandModule.shouldCancelPlacement(11, 10));
    }

    @Test
    void disabledLimitNeverCancels() {
        assertFalse(ArmorStandModule.shouldCancelPlacement(1000, 0));
        assertFalse(ArmorStandModule.shouldCancelPlacement(1000, -1));
    }

    @Test
    void indexInitializesLazilyAndRetainsEmptyInitializedChunks() {
        ArmorStandChunkIndex index = new ArmorStandChunkIndex();
        UUID worldId = UUID.randomUUID();
        ArmorStandChunkIndex.ChunkKey key = new ArmorStandChunkIndex.ChunkKey(worldId, 3, -5);
        UUID standId = UUID.randomUUID();

        AtomicInteger scans = new AtomicInteger();
        int initialCount = index.initialize(key, () -> {
            scans.incrementAndGet();
            return List.of(standId);
        });
        assertEquals(1, initialCount);
        assertEquals(1, scans.get());
        assertEquals(0, index.emptyChunkCount());

        int secondCount = index.initialize(key, () -> {
            scans.incrementAndGet();
            return List.of();
        });
        assertEquals(1, secondCount);
        assertEquals(1, scans.get());

        assertTrue(index.unregister(standId));
        assertTrue(index.isInitialized(key));
        assertEquals(0, index.count(key));
        assertEquals(1, index.emptyChunkCount());

        index.unloadChunk(key);
        assertEquals(0, index.trackedChunkCount());
        assertEquals(0, index.emptyChunkCount());
    }

    @Test
    void indexTrimToSizeEvictsLruAndMaintainsEmptyCount() {
        ArmorStandChunkIndex index = new ArmorStandChunkIndex();
        UUID worldId = UUID.randomUUID();

        for (int i = 0; i < 80; i++) {
            ArmorStandChunkIndex.ChunkKey key = new ArmorStandChunkIndex.ChunkKey(worldId, i, 0);
            index.initialize(key, List::of);
        }
        assertEquals(80, index.trackedChunkCount());
        assertEquals(80, index.emptyChunkCount());

        int removed = index.trimToSize(10);
        assertEquals(70, removed);
        assertEquals(10, index.trackedChunkCount());
        assertEquals(10, index.emptyChunkCount());
    }

    @Test
    void indexRegisterReturnsTrueForIdempotentSameChunkRegistration() {
        ArmorStandChunkIndex index = new ArmorStandChunkIndex();
        UUID worldId = UUID.randomUUID();
        ArmorStandChunkIndex.ChunkKey key = new ArmorStandChunkIndex.ChunkKey(worldId, 1, 2);
        UUID standId = UUID.randomUUID();

        assertTrue(index.register(standId, key));
        assertTrue(index.register(standId, key));
        assertEquals(1, index.count(key));
        assertEquals(1, index.trackedEntityCount());
        assertEquals(0, index.emptyChunkCount());
        assertFalse(index.register(null, key));
        assertFalse(index.register(standId, null));
    }

    @Test
    void indexTrimToSizePreservesLoadedNonEmptyChunksAndExcludesEmptyFromNonEmptyKeys() {
        ArmorStandChunkIndex index = new ArmorStandChunkIndex();
        UUID worldId = UUID.randomUUID();

        ArmorStandChunkIndex.ChunkKey emptyKey = new ArmorStandChunkIndex.ChunkKey(worldId, 0, 0);
        ArmorStandChunkIndex.ChunkKey unloadedKey = new ArmorStandChunkIndex.ChunkKey(worldId, 1, 0);
        ArmorStandChunkIndex.ChunkKey loadedKey = new ArmorStandChunkIndex.ChunkKey(worldId, 2, 0);

        index.initialize(emptyKey, List::of);
        index.register(UUID.randomUUID(), unloadedKey);
        index.register(UUID.randomUUID(), loadedKey);

        List<ArmorStandChunkIndex.ChunkKey> nonEmpty = index.nonEmptyChunkKeys();
        assertEquals(2, nonEmpty.size());
        assertFalse(nonEmpty.contains(emptyKey));

        int removed = index.trimToSize(1, loadedKey::equals);
        assertEquals(2, removed);
        assertEquals(1, index.trackedChunkCount());
        assertEquals(1, index.count(loadedKey));
        assertEquals(0, index.count(unloadedKey));
    }

    @Test
    void refreshedExpiringTimestampsMoveToTailAndExpiredEntriesPruneCompletely() {
        Map<UUID, Long> timestamps = new LinkedHashMap<>(16, 0.75f, false);
        UUID refreshedId = UUID.randomUUID();
        UUID staleId = UUID.randomUUID();
        UUID freshId = UUID.randomUUID();

        ArmorStandModule.recordExpiringTimestamp(timestamps, refreshedId, 1_000L);
        ArmorStandModule.recordExpiringTimestamp(timestamps, staleId, 2_000L);
        ArmorStandModule.recordExpiringTimestamp(timestamps, refreshedId, 9_500L);
        ArmorStandModule.recordExpiringTimestamp(timestamps, freshId, 10_000L);

        assertEquals(List.of(staleId, refreshedId, freshId), List.copyOf(timestamps.keySet()));

        ArmorStandModule.pruneExpiredEntries(timestamps, 10_500L, 3_000L);

        assertFalse(timestamps.containsKey(staleId));
        assertTrue(timestamps.containsKey(refreshedId));
        assertTrue(timestamps.containsKey(freshId));
    }

    @Test
    void backgroundResyncRespectsServerHealthAndCooldown() {
        assertTrue(ArmorStandModule.isBackgroundResyncHealthy(20.0D, 12.0D));
        assertFalse(ArmorStandModule.isBackgroundResyncHealthy(16.0D, 12.0D));
        assertFalse(ArmorStandModule.isBackgroundResyncHealthy(20.0D, 50.0D));

        long cooldown = 30_000_000_000L;
        long now = 100_000_000_000L;
        assertFalse(ArmorStandModule.shouldStartBackgroundResync(false, true, now, 0L, cooldown, 20.0D, 10.0D));
        assertFalse(ArmorStandModule.shouldStartBackgroundResync(true, false, now, 0L, cooldown, 20.0D, 10.0D));
        assertFalse(ArmorStandModule.shouldStartBackgroundResync(true, true, now, now - 5_000_000_000L, cooldown, 20.0D, 10.0D));
        assertTrue(ArmorStandModule.shouldStartBackgroundResync(true, true, now, now - cooldown, cooldown, 20.0D, 10.0D));
    }
}
