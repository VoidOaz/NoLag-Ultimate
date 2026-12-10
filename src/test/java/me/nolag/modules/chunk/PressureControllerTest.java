package me.nolag.modules.chunk;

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
}
