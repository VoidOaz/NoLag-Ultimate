package me.nolag.modules.flood;

import org.bukkit.Material;
import org.bukkit.block.BlockFace;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FluidFloodStructuresTest {

    @Test
    void rollingBucketCounterClampsSpanAndWeightsBoundary() {
        RollingBucketCounter counter = new RollingBucketCounter(8, 250_000_000L);
        counter.record(100_000_000L, 10);
        counter.record(600_000_000L, 4);

        assertEquals(9, counter.total(1_125_000_000L, 1_000_000_000L));
        assertEquals(5, counter.total(1_225_000_000L, 1_000_000_000L));
        assertEquals(4, counter.total(2_500_000_000L, 10_000_000_000L));

        counter.reset();
        assertEquals(0, counter.total(1_225_000_000L, 1_000_000_000L));
    }

    @Test
    void chunkExpirySetReclaimsExpiredSlotsAndPreservesEvictedFirstSeen() {
        ChunkExpirySet set = new ChunkExpirySet(32, 10_000L, true);
        assertFalse(set.contains(99L, 100L));

        set.put(1L, 100L, 1_000L);
        set.put(2L, 100L, 5_000L);
        assertTrue(set.contains(1L, 500L));
        assertFalse(set.contains(1L, 1_000L));

        set.sweepExpiredStep(1_500L, set.capacity());
        assertEquals(1, set.liveCount(1_500L));

        ChunkExpirySet grown = set.reconfigure(128, 20_000L, 1_500L);
        assertTrue(grown.capacity() >= 256);
        assertTrue(grown.contains(2L, 1_500L));
        assertFalse(grown.contains(2L, 5_001L));

        assertEquals(0, grown.liveCountFast(5_001L));
    }

    @Test
    void chunkExpirySetDropsExpiredZonesInConstantTimeAndSkipsPhantomEvictions() {
        ChunkExpirySet watchSet = new ChunkExpirySet(32, 1_000L, false);
        watchSet.put(10L, 100L, 600L);
        watchSet.put(20L, 200L, 900L);
        assertEquals(2, watchSet.liveCountFast(500L));
        assertEquals(0, watchSet.liveCountFast(900L));
        assertFalse(watchSet.contains(20L, 900L));

        ChunkExpirySet emergencySet = new ChunkExpirySet(16, 500L, true);
        long now = 100L;
        for (long key = 1L; key <= 64L; key++) {
            emergencySet.put(key, now, now + 400L);
        }
        emergencySet.put(1L, 550L, 1_200L);
        assertTrue(emergencySet.contains(1L, 700L));
    }

    @Test
    void chunkExpirySetStrictMaxLifetimeUnderCollisionEviction() {
        ChunkExpirySet set = new ChunkExpirySet(16, 1_000L, true);
        long now = 100L;
        for (long key = 1L; key <= 64L; key++) {
            set.put(key, now, now + 500L);
        }
        set.put(1L, 900L, 2_000L);
        assertTrue(set.contains(1L, 1_050L));
        assertFalse(set.contains(1L, 1_200L));
    }

    @Test
    void flowCellTableReusesEvictedCellAndPreservesHistoryOnResize() {
        FluidFlowCellTable table = new FluidFlowCellTable(16);
        FluidFlowCellTable.FlowCell first = table.getOrCreate(100L, 16);
        first.record(1_000L);

        FluidFlowCellTable.FlowCell second = table.getOrCreate(200L, 16);
        second.record(2_000L);

        FluidFlowCellTable resized = table.resized(64);
        assertSame(first, resized.getOrCreate(100L, 64));
        assertSame(second, resized.getOrCreate(200L, 64));
        assertEquals(2, resized.size);

        FluidFlowCellTable shrunk = resized.resized(1);
        assertEquals(1, shrunk.size);
    }

    @Test
    void flowCellTableEvictsAndReusesCellObject() {
        FluidFlowCellTable table = new FluidFlowCellTable(4);
        FluidFlowCellTable.FlowCell[] created = new FluidFlowCellTable.FlowCell[32];
        for (int i = 0; i < 32; i++) {
            created[i] = table.getOrCreate(i + 1L, 32);
            created[i].record(1_000L + i);
        }
        FluidFlowCellTable.FlowCell reused = table.getOrCreate(999L, 32);
        boolean matchedExisting = false;
        for (FluidFlowCellTable.FlowCell existing : created) {
            if (existing == reused) {
                matchedExisting = true;
                break;
            }
        }
        assertTrue(matchedExisting);
        assertEquals(0, reused.burstCount(2_000L, 1_000L));
    }

    @Test
    void longTimestampTableStoresAndExpiresWithoutBoxing() {
        FluidFloodProtectionModule.LongTimestampTable table =
                new FluidFloodProtectionModule.LongTimestampTable(32);
        table.put(10L, 1_000L, 1_000L, 500L);
        table.put(20L, 1_400L, 1_400L, 500L);

        assertEquals(1_000L, table.getOrDefault(10L, Long.MIN_VALUE));
        assertEquals(Long.MIN_VALUE, table.getOrDefault(99L, Long.MIN_VALUE));

        table.removeExpired(1_600L, 500L);
        assertEquals(Long.MIN_VALUE, table.getOrDefault(10L, Long.MIN_VALUE));
        assertEquals(1_400L, table.getOrDefault(20L, Long.MIN_VALUE));
    }

    @Test
    void longDispenserTableReusesLruSlotWithoutBoxing() {
        FluidFloodProtectionModule.LongDispenserTable table =
                new FluidFloodProtectionModule.LongDispenserTable();
        FluidFloodProtectionModule.DispenserTrack first = table.getOrCreate(1L, 100L, 16, 10_000L);
        first.record(100L);
        for (long key = 2L; key <= 16L; key++) {
            FluidFloodProtectionModule.DispenserTrack entry = table.getOrCreate(key, 100L + key, 16, 10_000L);
            entry.record(100L + key);
        }
        assertSame(first, table.getOrCreate(1L, 500L, 16, 10_000L));

        FluidFloodProtectionModule.DispenserTrack next = table.getOrCreate(99L, 600L, 16, 10_000L);
        assertNotNull(next);
        assertEquals(16, table.size());
        assertSame(first, table.getIfPresent(1L));

        table.removeExpired(20_000L, 10_000L);
        assertTrue(table.isEmpty());
    }

    @Test
    void inspectionAccumulatorRespectsExactLimitAndModernRedstoneMaterials() {
        FluidFloodProtectionModule.InspectionAccumulator acc =
                new FluidFloodProtectionModule.InspectionAccumulator(48);
        for (int i = 0; i < 60; i++) {
            boolean marked = acc.markVisited(i + 1L);
            assertEquals(i < 48, marked);
        }
        acc.reset(24);
        assertTrue(acc.hasVisitCapacity());

        assertTrue(FluidFloodProtectionModule.isRedstoneComponent(Material.PISTON_HEAD));
        assertTrue(FluidFloodProtectionModule.isRedstoneComponent(Material.POWERED_RAIL));
        assertTrue(FluidFloodProtectionModule.isRedstoneComponent(Material.DETECTOR_RAIL));
        assertTrue(FluidFloodProtectionModule.isRedstoneComponent(Material.ACTIVATOR_RAIL));
        assertTrue(FluidFloodProtectionModule.isRedstoneComponent(Material.matchMaterial("CRAFTER")));
        assertTrue(FluidFloodProtectionModule.isRedstoneComponent(Material.matchMaterial("COPPER_BULB")));
        assertTrue(FluidFloodProtectionModule.isRedstoneComponent(Material.matchMaterial("SCULK_SHRIEKER")));
        assertFalse(FluidFloodProtectionModule.isRedstoneComponent(Material.STONE));
    }

    @Test
    void movingMachineMatchesTrackAcrossPositionsAndIsolatesParallelMachines() {
        FluidFloodProtectionModule.WorldState state =
                new FluidFloodProtectionModule.WorldState(64, 10_000L, 64, 10_000L, 64);
        FluidFloodProtectionModule.MachineSignature sig =
                new FluidFloodProtectionModule.MachineSignature(true, true, true, false, false, true, 2);

        long now = 1_000_000L;
        FluidFloodProtectionModule.MachineTrack t1 = state.findOrCreateTrack(
                10, 64, 10, BlockFace.EAST, 15, now, 10, 4_000_000_000L, 48);
        t1.observe(10, 64, 10, BlockFace.EAST, 15, sig, true, now, 1_800_000_000L);
        t1.observe(10, 64, 10, BlockFace.EAST, 15, sig, true, now + 100L, 1_800_000_000L);
        assertFalse(t1.moving);

        FluidFloodProtectionModule.MachineTrack t2 = state.findOrCreateTrack(
                11, 64, 10, BlockFace.EAST, 15, now + 200L, 10, 4_000_000_000L, 48);
        assertSame(t1, t2);
        t2.observe(11, 64, 10, BlockFace.EAST, 15, sig, true, now + 200L, 1_800_000_000L);
        assertFalse(t2.moving);

        FluidFloodProtectionModule.MachineTrack t3 = state.findOrCreateTrack(
                12, 64, 10, BlockFace.EAST, 15, now + 300L, 10, 4_000_000_000L, 48);
        assertSame(t1, t3);
        t3.observe(12, 64, 10, BlockFace.EAST, 15, sig, true, now + 300L, 1_800_000_000L);
        assertTrue(t3.moving);
        assertEquals(4, t3.pistonPulses);

        FluidFloodProtectionModule.MachineTrack parallelNeighbor = state.findOrCreateTrack(
                12, 64, 18, BlockFace.EAST, 15, now + 350L, 10, 4_000_000_000L, 48);
        assertNotEquals(t1.id, parallelNeighbor.id);

        FluidFloodProtectionModule.MachineTrack orthogonalNeighbor = state.findOrCreateTrack(
                12, 64, 11, BlockFace.NORTH, 15, now + 400L, 10, 4_000_000_000L, 48);
        assertNotEquals(t1.id, orthogonalNeighbor.id);

        FluidFloodProtectionModule.MachineTrack stationary = state.findOrCreateTrack(
                100, 64, 100, BlockFace.NORTH, 15, now, 10, 4_000_000_000L, 48);
        assertNotEquals(t1.id, stationary.id);
        for (int i = 0; i < 5; i++) {
            stationary.observe(100, 64, 100, BlockFace.NORTH, 15, sig, true, now + i * 50L, 1_800_000_000L);
        }
        assertFalse(stationary.moving);
    }

    @Test
    void machineTrackSlidingSignatureWindowExpiresStaleBits() {
        FluidFloodProtectionModule.MachineSignature sig =
                new FluidFloodProtectionModule.MachineSignature(true, false, false, false, false, false, 1);
        FluidFloodProtectionModule.MachineTrack track =
                new FluidFloodProtectionModule.MachineTrack(0, 64, 0, BlockFace.EAST, 8, 1_000L);
        assertEquals(8, track.recentSignatureMask());

        for (int i = 1; i <= 4; i++) {
            track.observe(i, 64, 0, BlockFace.EAST, 1, sig, false, 1_000L + i * 100L, 1_800_000_000L);
        }
        assertEquals(1, track.recentSignatureMask());
    }

    @Test
    void transientBypassGraceExpiresAutomaticallyEvenWhenMachineRemainsActive() {
        FluidFloodProtectionModule module = new FluidFloodProtectionModule(null);
        FluidFloodProtectionModule.MachineTrack track =
                new FluidFloodProtectionModule.MachineTrack(10, 64, 10, BlockFace.EAST, 1, 1_000L);
        track.bypassUntilNanos = 2_001_000_000L;

        assertTrue(module.isTrackBypassed(track, 1_500_000_000L, null));
        assertFalse(module.isTrackBypassed(track, 2_001_000_001L, null));
        assertEquals(Long.MIN_VALUE, track.bypassUntilNanos);
        track.assignOwner(UUID.randomUUID());
        assertEquals(Long.MIN_VALUE, track.ownerBypassCheckedAtNanos);
    }

    @Test
    void globalInspectionBudgetCapsBurstAcrossSingleTick() {
        FluidFloodProtectionModule module = new FluidFloodProtectionModule(null);
        long tick0 = 100L;
        assertTrue(module.tryConsumeInspectionTick(tick0, 4));
        assertTrue(module.tryConsumeInspectionTick(tick0, 4));
        assertTrue(module.tryConsumeInspectionTick(tick0, 4));
        assertTrue(module.tryConsumeInspectionTick(tick0, 4));
        assertFalse(module.tryConsumeInspectionTick(tick0, 4));
        assertTrue(module.tryConsumeInspectionTick(tick0 + 1L, 4));
    }

    @Test
    void netherLavaScalingRaisesEffectiveBurstThresholds() {
        assertEquals(128, FluidFloodProtectionModule.effectiveFlowBurstThreshold(false, 128));
        assertEquals(256, FluidFloodProtectionModule.effectiveFlowBurstThreshold(true, 128));
        assertEquals(256, FluidFloodProtectionModule.effectiveCriticalFlowBurstThreshold(false, 128, 256));
        assertEquals(512, FluidFloodProtectionModule.effectiveCriticalFlowBurstThreshold(true, 256, 256));
    }

    @Test
    void stationaryFarmsAreNotConfirmedWithoutActiveFloodEvidence() {
        FluidFloodProtectionModule.Settings cfg =
                new FluidFloodProtectionModule.Settings(3, 16, 4, 2, 128, 256, 16);

        FluidFloodProtectionModule.MachineSignature stationaryFarmSig =
                new FluidFloodProtectionModule.MachineSignature(true, false, true, false, true, true, 3);
        FluidFloodProtectionModule.MachineTrack stationaryFarm =
                new FluidFloodProtectionModule.MachineTrack(0, 64, 0, BlockFace.NORTH, 1, 1_000L);
        for (int i = 0; i < 6; i++) {
            stationaryFarm.observe(0, 64, 0, BlockFace.NORTH, 1,
                    stationaryFarmSig, false, 1_000L + i * 100L, 1_800_000_000L);
        }
        stationaryFarm.noteFlowBurst(1_700L);
        assertFalse(stationaryFarm.moving);
        assertFalse(stationaryFarm.isConfirmedForSuppression(cfg));

        FluidFloodProtectionModule.MachineSignature flyingFlooderSig =
                new FluidFloodProtectionModule.MachineSignature(true, true, true, false, false, true, 2);
        FluidFloodProtectionModule.MachineTrack flyingFlooder =
                new FluidFloodProtectionModule.MachineTrack(10, 80, 10, BlockFace.EAST, 15, 1_000L);
        for (int i = 0; i < 5; i++) {
            flyingFlooder.observe(10 + i, 80, 10, BlockFace.EAST, 15,
                    flyingFlooderSig, true, 1_000L + i * 100L, 1_800_000_000L);
        }
        for (int i = 0; i < 4; i++) {
            flyingFlooder.noteFlowBurst(1_600L + i * 10L);
        }
        assertTrue(flyingFlooder.moving);
        assertTrue(flyingFlooder.isConfirmedForSuppression(cfg));
    }

    @Test
    void packedSignatureMatchesMachineHintAndMaskWithoutAllocation() {
        long empty = FluidFloodProtectionModule.packSignature(
                false, false, false, false, false, false, 0);
        assertFalse(FluidFloodProtectionModule.hasMachineHint(empty));
        assertEquals(0, FluidFloodProtectionModule.signatureMask(empty, false));
        assertEquals(0, FluidFloodProtectionModule.signatureRedstoneSignals(empty));

        long packed = FluidFloodProtectionModule.packSignature(
                true, true, false, true, true, true, 5);
        assertTrue(FluidFloodProtectionModule.hasMachineHint(packed));
        assertEquals(5, FluidFloodProtectionModule.signatureRedstoneSignals(packed));
        assertEquals(1 | 2 | 4 | 16 | 32, FluidFloodProtectionModule.signatureMask(packed, false));

        FluidFloodProtectionModule.MachineTrack track =
                new FluidFloodProtectionModule.MachineTrack(5, 70, 5, BlockFace.EAST, 1, 1_000L);
        track.observe(6, 70, 5, BlockFace.EAST, 1, packed, true, 2_000L, 1_800_000_000L);
        assertEquals(1 | 2 | 4 | 16 | 32, track.recentSignatureMask());
    }
}
