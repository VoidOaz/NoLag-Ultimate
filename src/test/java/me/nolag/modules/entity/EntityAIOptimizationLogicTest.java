package me.nolag.modules.entity;

import org.bukkit.Location;
import org.bukkit.entity.LivingEntity;
import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EntityAIOptimizationLogicTest {

    private static LivingEntity dummyLivingEntity(UUID id) {
        return (LivingEntity) Proxy.newProxyInstance(
                LivingEntity.class.getClassLoader(),
                new Class<?>[]{LivingEntity.class},
                (proxy, method, args) -> {
                    if ("getUniqueId".equals(method.getName())) {
                        return id;
                    }
                    Class<?> returnType = method.getReturnType();
                    if (returnType == boolean.class) {
                        return false;
                    }
                    if (returnType == int.class) {
                        return 0;
                    }
                    return null;
                }
        );
    }

    @Test
    void throttleHysteresisEngagesAndReleasesCleanly() {
        assertFalse(EntityAIOptimizationModule.shouldThrottle(20.0D, 20.0D, 55.0D, false));
        assertTrue(EntityAIOptimizationModule.shouldThrottle(17.5D, 20.0D, 55.0D, false));
        assertTrue(EntityAIOptimizationModule.shouldThrottle(19.5D, 55.0D, 55.0D, false));

        assertTrue(EntityAIOptimizationModule.shouldThrottle(18.5D, 25.0D, 55.0D, true));
        assertTrue(EntityAIOptimizationModule.shouldThrottle(19.5D, 51.0D, 55.0D, true));
        assertFalse(EntityAIOptimizationModule.shouldThrottle(19.5D, 45.0D, 55.0D, true));

        assertTrue(EntityAIOptimizationModule.shouldRestoreOnly(20.0D, 20.0D, 55.0D));
        assertFalse(EntityAIOptimizationModule.shouldRestoreOnly(17.0D, 20.0D, 55.0D, false));
    }

    @Test
    void activationRangeRespectsBoundaryAndInvalidCoordinates() {
        List<Location> players = List.of(new Location(null, 100.0D, 64.0D, -50.0D));
        double rangeSq = 48.0D * 48.0D;

        assertTrue(EntityAIOptimizationModule.isWithinActivationRange(148.0D, 64.0D, -50.0D, players, rangeSq));
        assertFalse(EntityAIOptimizationModule.isWithinActivationRange(149.0D, 64.0D, -50.0D, players, rangeSq));
        assertFalse(EntityAIOptimizationModule.isWithinActivationRange(Double.NaN, 64.0D, -50.0D, players, rangeSq));
    }

    @Test
    void crashRecoveryUuidsRoundTripAndIgnoreMalformedLines() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        String serialized = EntityAIOptimizationModule.formatRecoveryUuids(List.of(first, second));
        Set<UUID> parsed = EntityAIOptimizationModule.parseRecoveryUuids(
                serialized + "\ninvalid-uuid\n   \n");

        assertEquals(Set.of(first, second), parsed);
    }

    @Test
    void purgeClearedWeakEntriesRemovesNullAndClearedReferences() {
        Map<UUID, WeakReference<LivingEntity>> tracked = new ConcurrentHashMap<>();
        UUID clearedId = UUID.randomUUID();
        tracked.put(clearedId, new WeakReference<>(null));

        int removed = EntityAIOptimizationModule.purgeClearedWeakEntries(tracked, false);
        assertEquals(1, removed);
        assertTrue(tracked.isEmpty());
    }

    @Test
    void restoreDisabledMapRetainsClearedAndFailedEntriesForCrashRecovery() {
        Map<UUID, WeakReference<LivingEntity>> tracked = new ConcurrentHashMap<>();
        UUID clearedId = UUID.randomUUID();
        UUID failedId = UUID.randomUUID();
        UUID restoredId = UUID.randomUUID();

        LivingEntity failedEntity = dummyLivingEntity(failedId);
        LivingEntity restoredEntity = dummyLivingEntity(restoredId);
        tracked.put(clearedId, new WeakReference<>(null));
        tracked.put(failedId, new WeakReference<>(failedEntity));
        tracked.put(restoredId, new WeakReference<>(restoredEntity));

        int removed = EntityAIOptimizationModule.restoreDisabledMap(
                tracked, entity -> restoredId.equals(entity.getUniqueId()));

        assertEquals(1, removed);
        assertTrue(tracked.containsKey(clearedId));
        assertTrue(tracked.containsKey(failedId));
        assertFalse(tracked.containsKey(restoredId));
    }

    @Test
    void asyncRecoveryWriteProceedsOnlyWhenNotStoppedAndGenerationMatches() {
        assertTrue(EntityAIOptimizationModule.shouldProceedWithAsyncRecoveryWrite(3L, false, 3L));
        assertFalse(EntityAIOptimizationModule.shouldProceedWithAsyncRecoveryWrite(3L, true, 3L));
        assertFalse(EntityAIOptimizationModule.shouldProceedWithAsyncRecoveryWrite(3L, false, 4L));
        assertTrue(EntityAIOptimizationModule.shouldProceedWithAsyncRecoveryWrite(-1L, true, 99L));
    }
}
