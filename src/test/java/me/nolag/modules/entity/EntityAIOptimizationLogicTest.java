package me.nolag.modules.entity;

import org.bukkit.Location;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EntityAIOptimizationLogicTest {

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
}
