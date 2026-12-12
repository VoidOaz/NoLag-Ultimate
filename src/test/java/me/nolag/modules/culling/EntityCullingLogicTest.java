package me.nolag.modules.culling;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EntityCullingLogicTest {

    @Test
    void shouldHideRespectsSafetyDistanceAndFovHysteresis() {
        double maxDistSq = 48.0D * 48.0D;
        double safetySq = 8.0D * 8.0D;
        double hideDot = EntityCullingModule.hideFovThreshold(0.15D);
        double showDot = EntityCullingModule.showFovThreshold(0.15D);

        assertFalse(EntityCullingModule.shouldHide(0.0D, 0.0D, -5.0D, 0.0D, 0.0D, 1.0D,
                maxDistSq, safetySq, hideDot));
        assertTrue(EntityCullingModule.shouldHide(0.0D, 0.0D, -20.0D, 0.0D, 0.0D, 1.0D,
                maxDistSq, safetySq, hideDot));
        assertFalse(EntityCullingModule.shouldHide(0.0D, 0.0D, 20.0D, 0.0D, 0.0D, 1.0D,
                maxDistSq, safetySq, showDot));
        assertTrue(showDot > hideDot);
    }

    @Test
    void cooldownElapsedHandlesSentinelAndWrapAroundSafely() {
        assertTrue(EntityCullingModule.isCooldownElapsed(Long.MIN_VALUE, 100L, 500L));
        assertFalse(EntityCullingModule.isCooldownElapsed(1_000L, 1_400L, 500L));
        assertTrue(EntityCullingModule.isCooldownElapsed(1_000L, 1_500L, 500L));
    }

    @Test
    void nextRestoreOffsetTracksOnlyRetainedEntriesWithoutSkipping() {
        assertEquals(0, EntityCullingModule.nextRestoreOffset(0, 0, 0));
        assertEquals(2, EntityCullingModule.nextRestoreOffset(0, 2, 5));
        assertEquals(1, EntityCullingModule.nextRestoreOffset(4, 2, 5));
        assertEquals(0, EntityCullingModule.nextRestoreOffset(3, 0, 3));
    }
}
