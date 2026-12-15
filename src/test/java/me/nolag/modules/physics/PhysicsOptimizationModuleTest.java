package me.nolag.modules.physics;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PhysicsOptimizationModuleTest {

    @Test
    void suppressesOnlyIncreasesPastTheBudget() {
        assertFalse(PhysicsOptimizationModule.shouldSuppressUpdate(5, 5, 100, 10));
        assertFalse(PhysicsOptimizationModule.shouldSuppressUpdate(6, 5, 100, 10));
        assertFalse(PhysicsOptimizationModule.shouldSuppressUpdate(5, 6, 10, 10));
        assertTrue(PhysicsOptimizationModule.shouldSuppressUpdate(5, 6, 11, 10));
    }

    @Test
    void continuousOscillationRequiresMultipleTimeBuckets() {
        assertFalse(PhysicsOptimizationModule.shouldSuppressUpdate(0, 15, 200, 100, 1));
        assertFalse(PhysicsOptimizationModule.shouldSuppressUpdate(0, 15, 200, 100, 2));
        assertTrue(PhysicsOptimizationModule.shouldSuppressUpdate(0, 15, 200, 100, 3));
        assertFalse(PhysicsOptimizationModule.shouldSuppressUpdate(10, 5, 200, 100, 5));
    }

    @Test
    void dampensIncreasesGraduallyWithoutBlockingDecreases() {
        assertEquals(1, PhysicsOptimizationModule.dampenedCurrent(0, 15));
        assertEquals(6, PhysicsOptimizationModule.dampenedCurrent(5, 12));
        assertEquals(4, PhysicsOptimizationModule.dampenedCurrent(4, 4));
        assertEquals(0, PhysicsOptimizationModule.dampenedCurrent(15, 0));
    }

    @Test
    void firstUpdateIsNeverSuppressed() {
        assertFalse(PhysicsOptimizationModule.shouldSuppressUpdate(0, 1, 0, 0));
        assertFalse(PhysicsOptimizationModule.shouldSuppressUpdate(-1, 0, 0, 0));
    }

    @Test
    void throttleWindowUsesHysteresisAndSafetyBounds() {
        assertFalse(PhysicsOptimizationModule.nextThrottleState(false, 19.9, 20.0, 15.0, 18.0));
        assertTrue(PhysicsOptimizationModule.nextThrottleState(false, 14.5, 20.0, 15.0, 18.0));
        assertTrue(PhysicsOptimizationModule.nextThrottleState(false, 20.0, 150.0, 15.0, 18.0));
        assertTrue(PhysicsOptimizationModule.nextThrottleState(true, 16.0, 20.0, 15.0, 18.0));
        assertFalse(PhysicsOptimizationModule.nextThrottleState(true, 18.5, 20.0, 15.0, 18.0));
        assertFalse(PhysicsOptimizationModule.nextThrottleState(false, Double.NaN, Double.NaN, 15.0, 18.0));
        assertFalse(PhysicsOptimizationModule.nextThrottleState(true, Double.NaN, 20.0, 15.0, 18.0));

        long opened = 1_000L;
        long maxDuration = TimeUnit.SECONDS.toNanos(30L);
        assertFalse(PhysicsOptimizationModule.nextThrottleState(
                true, 10.0, 120.0, 15.0, 18.0,
                opened, opened + maxDuration, maxDuration, Long.MIN_VALUE));
        assertFalse(PhysicsOptimizationModule.nextThrottleState(
                false, 10.0, 120.0, 15.0, 18.0,
                Long.MIN_VALUE, 5_000L, maxDuration, 10_000L));
    }

    @Test
    void packsAndUnpacksBlockCoordinatesIncludingNegatives() {
        int[][] samples = {
                {0, 64, 0},
                {-12345, -64, 98765},
                {33554431, 319, -33554432}
        };
        for (int[] coords : samples) {
            long packed = PhysicsOptimizationModule.packBlock(coords[0], coords[1], coords[2]);
            assertEquals(coords[0], PhysicsOptimizationModule.blockX(packed));
            assertEquals(coords[1], PhysicsOptimizationModule.blockY(packed));
            assertEquals(coords[2], PhysicsOptimizationModule.blockZ(packed));
        }
    }

    @Test
    void activityShardTracksOscillationAndCapsGrowth() {
        PhysicsOptimizationModule.ActivityShard shard = new PhysicsOptimizationModule.ActivityShard();
        AtomicInteger globalCount = new AtomicInteger();
        long windowNanos = 2_000_000_000L;

        long sample = 0L;
        for (int i = 0; i < 4; i++) {
            sample = shard.record(42L, i * 250_000_000L, windowNanos, 2, globalCount);
        }
        assertEquals(3, PhysicsOptimizationModule.sampleUpdateCount(sample));
        assertEquals(4, PhysicsOptimizationModule.sampleActiveBuckets(sample));
        assertEquals(1, globalCount.get());

        int evicted = shard.pruneExpired(5_000_000_000L, 2_000_000_000L);
        assertEquals(1, evicted);
    }

    @Test
    void suppressedCurrentPausesRisingEdgesCleanlyWithoutPartialSignals() {
        assertEquals(0, PhysicsOptimizationModule.suppressedCurrent(0, 15));
        assertEquals(5, PhysicsOptimizationModule.suppressedCurrent(5, 12));
        assertEquals(4, PhysicsOptimizationModule.suppressedCurrent(4, 4));
        assertEquals(0, PhysicsOptimizationModule.suppressedCurrent(15, 0));
    }

    @Test
    void pruneStatesWithBudgetAdvancesRoundRobinCursorAcrossWorlds() {
        Map<UUID, PhysicsOptimizationModule.WorldRedstoneState> states = new ConcurrentHashMap<>();
        UUID w1 = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID w2 = UUID.fromString("00000000-0000-0000-0000-000000000002");
        UUID w3 = UUID.fromString("00000000-0000-0000-0000-000000000003");
        states.put(w1, new PhysicsOptimizationModule.WorldRedstoneState());
        states.put(w2, new PhysicsOptimizationModule.WorldRedstoneState());
        states.put(w3, new PhysicsOptimizationModule.WorldRedstoneState());

        AtomicInteger tracked = new AtomicInteger();
        for (PhysicsOptimizationModule.WorldRedstoneState state : states.values()) {
            state.recordActivity(PhysicsOptimizationModule.packBlock(1, 64, 1),
                    1_000L, 2_000_000_000L, 100, tracked);
        }
        assertEquals(3, tracked.get());

        AtomicInteger cursor = new AtomicInteger();
        long expiredDeadline = System.nanoTime() - 1_000_000L;
        int firstPass = PhysicsOptimizationModule.pruneStatesWithBudget(
                states, cursor, 10_000_000_000L, 2_000_000_000L, expiredDeadline);
        int secondPass = PhysicsOptimizationModule.pruneStatesWithBudget(
                states, cursor, 10_000_000_000L, 2_000_000_000L, expiredDeadline);
        int thirdPass = PhysicsOptimizationModule.pruneStatesWithBudget(
                states, cursor, 10_000_000_000L, 2_000_000_000L, expiredDeadline);

        assertEquals(1, firstPass);
        assertEquals(1, secondPass);
        assertEquals(1, thirdPass);
        assertNotEquals(0, firstPass + secondPass + thirdPass);
    }

    @Test
    void groupBlocksByChunkBatchesSameChunkTogether() {
        long b1 = PhysicsOptimizationModule.packBlock(2, 64, 3);
        long b2 = PhysicsOptimizationModule.packBlock(15, 64, 15);
        long b3 = PhysicsOptimizationModule.packBlock(16, 64, 0);
        Map<Long, long[]> grouped = PhysicsOptimizationModule.groupBlocksByChunk(new long[]{b1, b2, b3});
        assertEquals(2, grouped.size());
    }

    @Test
    void recoveryRingDeduplicatesEvictsOldestAndDrainsCleanly() {
        PhysicsOptimizationModule.RecoveryRing ring = new PhysicsOptimizationModule.RecoveryRing(16);
        for (int i = 0; i < 16; i++) {
            ring.add(i);
            ring.add(i);
        }
        assertEquals(16, ring.size());

        ring.add(100L);
        assertEquals(16, ring.size());

        long[] drained = ring.drain(16);
        assertEquals(16, drained.length);
        assertEquals(1L, drained[0]);
        assertEquals(100L, drained[15]);
        assertEquals(0, ring.size());

        ring.add(0L);
        assertEquals(1, ring.size());
        assertEquals(0L, ring.drain(1)[0]);
    }

    @Test
    void pruneStatesWithBudgetReusesSingleBufferAndHandlesSingleWorldFastPath() {
        Map<UUID, PhysicsOptimizationModule.WorldRedstoneState> states = new ConcurrentHashMap<>();
        UUID w1 = UUID.fromString("00000000-0000-0000-0000-000000000010");
        PhysicsOptimizationModule.WorldRedstoneState s1 = new PhysicsOptimizationModule.WorldRedstoneState();
        AtomicInteger tracked = new AtomicInteger();
        s1.recordActivity(PhysicsOptimizationModule.packBlock(2, 64, 2), 1_000L, 2_000_000_000L, 100, tracked);
        states.put(w1, s1);

        AtomicInteger cursor = new AtomicInteger(5);
        List<UUID> reusableBuffer = new ArrayList<>();
        long expiredDeadline = System.nanoTime() - 1_000_000L;
        int removedSingle = PhysicsOptimizationModule.pruneStatesWithBudget(
                states, cursor, reusableBuffer, 10_000_000_000L, 2_000_000_000L, expiredDeadline);
        assertEquals(1, removedSingle);
        assertEquals(0, cursor.get());
        assertTrue(reusableBuffer.isEmpty());

        UUID w2 = UUID.fromString("00000000-0000-0000-0000-000000000020");
        PhysicsOptimizationModule.WorldRedstoneState s2 = new PhysicsOptimizationModule.WorldRedstoneState();
        s1.recordActivity(PhysicsOptimizationModule.packBlock(3, 64, 3), 1_000L, 2_000_000_000L, 100, tracked);
        s2.recordActivity(PhysicsOptimizationModule.packBlock(4, 64, 4), 1_000L, 2_000_000_000L, 100, tracked);
        states.put(w2, s2);

        int passOne = PhysicsOptimizationModule.pruneStatesWithBudget(
                states, cursor, reusableBuffer, 10_000_000_000L, 2_000_000_000L, expiredDeadline);
        int passTwo = PhysicsOptimizationModule.pruneStatesWithBudget(
                states, cursor, reusableBuffer, 10_000_000_000L, 2_000_000_000L, expiredDeadline);
        assertEquals(1, passOne);
        assertEquals(1, passTwo);
        assertEquals(2, reusableBuffer.size());
    }
}
