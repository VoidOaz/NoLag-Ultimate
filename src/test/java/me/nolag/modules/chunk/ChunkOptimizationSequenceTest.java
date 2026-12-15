package me.nolag.modules.chunk;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkOptimizationSequenceTest {

    @Test
    void staleBaselineWriteSequencesAreRejected() {
        assertTrue(ChunkOptimizationModule.shouldApplyBaselineSequence(1L, 0L));
        assertTrue(ChunkOptimizationModule.shouldApplyBaselineSequence(5L, 5L));
        assertTrue(ChunkOptimizationModule.shouldApplyBaselineSequence(6L, 5L));
        assertFalse(ChunkOptimizationModule.shouldApplyBaselineSequence(4L, 5L));
        assertFalse(ChunkOptimizationModule.shouldApplyBaselineSequence(0L, 1L));
    }

    @Test
    void worldInheritedPlayerBaselineResolvesToWorldViewDistance() {
        int captured = ChunkOptimizationModule.resolveCapturedPlayerBaseline(10, 10, 10);
        assertEquals(-1, captured);
        assertEquals(10, ChunkOptimizationModule.resolveEffectivePlayerBaseView(captured, 10));
        assertEquals(6, ChunkOptimizationModule.resolveEffectivePlayerBaseView(6, 10));
        assertEquals(-1, ChunkOptimizationModule.resolvePlayerRestoreDistance(captured));
        assertEquals(6, ChunkOptimizationModule.resolvePlayerRestoreDistance(6));
    }

    @Test
    void unsetPlayerViewDistanceFallsBackToWorldViewDistanceForPrefetch() {
        assertEquals(10, ChunkOptimizationModule.resolveEffectivePrefetchViewDistance(-1, 10));
        assertEquals(12, ChunkOptimizationModule.resolveEffectivePrefetchViewDistance(1, 12));
        assertEquals(6, ChunkOptimizationModule.resolveEffectivePrefetchViewDistance(6, 10));
        assertEquals(32, ChunkOptimizationModule.resolveEffectivePrefetchViewDistance(64, 10));
        assertEquals(2, ChunkOptimizationModule.resolveEffectivePrefetchViewDistance(-1, 0));
    }
}
