package me.nolag.modules.anticheat;

import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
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

    @Test
    void speedCheckExemptsStaleSnapshotsFromExploitDeltaAndWidensTimerBurst() {
        assertTrue(SpeedCheck.shouldCheckExploitDelta(false, false));
        assertFalse(SpeedCheck.shouldCheckExploitDelta(true, false));
        assertFalse(SpeedCheck.shouldCheckExploitDelta(false, true));
        assertFalse(SpeedCheck.shouldCheckExploitDelta(true, true));

        assertEquals(28.0D, SpeedCheck.packetRateBurstCapacity(0), 1.0E-6D);
        assertEquals(32.0D, SpeedCheck.packetRateBurstCapacity(100), 1.0E-6D);
        assertEquals(44.0D, SpeedCheck.packetRateBurstCapacity(800), 1.0E-6D);
    }

    @Test
    void autoTotemSwapEvidenceTightensSingleWayReactionWindow() {
        long useAt = 1_000_000_000L;
        long burstStart = useAt + TimeUnit.MILLISECONDS.toNanos(10);
        long switchAt = useAt + TimeUnit.MILLISECONDS.toNanos(80);
        long swapAt = useAt + TimeUnit.MILLISECONDS.toNanos(90);
        long refillAt = useAt + TimeUnit.MILLISECONDS.toNanos(95);

        assertFalse(AutoTotemCheck.evaluatePacketEvidence(
                true, burstStart, 1, 0, 1,
                Long.MIN_VALUE, Long.MIN_VALUE, swapAt,
                0L, 0L, 12L,
                useAt, refillAt, 10L,
                2, 24.0D,
                1, switchAt, 11L, false, 0L
        ));

        assertTrue(AutoTotemCheck.evaluatePacketEvidence(
                true, burstStart, 1, 0, 1,
                Long.MIN_VALUE, Long.MIN_VALUE, swapAt,
                0L, 0L, 12L,
                useAt, refillAt, 10L,
                2, 24.0D,
                1, switchAt, 11L, true, 0L
        ));

        long instantSwitchAt = useAt + TimeUnit.MILLISECONDS.toNanos(35);
        long instantSwapAt = useAt + TimeUnit.MILLISECONDS.toNanos(45);
        long instantRefillAt = useAt + TimeUnit.MILLISECONDS.toNanos(50);

        assertTrue(AutoTotemCheck.evaluatePacketEvidence(
                true, burstStart, 1, 0, 1,
                Long.MIN_VALUE, Long.MIN_VALUE, instantSwapAt,
                0L, 0L, 12L,
                useAt, instantRefillAt, 10L,
                2, 24.0D,
                1, instantSwitchAt, 11L, false, 0L
        ));
    }

    @Test
    void speedCheckDoesNotResetGroundTransitionsWhileAirborne() {
        int transitions = 0;
        for (int i = 0; i < 6; i++) {
            transitions = SpeedCheck.advancePacketGroundTransitions(false, true, transitions);
        }
        assertEquals(4, transitions);

        transitions = SpeedCheck.advancePacketGroundTransitions(false, false, transitions);
        assertEquals(4, transitions);

        transitions = SpeedCheck.advancePacketGroundTransitions(true, false, transitions);
        assertEquals(0, transitions);
    }

    @Test
    void autoTotemSubMillisecondBurstIsDetected() {
        long useAt = 1_000_000_000L;
        long burstStart = useAt + TimeUnit.MILLISECONDS.toNanos(10);
        long subMsClick = burstStart + 250_000L;
        long refillAt = subMsClick + 100_000L;

        assertTrue(AutoTotemCheck.evaluatePacketEvidence(
                true, burstStart, 2, 1, 0,
                subMsClick, subMsClick, Long.MIN_VALUE,
                12L, 12L, 0L,
                useAt, refillAt, 10L,
                2, 24.0D,
                0, Long.MIN_VALUE, 0L, false, 0L
        ));

        assertTrue(AutoTotemCheck.evaluatePacketEvidence(
                true, burstStart, 2, 1, 0,
                burstStart, burstStart, Long.MIN_VALUE,
                12L, 12L, 0L,
                useAt, burstStart, 10L,
                2, 24.0D,
                0, Long.MIN_VALUE, 0L, false, 0L
        ));
    }

    @Test
    void speedCheckDoesNotScaleAccelerationQuadraticallyOverMultiTickWindows() {
        double oneTickGround = SpeedCheck.computeMaximumHorizontalSpeed(
                0.1D, true, 1.0D, 1.0D, false, false,
                0.28D, true, 0.6D, -1, 1.0D, 0.0D);
        double fiveTicksGround = SpeedCheck.computeMaximumHorizontalSpeed(
                0.1D, true, 1.0D, 1.0D, false, false,
                0.28D, true, 0.6D, -1, 5.0D, 0.0D);
        assertTrue(fiveTicksGround < oneTickGround * 5.0D + 1.0E-6D);

        double oneTickAir = SpeedCheck.computeMaximumHorizontalSpeed(
                0.1D, false, 1.0D, 1.0D, false, false,
                0.50D, false, 0.6D, -1, 1.0D, 0.0D);
        double twoTicksAir = SpeedCheck.computeMaximumHorizontalSpeed(
                0.1D, false, 1.0D, 1.0D, false, false,
                0.50D, false, 0.6D, -1, 2.0D, 0.0D);
        double tenTicksAir = SpeedCheck.computeMaximumHorizontalSpeed(
                0.1D, false, 1.0D, 1.0D, false, false,
                0.30D, false, 0.6D, -1, 10.0D, 0.0D);
        assertEquals(0.50D, oneTickAir, 1.0E-6D);
        assertEquals(0.9181D, twoTicksAir, 1.0E-6D);
        assertEquals(1.978D, tenTicksAir, 1.0E-6D);
    }

    @Test
    void speedCheckResolvesMojangAndLegacyPacketPlayInFlyingAccessors() throws Throwable {
        SpeedCheck.PacketAccessors mojang = SpeedCheck.resolvePacketAccessors(ServerboundMovePlayerPacket.class);
        assertTrue(mojang.supported());
        ServerboundMovePlayerPacket mojangPacket = new ServerboundMovePlayerPacket(12.5D, 64.0D, -8.25D, true);
        assertTrue((boolean) mojang.hasPosition().invokeExact((Object) mojangPacket));
        assertEquals(12.5D, (double) mojang.x().invokeExact((Object) mojangPacket, 0.0D), 1.0E-6D);
        assertEquals(64.0D, (double) mojang.y().invokeExact((Object) mojangPacket, 0.0D), 1.0E-6D);
        assertEquals(-8.25D, (double) mojang.z().invokeExact((Object) mojangPacket, 0.0D), 1.0E-6D);
        assertTrue((boolean) mojang.isOnGround().invokeExact((Object) mojangPacket));

        SpeedCheck.PacketAccessors legacyPos = SpeedCheck.resolvePacketAccessors(PacketPlayInPosition.class);
        assertTrue(legacyPos.supported());
        PacketPlayInPosition legacyPacket = new PacketPlayInPosition(4.0D, 70.0D, 9.0D);
        assertTrue((boolean) legacyPos.hasPosition().invokeExact((Object) legacyPacket));
        assertEquals(4.0D, (double) legacyPos.x().invokeExact((Object) legacyPacket, 0.0D), 1.0E-6D);
        assertEquals(70.0D, (double) legacyPos.y().invokeExact((Object) legacyPacket, 0.0D), 1.0E-6D);
        assertEquals(9.0D, (double) legacyPos.z().invokeExact((Object) legacyPacket, 0.0D), 1.0E-6D);

        SpeedCheck.PacketAccessors legacyLook = SpeedCheck.resolvePacketAccessors(PacketPlayInLook.class);
        assertTrue(legacyLook.supported());
        PacketPlayInLook lookPacket = new PacketPlayInLook();
        assertFalse((boolean) legacyLook.hasPosition().invokeExact((Object) lookPacket));
    }

    @Test
    void autoTotemDetectsNullPreviousOffhandTransitionToTotem() {
        assertTrue(AutoTotemCheck.isTotemRefillTransition((Material) null, Material.TOTEM_OF_UNDYING));
        assertTrue(AutoTotemCheck.isTotemRefillTransition(Material.AIR, Material.TOTEM_OF_UNDYING));
        assertFalse(AutoTotemCheck.isTotemRefillTransition(Material.TOTEM_OF_UNDYING, Material.TOTEM_OF_UNDYING));
        assertFalse(AutoTotemCheck.isTotemRefillTransition((Material) null, Material.AIR));
        assertFalse(AutoTotemCheck.isTotemRefillTransition((Material) null, (Material) null));
        assertFalse(AutoTotemCheck.isTotemRefillTransition((ItemStack) null, null));
    }

    @Test
    void boatFlyClampsKickViolationLevelAboveAlertViolationLevel() {
        assertEquals(1, BoatFlyCheck.clampAlertViolationLevel(0));
        assertEquals(6, BoatFlyCheck.clampKickViolationLevel(3, 5));
        assertEquals(10, BoatFlyCheck.clampKickViolationLevel(10, 5));
        assertEquals(100, BoatFlyCheck.clampKickViolationLevel(90, 100));
        assertEquals(100, BoatFlyCheck.clampKickViolationLevel(150, 50));
    }

    private static class ServerboundMovePlayerPacket {
        private final double x;
        private final double y;
        private final double z;
        private final boolean onGround;

        private ServerboundMovePlayerPacket(double x, double y, double z, boolean onGround) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.onGround = onGround;
        }

        public boolean hasPosition() {
            return true;
        }

        public double getX(double fallback) {
            return x;
        }

        public double getY(double fallback) {
            return y;
        }

        public double getZ(double fallback) {
            return z;
        }

        public boolean isOnGround() {
            return onGround;
        }
    }

    private static class PacketPlayInFlying {
        protected double a;
        protected double b;
        protected double c;
    }

    private static final class PacketPlayInPosition extends PacketPlayInFlying {
        private PacketPlayInPosition(double x, double y, double z) {
            this.a = x;
            this.b = y;
            this.c = z;
        }
    }

    private static final class PacketPlayInLook extends PacketPlayInFlying {
    }
}
