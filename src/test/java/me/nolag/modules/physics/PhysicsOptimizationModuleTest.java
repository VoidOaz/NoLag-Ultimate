package me.nolag.modules.physics;

import org.junit.jupiter.api.Test;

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
    void firstUpdateIsNeverSuppressed() {
        assertFalse(PhysicsOptimizationModule.shouldSuppressUpdate(0, 1, 0, 0));
        assertFalse(PhysicsOptimizationModule.shouldSuppressUpdate(-1, 0, 0, 0));
    }

    @Test
    void throttleWindowUsesHysteresis() {
        // Enter only below the entry threshold or on a violent recent tick.
        assertFalse(PhysicsOptimizationModule.nextThrottleState(false, 19.9, 20.0, 15.0, 18.0));
        assertTrue(PhysicsOptimizationModule.nextThrottleState(false, 14.5, 20.0, 15.0, 18.0));
        assertTrue(PhysicsOptimizationModule.nextThrottleState(false, 20.0, 150.0, 15.0, 18.0));
        // Stay active until the higher exit threshold is reached.
        assertTrue(PhysicsOptimizationModule.nextThrottleState(true, 16.0, 20.0, 15.0, 18.0));
        assertFalse(PhysicsOptimizationModule.nextThrottleState(true, 18.5, 20.0, 15.0, 18.0));
        // Unknown metrics never open or close the window on their own.
        assertFalse(PhysicsOptimizationModule.nextThrottleState(false, Double.NaN, Double.NaN, 15.0, 18.0));
    }
}
