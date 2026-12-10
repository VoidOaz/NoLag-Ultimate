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
}
