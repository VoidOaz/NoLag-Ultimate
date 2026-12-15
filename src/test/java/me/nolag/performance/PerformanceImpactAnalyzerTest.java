package me.nolag.performance;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

class PerformanceImpactAnalyzerTest {

    @Test
    void snapshotReusesUnchangedMapAndInvalidatesOnRecordAndReset() {
        PerformanceImpactAnalyzer analyzer = new PerformanceImpactAnalyzer();
        var initial = analyzer.snapshot();
        var repeated = analyzer.snapshot();
        assertSame(initial, repeated);

        analyzer.record(PerformanceImpactAnalyzer.CHUNK, 2_000_000L);
        var updated = analyzer.snapshot();
        assertNotSame(initial, updated);
        assertEquals(1L, updated.get(PerformanceImpactAnalyzer.CHUNK).calls());
        assertSame(initial.get(PerformanceImpactAnalyzer.ENTITY_AI), updated.get(PerformanceImpactAnalyzer.ENTITY_AI));

        analyzer.resetTotals();
        var afterReset = analyzer.snapshot();
        assertNotSame(updated, afterReset);
        assertEquals(0L, afterReset.get(PerformanceImpactAnalyzer.CHUNK).calls());
    }

    @Test
    void flushWindowUsesConfiguredTickPeriodInsteadOfWallClockElapsedTime() {
        PerformanceImpactAnalyzer analyzer = new PerformanceImpactAnalyzer();
        analyzer.record(PerformanceImpactAnalyzer.REDSTONE, 200_000_000L);
        analyzer.flushWindow();

        var sample = analyzer.snapshot().get(PerformanceImpactAnalyzer.REDSTONE);
        assertEquals(10.0D, sample.estimatedMspt(), 1.0E-6D);
        assertEquals(20.0D, sample.activityIndex(), 1.0E-6D);
    }
}
