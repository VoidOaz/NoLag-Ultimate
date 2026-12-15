package me.nolag.modules.mobstacker;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MobStackerCursorTest {

    @Test
    void pausesInsideWorldWhenChunkCursorHasRemainingChunks() {
        MobStackerModule.ScanCursorStep step = MobStackerModule.advanceCursorAfterSlice(0, 3, 10, 2, true);
        assertEquals(0, step.nextWorldCursor());
        assertFalse(step.finishedWorld());
        assertTrue(step.hasMoreWork());
        assertTrue(step.shouldPauseSlice());
    }

    @Test
    void advancesWorldAndContinuesOnBudgetExceededAtLastChunkOfNonFinalWorld() {
        MobStackerModule.ScanCursorStep step = MobStackerModule.advanceCursorAfterSlice(0, 10, 10, 2, true);
        assertEquals(1, step.nextWorldCursor());
        assertTrue(step.finishedWorld());
        assertTrue(step.hasMoreWork());
        assertTrue(step.shouldPauseSlice());
    }

    @Test
    void continuesWithoutPauseWhenNonFinalWorldFinishesWithinBudget() {
        MobStackerModule.ScanCursorStep step = MobStackerModule.advanceCursorAfterSlice(0, 10, 10, 2, false);
        assertEquals(1, step.nextWorldCursor());
        assertTrue(step.finishedWorld());
        assertFalse(step.hasMoreWork());
        assertFalse(step.shouldPauseSlice());
    }

    @Test
    void completesCycleCleanlyWhenFinalWorldFinishesEvenOnBudgetExceeded() {
        MobStackerModule.ScanCursorStep step = MobStackerModule.advanceCursorAfterSlice(1, 10, 10, 2, true);
        assertEquals(2, step.nextWorldCursor());
        assertTrue(step.finishedWorld());
        assertFalse(step.hasMoreWork());
        assertTrue(step.shouldPauseSlice());
    }
}
