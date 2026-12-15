package me.nolag.util;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FeatureGuardTest {

    @Test
    void evictsEarliestExpiringEntryWhenAtCapacity() {
        UUID worldId = UUID.randomUUID();
        long grace = 10_000L;
        FeatureGuard guard = new FeatureGuard("nolag.bypass", grace);

        for (int i = 0; i < 2_048; i++) {
            guard.markChunkBypass(worldId, i, 0, 1_000L + i);
        }

        guard.markChunkBypass(worldId, 9_999, 0, 5_000L);

        assertFalse(guard.isChunkBypassed(worldId, 0, 0, 5_000L));
        assertTrue(guard.isChunkBypassed(worldId, 2_047, 0, 5_000L));
        assertTrue(guard.isChunkBypassed(worldId, 9_999, 0, 5_000L));
    }

    @Test
    void refreshingExistingKeyMovesExpirationOrderWithoutExceedingCapacity() {
        UUID worldId = UUID.randomUUID();
        long grace = 10_000L;
        FeatureGuard guard = new FeatureGuard("nolag.bypass", grace);

        for (int i = 0; i < 2_048; i++) {
            guard.markChunkBypass(worldId, i, 0, 1_000L + i);
        }
        guard.markChunkBypass(worldId, 0, 0, 5_000L);
        guard.markChunkBypass(worldId, 9_999, 0, 5_001L);

        assertEquals(2_048, guard.trackedBypassCountForTest());
        assertTrue(guard.isChunkBypassed(worldId, 0, 0, 12_000L));
        assertFalse(guard.isChunkBypassed(worldId, 1, 0, 5_001L));
        assertTrue(guard.isChunkBypassed(worldId, 9_999, 0, 5_001L));
    }

    @Test
    void whitelistCacheInvalidatesAcrossConfigureWorldUnloadAndClear() {
        FeatureGuard guard = new FeatureGuard("nolag.bypass", 10_000L);
        UUID worldId = UUID.randomUUID();
        org.bukkit.World world = (org.bukkit.World) java.lang.reflect.Proxy.newProxyInstance(
                org.bukkit.World.class.getClassLoader(),
                new Class<?>[]{org.bukkit.World.class},
                (proxy, method, args) -> {
                    if ("getUID".equals(method.getName())) return worldId;
                    if ("getName".equals(method.getName())) return "world_nether";
                    return null;
                });

        guard.configure(java.util.List.of("world_nether"), "nolag.bypass");
        assertTrue(guard.isWorldWhitelisted(world));
        assertTrue(guard.isWorldCachedForTest(worldId));

        guard.configure(java.util.List.of("world_the_end"), "nolag.bypass");
        assertFalse(guard.isWorldCachedForTest(worldId));
        assertFalse(guard.isWorldWhitelisted(world));
        assertTrue(guard.isWorldCachedForTest(worldId));

        guard.onWorldUnload(world);
        assertFalse(guard.isWorldCachedForTest(worldId));

        assertFalse(guard.isWorldWhitelisted(world));
        assertTrue(guard.isWorldCachedForTest(worldId));
        guard.clear();
        assertFalse(guard.isWorldCachedForTest(worldId));
    }
}
