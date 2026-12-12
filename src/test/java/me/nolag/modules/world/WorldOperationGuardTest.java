package me.nolag.modules.world;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorldOperationGuardTest {

    @Test
    void closesOperationAndStartsRecoveryProtection() {
        WorldOperationGuard guard = new WorldOperationGuard();
        guard.beginOperation(1_000L);
        assertTrue(guard.isOperationRunning());
        assertEquals(1, guard.getActiveOperationCount());

        guard.finishOperation(1_000L, 2_000L, 5_000L);
        assertFalse(guard.isOperationRunning());
        assertEquals(0, guard.getActiveOperationCount());
        assertTrue(guard.isProtected(3_000L));
        assertFalse(guard.isProtected(8_000L));
    }

    @Test
    void abandonsOperationsPastTheHardCapAndStartsRecoveryWhenEmpty() {
        WorldOperationGuard guard = new WorldOperationGuard();
        guard.beginOperation(1_000L);
        guard.beginOperation(5_000L);

        assertEquals(1, guard.abandonOlderThan(10_000L, 6_000L, 2_000L));
        assertEquals(1, guard.getActiveOperationCount());
        assertTrue(guard.isOperationRunning(10_000L, 6_000L));

        assertEquals(1, guard.abandonOlderThan(12_000L, 6_000L, 2_000L));
        assertEquals(0, guard.getActiveOperationCount());
        assertTrue(guard.isProtected(13_000L, 6_000L));
        assertFalse(guard.isProtected(15_000L, 6_000L));
    }

    @Test
    void ageBoundedCheckAndProtectedRespectHardCap() {
        WorldOperationGuard guard = new WorldOperationGuard();
        assertEquals(Long.MIN_VALUE, guard.getOldestOperationStartNanos());

        guard.beginOperation(1_000L);
        assertEquals(1_000L, guard.getOldestOperationStartNanos());
        assertTrue(guard.isOperationRunning(2_000L, 6_000L));
        assertTrue(guard.isProtected(2_000L, 6_000L));

        assertFalse(guard.isOperationRunning(10_000L, 6_000L));
        assertFalse(guard.isProtected(10_000L, 6_000L));
        assertFalse(guard.isProtected(200_000_000_000L));
    }

    @Test
    void duplicateStartsAreCountedSeparately() {
        WorldOperationGuard guard = new WorldOperationGuard();
        guard.beginOperation(1_000L);
        guard.beginOperation(1_000L);
        assertEquals(2, guard.getActiveOperationCount());

        guard.cancelOperation(1_000L);
        assertEquals(1, guard.getActiveOperationCount());
        assertTrue(guard.isOperationRunning());

        assertEquals(1, guard.abandonOlderThan(10_000L, 5_000L, 1_000L));
        assertEquals(0, guard.getActiveOperationCount());
        assertFalse(guard.isOperationRunning());
    }
}
