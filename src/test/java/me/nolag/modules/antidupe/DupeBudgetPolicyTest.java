package me.nolag.modules.antidupe;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DupeBudgetPolicyTest {

    private static final int ONE_MEGABYTE = 1024 * 1024;

    @Test
    void emptyIncomingDataNeverBlocks() {
        assertFalse(DupeBudgetPolicy.exceedsByDelta(0L, 0L, ONE_MEGABYTE));
        assertFalse(DupeBudgetPolicy.exceedsByDelta(ONE_MEGABYTE, -5L, ONE_MEGABYTE));
    }

    @Test
    void disabledBudgetNeverBlocks() {
        assertFalse(DupeBudgetPolicy.exceedsByDelta(Long.MAX_VALUE / 2, ONE_MEGABYTE, 0));
        assertFalse(DupeBudgetPolicy.exceedsTotal(Long.MAX_VALUE / 2, ONE_MEGABYTE, 0));
    }

    @Test
    void legitimateContainerStaysBelowTheLimit() {
        assertFalse(DupeBudgetPolicy.exceedsByDelta(64 * 1024L, 8 * 1024L, ONE_MEGABYTE));
    }

    @Test
    void unknownChunkOnlyBlocksActuallyOversizedItems() {
        assertFalse(DupeBudgetPolicy.exceedsByDelta(0L, 64 * 1024L, ONE_MEGABYTE));
        assertTrue(DupeBudgetPolicy.exceedsByDelta(0L, 2L * ONE_MEGABYTE, ONE_MEGABYTE));
    }

    @Test
    void headroomKeepsATightChunkFromBeingRejected() {
        long established = ONE_MEGABYTE - 1024L;
        assertFalse(DupeBudgetPolicy.exceedsByDelta(established, 4 * 1024L, ONE_MEGABYTE));
        assertTrue(DupeBudgetPolicy.exceedsByDelta(established, 512 * 1024L, ONE_MEGABYTE));
    }

    @Test
    void alreadyOverBudgetChunkBlocksFurtherWrites() {
        assertTrue(DupeBudgetPolicy.exceedsByDelta(4L * ONE_MEGABYTE, 1L, ONE_MEGABYTE));
    }

    @Test
    void totalFormComparesTheResultingTotal() {
        assertFalse(DupeBudgetPolicy.exceedsTotal(0L, 0L, ONE_MEGABYTE));
        assertFalse(DupeBudgetPolicy.exceedsTotal(64 * 1024L, 8 * 1024L, ONE_MEGABYTE));
        assertTrue(DupeBudgetPolicy.exceedsTotal(4L * ONE_MEGABYTE, 1L, ONE_MEGABYTE));
        assertTrue(DupeBudgetPolicy.exceedsTotal(ONE_MEGABYTE, 512 * 1024L, ONE_MEGABYTE));
        assertFalse(DupeBudgetPolicy.exceedsTotal(ONE_MEGABYTE, 0L, ONE_MEGABYTE));
    }

    @Test
    void itemBudgetUsesStrictComparison() {
        assertFalse(DupeBudgetPolicy.exceedsItemBudget(100L, 100));
        assertTrue(DupeBudgetPolicy.exceedsItemBudget(101L, 100));
        assertFalse(DupeBudgetPolicy.exceedsItemBudget(Long.MAX_VALUE, 0));
    }

    @Test
    void containerCapAllowsExactlyTheConfiguredMaximum() {
        assertFalse(DupeBudgetPolicy.containerCapExceeded(256, 0, false, 256, 64));
        assertTrue(DupeBudgetPolicy.containerCapExceeded(257, 0, false, 256, 64));
        assertFalse(DupeBudgetPolicy.containerCapExceeded(10, 10, true, 256, 64));
        assertFalse(DupeBudgetPolicy.containerCapExceeded(64, 64, true, 256, 64));
        assertTrue(DupeBudgetPolicy.containerCapExceeded(64, 65, true, 256, 64));
        assertFalse(DupeBudgetPolicy.containerCapExceeded(64, 64, false, 256, 64));
    }
}
