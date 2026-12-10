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
    void abandonsOperationsPastTheHardCap() {
        WorldOperationGuard guard = new WorldOperationGuard();
        guard.beginOperation(1_000L);
        guard.beginOperation(5_000L);

        assertEquals(1, guard.abandonOlderThan(10_000L, 6_000L));
        assertEquals(1, guard.getActiveOperationCount());
        assertTrue(guard.isOperationRunning(10_000L, 6_000L));

        guard.finishOperation(5_000L, 11_000L, 2_000L);
        assertEquals(0, guard.getActiveOperationCount());
        assertTrue(guard.isProtected(12_000L));
    }

    @Test
    void ageBoundedCheckIgnoresStaleOperation() {
        WorldOperationGuard guard = new WorldOperationGuard();
        guard.beginOperation(1_000L);
        assertTrue(guard.isOperationRunning(2_000L, 6_000L));
        assertFalse(guard.isOperationRunning(10_000L, 6_000L));
    }

    @Test
    void duplicateStartsAreCountedSeparately() {
        WorldOperationGuard guard = new WorldOperationGuard();
        guard.beginOperation(1_000L);
        guard.beginOperation(1_000L);
        assertEquals(2, guard.getActiveOperationCount());

        guard.cancelOperation(1_000L);
        assertEquals(1, guard.getActiveOperationCount());
    }
}
