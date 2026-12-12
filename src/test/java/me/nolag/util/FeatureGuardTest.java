package me.nolag.util;

import org.junit.jupiter.api.Test;

import java.util.UUID;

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
}
