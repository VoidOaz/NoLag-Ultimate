package me.nolag.modules.chunk;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PressureControllerTest {

    private static PressureSettings settings() {
        return PressureSettings.defaults();
    }

    @Test
    void healthyServerStaysAtZeroPressure() {
        PressureController controller = new PressureController(settings());
        for (long cycle = 1; cycle <= 5; cycle++) {
            assertEquals(0, controller.update(20.0D, 10.0D, cycle, 4));
        }
        assertEquals(0, controller.currentViewReduction());
    }

    @Test
    void criticalLoadRaisesPressureByTwo() {
        PressureController controller = new PressureController(settings());
        assertEquals(2, controller.update(10.0D, 90.0D, 1L, 4));
        assertEquals(2, controller.currentViewReduction());
        assertEquals(2, controller.currentSimulationReduction());
    }

    @Test
    void nonFiniteMetricsAreTreatedAsHealthy() {
        PressureController controller = new PressureController(settings());
        assertEquals(0, controller.update(Double.NaN, Double.NaN, 1L, 4));
        assertEquals(0, controller.update(20.0D, -5.0D, 2L, 4));
    }

    @Test
    void emptyServerDropsPressureToZero() {
        PressureController controller = new PressureController(settings());
        controller.update(10.0D, 90.0D, 1L, 4);
        assertEquals(0, controller.update(10.0D, 90.0D, 2L, 0));
        assertEquals(0, controller.currentViewReduction());
    }

    @Test
    void recoveryWaitsForTheCooldownAfterAReduction() {
        PressureController controller = new PressureController(settings());
        controller.update(10.0D, 90.0D, 1L, 4);

        assertEquals(2, controller.update(20.0D, 10.0D, 2L, 4));
        assertEquals(2, controller.update(20.0D, 10.0D, 3L, 4));
        assertEquals(2, controller.update(20.0D, 10.0D, 4L, 4));
        assertEquals(1, controller.update(20.0D, 10.0D, 5L, 4));
        assertEquals(0, controller.update(20.0D, 10.0D, 6L, 4));
    }

    @Test
    void reductionsAreCappedAtFullPressure() {
        PressureController controller = new PressureController(settings());
        for (long cycle = 1; cycle <= 10; cycle++) {
            controller.update(5.0D, 200.0D, cycle, 4);
        }
        assertEquals(PressureSettings.MAX_PRESSURE_LEVEL, controller.pressureLevel());
        assertEquals(6, controller.currentViewReduction());
        assertEquals(8, controller.currentSimulationReduction());
    }

    @Test
    void sustainedCriticalLoadAtMaxPressureRefreshesCooldown() {
        PressureController controller = new PressureController(settings());
        for (long cycle = 1; cycle <= 6; cycle++) {
            controller.update(5.0D, 200.0D, cycle, 4);
        }
        assertEquals(PressureSettings.MAX_PRESSURE_LEVEL, controller.pressureLevel());

        assertEquals(8, controller.update(20.0D, 10.0D, 7L, 4));
        assertEquals(8, controller.update(20.0D, 10.0D, 8L, 4));
        assertEquals(8, controller.update(20.0D, 10.0D, 9L, 4));
        assertEquals(7, controller.update(20.0D, 10.0D, 10L, 4));
    }

    @Test
    void settingsEnforcesMinimumControlIntervalAndValidPrefetchLookahead() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("chunk-optimizer.control-interval-ticks", 1L);
        PressureSettings loaded = PressureSettings.load(config);
        assertEquals(PressureSettings.MIN_CONTROL_INTERVAL_TICKS, loaded.controlIntervalTicks());
        assertEquals(8, ChunkOptimizationModule.resolvePrefetchLookahead(8));
        assertEquals(2, ChunkOptimizationModule.resolvePrefetchLookahead(1));
    }

    @Test
    void simulationDistanceKeepsSafeMinimumFloorAndConservativeExternalYield() {
        assertEquals(4, ChunkOptimizationModule.boundedSimulationDistance(10, 8));
        assertEquals(6, ChunkOptimizationModule.boundedSimulationDistance(10, 4));
        assertEquals(3, ChunkOptimizationModule.boundedSimulationDistance(3, 5));

        ChunkOptimizationModule.AxisCheckResult externalChange =
                ChunkOptimizationModule.resolveConservativeExternalAxis(false, true, 6, 8, true);
        assertEquals(true, externalChange.external());
        assertEquals(true, ChunkOptimizationModule.resolveConservativeExternalAxis(true, false, 8, 8, true).external());
        assertEquals(false, ChunkOptimizationModule.resolveConservativeExternalAxis(true, false, 8, 8, false).external());

        ChunkOptimizationModule.AxisCheckResult cycleOne =
                ChunkOptimizationModule.resolveAxisWithReclaim(true, false, 8, 0, 8, true, 2);
        assertEquals(true, cycleOne.external());
        assertEquals(1, cycleOne.stableCycles());

        ChunkOptimizationModule.AxisCheckResult reclaimed =
                ChunkOptimizationModule.resolveAxisWithReclaim(true, false, 8, cycleOne.stableCycles(), 8, true, 2);
        assertEquals(false, reclaimed.external());
        assertEquals(0, reclaimed.stableCycles());
    }
}
