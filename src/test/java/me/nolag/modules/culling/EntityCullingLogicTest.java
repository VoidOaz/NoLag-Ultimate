package me.nolag.modules.culling;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EntityCullingLogicTest {

    @Test
    void shouldHideRespectsSafetyDistanceAndFovHysteresis() {
        double maxDistSq = 48.0D * 48.0D;
        double safetySq = 8.0D * 8.0D;
        double hideDot = EntityCullingModule.hideFovThreshold(0.15D);
        double showDot = EntityCullingModule.showFovThreshold(0.15D);

        assertFalse(EntityCullingModule.shouldHide(0.0D, 0.0D, -5.0D, 0.0D, 0.0D, 1.0D,
                maxDistSq, safetySq, hideDot));
        assertTrue(EntityCullingModule.shouldHide(0.0D, 0.0D, -20.0D, 0.0D, 0.0D, 1.0D,
                maxDistSq, safetySq, hideDot));
        assertFalse(EntityCullingModule.shouldHide(0.0D, 0.0D, 20.0D, 0.0D, 0.0D, 1.0D,
                maxDistSq, safetySq, showDot));
        assertTrue(showDot > hideDot);
    }

    @Test
    void cooldownElapsedHandlesSentinelAndWrapAroundSafely() {
        assertTrue(EntityCullingModule.isCooldownElapsed(Long.MIN_VALUE, 100L, 500L));
        assertFalse(EntityCullingModule.isCooldownElapsed(1_000L, 1_400L, 500L));
        assertTrue(EntityCullingModule.isCooldownElapsed(1_000L, 1_500L, 500L));
    }

    @Test
    void nextRestoreOffsetTracksOnlyRetainedEntriesWithoutSkipping() {
        assertEquals(0, EntityCullingModule.nextRestoreOffset(0, 0, 0));
        assertEquals(2, EntityCullingModule.nextRestoreOffset(0, 2, 5));
        assertEquals(1, EntityCullingModule.nextRestoreOffset(4, 2, 5));
        assertEquals(0, EntityCullingModule.nextRestoreOffset(3, 0, 3));
    }

    @Test
    void resolveNextRestoreOffsetHandlesWrapAroundWithoutSkippingUninspectedEntries() {
        assertEquals(2, EntityCullingModule.resolveNextRestoreOffset(4, 2, 2, true, 5));
        assertEquals(0, EntityCullingModule.resolveNextRestoreOffset(4, 2, 0, true, 5));
        assertEquals(4, EntityCullingModule.resolveNextRestoreOffset(2, 2, 0, false, 5));
        assertEquals(0, EntityCullingModule.resolveNextRestoreOffset(4, 1, 0, false, 5));
        assertEquals(0, EntityCullingModule.resolveNextRestoreOffset(3, 1, 1, true, 0));
    }

    @Test
    void pendingShowPrunesExpiredWatchersAndOfflinePlayers() {
        UUID entityExpired = UUID.randomUUID();
        UUID entityOffline = UUID.randomUUID();
        UUID entityFresh = UUID.randomUUID();
        UUID onlinePlayer = UUID.randomUUID();
        UUID offlinePlayer = UUID.randomUUID();

        Map<UUID, Map<UUID, Long>> pending = new ConcurrentHashMap<>();
        long now = 500_000_000_000L;
        long ttl = 120_000_000_000L;

        pending.computeIfAbsent(entityExpired, ignored -> new ConcurrentHashMap<>()).put(onlinePlayer, now - ttl - 1L);
        pending.computeIfAbsent(entityOffline, ignored -> new ConcurrentHashMap<>()).put(offlinePlayer, now);
        pending.computeIfAbsent(entityFresh, ignored -> new ConcurrentHashMap<>()).put(onlinePlayer, now - 10_000_000_000L);

        int removed = EntityCullingModule.prunePendingShowEntries(pending, now, ttl, onlinePlayer::equals);
        assertEquals(2, removed);
        assertFalse(pending.containsKey(entityExpired));
        assertFalse(pending.containsKey(entityOffline));
        assertTrue(pending.containsKey(entityFresh));
    }
}
