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

        analyzer.resetTotals();
        var afterReset = analyzer.snapshot();
        assertNotSame(updated, afterReset);
        assertEquals(0L, afterReset.get(PerformanceImpactAnalyzer.CHUNK).calls());
    }
}
