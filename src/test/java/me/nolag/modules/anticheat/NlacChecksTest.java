package me.nolag.modules.anticheat;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NlacChecksTest {

    @Test
    void autoTotemClickEvidenceRespectsMinimumInventoryPackets() {
        long useAt = 1_000_000_000L;
        long burstStart = useAt + TimeUnit.MILLISECONDS.toNanos(10);
        long offhandAt = useAt + TimeUnit.MILLISECONDS.toNanos(25);
        long refillAt = useAt + TimeUnit.MILLISECONDS.toNanos(30);

        assertFalse(AutoTotemCheck.evaluatePacketEvidence(
                true, burstStart, 2, 1, 0,
                offhandAt, offhandAt, Long.MIN_VALUE,
                12L, 12L, 0L,
                useAt, refillAt, 10L,
                3, 24.0D,
                0, Long.MIN_VALUE, 0L, false, 0L
        ));

        assertTrue(AutoTotemCheck.evaluatePacketEvidence(
                true, burstStart, 3, 1, 0,
                offhandAt, offhandAt, Long.MIN_VALUE,
                13L, 12L, 0L,
                useAt, refillAt, 10L,
                3, 24.0D,
                0, Long.MIN_VALUE, 0L, false, 0L
        ));
    }

    @Test
    void reachViolationWeightRequiresEitherRawFailureOrCorroboratingSignals() {
        assertEquals(0, ReachCheck.computeViolationWeight(false, false, 1, 2.95D, 3.20D));
        assertEquals(0, ReachCheck.computeViolationWeight(false, false, 2, 3.15D, 3.20D));
        assertEquals(1, ReachCheck.computeViolationWeight(false, false, 3, 3.10D, 3.20D));
        assertEquals(1, ReachCheck.computeViolationWeight(false, true, 2, 3.25D, 3.20D));
        assertEquals(1, ReachCheck.computeViolationWeight(true, false, 1, 3.35D, 3.20D));
        assertEquals(2, ReachCheck.computeViolationWeight(true, false, 1, 3.60D, 3.20D));
    }

    @Test
    void graceStateExtendsAndExpiresMonotonically() {
        AtomicReference<NlacUtils.GraceState> ref = new AtomicReference<>(NlacUtils.GraceState.NONE);
        long now = 10_000_000_000L;

        NlacUtils.extendGrace(ref, now, 1_000_000_000L);
        assertTrue(NlacUtils.isGraceActive(ref.get(), now + 500_000_000L));

        NlacUtils.extendGrace(ref, now, 200_000_000L);
        assertTrue(NlacUtils.isGraceActive(ref.get(), now + 900_000_000L));

        assertFalse(NlacUtils.clearExpiredGrace(ref, now + 900_000_000L));
        assertTrue(NlacUtils.clearExpiredGrace(ref, now + 1_000_000_001L));
        assertFalse(NlacUtils.isGraceActive(ref.get(), now + 1_000_000_001L));
    }

    @Test
    void floorHandlesNaNAndExtremeDoubleValues() {
        assertEquals(0, NlacUtils.floor(Double.NaN));
        assertEquals(Integer.MIN_VALUE, NlacUtils.floor(Double.NEGATIVE_INFINITY));
        assertEquals(Integer.MIN_VALUE, NlacUtils.floor(-1.0E12D));
        assertEquals(Integer.MAX_VALUE, NlacUtils.floor(Double.POSITIVE_INFINITY));
        assertEquals(Integer.MAX_VALUE, NlacUtils.floor(1.0E12D));
        assertEquals(-4, NlacUtils.floor(-3.1D));
        assertEquals(3, NlacUtils.floor(3.9D));
    }

    @Test
    void speedElapsedTicksPreservesSubTickPrecisionWithoutInflatingSlowRates() {
        assertEquals(0.2D, SpeedCheck.getElapsedTicks(TimeUnit.MILLISECONDS.toNanos(5L)), 1.0E-6D);
        assertEquals(0.5D, SpeedCheck.getElapsedTicks(TimeUnit.MILLISECONDS.toNanos(25L)), 1.0E-6D);
        assertEquals(1.0D, SpeedCheck.getElapsedTicks(TimeUnit.MILLISECONDS.toNanos(50L)), 1.0E-6D);
        assertEquals(40.0D, SpeedCheck.getElapsedTicks(TimeUnit.MILLISECONDS.toNanos(3_000L)), 1.0E-6D);
    }

    @Test
    void reachGrossCancelAndKickRequireGenuineReachExceedance() {
        assertFalse(ReachCheck.shouldCancelGrossReach(3.75D, 3.20D, 0.70D, 40));
        assertTrue(ReachCheck.shouldCancelGrossReach(3.95D, 3.20D, 0.70D, 40));
        assertFalse(ReachCheck.shouldCancelGrossReach(4.50D, 3.20D, 0.70D, 450));

        assertFalse(ReachCheck.shouldAllowKick(false, 8, 8, 3.10D, 3.20D));
        assertTrue(ReachCheck.shouldAllowKick(true, 8, 8, 3.55D, 3.20D));
        assertFalse(ReachCheck.shouldAllowKick(true, 7, 8, 3.55D, 3.20D));
    }
}
