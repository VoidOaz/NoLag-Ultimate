package me.nolag.modules.physics;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

        PhysicsOptimizationModule.ActivitySample sample = null;
        for (int i = 0; i < 4; i++) {
            sample = shard.record(42L, i * 250_000_000L, windowNanos, 2, globalCount);
        }
        assertEquals(3, sample.updateCount());
        assertEquals(4, sample.activeBuckets());
        assertEquals(1, globalCount.get());

        int evicted = shard.pruneExpired(5_000_000_000L, 2_000_000_000L);
        assertEquals(1, evicted);
    }
}
