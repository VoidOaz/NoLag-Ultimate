package me.nolag.tps;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TPSMonitorTest {

    @Test
    void aHealthyTickHasNoOverrun() {
        assertEquals(0L, TPSMonitor.computeTickOverrunMillis(50.0));
        assertEquals(0L, TPSMonitor.computeTickOverrunMillis(30.0));
    }

    @Test
    void overrunExcludesTheExpectedTickBudget() {
        assertEquals(150L, TPSMonitor.computeTickOverrunMillis(200.0));
        assertEquals(1L, TPSMonitor.computeTickOverrunMillis(51.0));
    }

    @Test
    void nonFiniteSamplesAreIgnored() {
        assertEquals(0L, TPSMonitor.computeTickOverrunMillis(Double.NaN));
        assertEquals(0L, TPSMonitor.computeTickOverrunMillis(Double.POSITIVE_INFINITY));
    }
}
