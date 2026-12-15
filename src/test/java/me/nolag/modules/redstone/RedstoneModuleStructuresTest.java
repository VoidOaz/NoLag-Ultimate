package me.nolag.modules.redstone;

import org.bukkit.Material;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedstoneModuleStructuresTest {

    @Test
    void suppressesPistonsConsistentlyWithMaterialsTable() {
        assertTrue(RedstoneMaterials.isSuppressible(Material.PISTON));
        assertTrue(RedstoneMaterials.isSuppressible(Material.STICKY_PISTON));
        assertTrue(RedstoneLagDetectorModule.isRedstoneSuppressible(Material.PISTON));
        assertTrue(RedstoneLagDetectorModule.isRedstoneSuppressible(Material.STICKY_PISTON));
        assertTrue(RedstoneMaterials.isSuppressible(Material.REDSTONE_WIRE));
        assertFalse(RedstoneMaterials.isSuppressible(Material.STONE));
    }

    @Test
    void assignsWeightsToModernRedstoneAndWoodenBlocks() {
        assertTrue(RedstoneMaterials.machineWeight(Material.matchMaterial("CRAFTER")) >= 2);
        assertTrue(RedstoneMaterials.machineWeight(Material.matchMaterial("COPPER_BULB")) >= 2);
        assertTrue(RedstoneMaterials.machineWeight(Material.matchMaterial("WAXED_OXIDIZED_COPPER_BULB")) >= 2);
        assertTrue(RedstoneMaterials.machineWeight(Material.matchMaterial("PALE_OAK_BUTTON")) >= 2);
        assertTrue(RedstoneMaterials.machineWeight(Material.matchMaterial("PALE_OAK_PRESSURE_PLATE")) >= 2);
        assertEquals(0, RedstoneMaterials.machineWeight(Material.STONE));
    }

    @Test
    void lruMapEvictsColdestEntryAndSupportsReinsertion() {
        RedstoneLagDetectorModule.LongLruMap<String> map = new RedstoneLagDetectorModule.LongLruMap<>(4);
        map.put(1L, "one");
        map.put(2L, "two");
        map.put(3L, "three");
        map.put(4L, "four");
        assertEquals("one", map.get(1L));
        map.put(5L, "five");

        assertEquals(4, map.size());
        assertNotNull(map.peek(1L));
        assertNull(map.peek(2L));
        assertNotNull(map.peek(3L));
        assertNotNull(map.peek(4L));
        assertNotNull(map.peek(5L));

        assertEquals("three", map.remove(3L));
        assertEquals(3, map.size());
        map.put(6L, "six");
        assertEquals(4, map.size());
        assertEquals("six", map.peek(6L));
    }

    @Test
    void lruMapTailPruneAndKeyFilterWorkAccurately() {
        RedstoneLagDetectorModule.LongLruMap<Integer> map = new RedstoneLagDetectorModule.LongLruMap<>(64);
        for (long i = 0; i < 40; i++) {
            map.put(i, (int) i);
        }
        map.pruneFromTail(20, (slot, val) -> val % 2 == 0);
        assertEquals(30, map.size());

        map.removeMatchingKeys(k -> k >= 30L);
        for (long k = 30L; k < 40L; k++) {
            assertNull(map.peek(k));
        }
    }

    @Test
    void longHashSetRespectsCapacityAndDeduplicates() {
        RedstoneLagDetectorModule.LongHashSet set = new RedstoneLagDetectorModule.LongHashSet(8, 4);
        assertTrue(set.add(10L));
        assertFalse(set.add(10L));
        assertTrue(set.add(20L));
        assertTrue(set.add(30L));
        assertTrue(set.add(40L));
        assertFalse(set.add(50L));
        assertEquals(4, set.size());
        set.clear();
        assertEquals(0, set.size());
        assertTrue(set.add(50L));
    }

    @Test
    void recoveryRingDeduplicatesAndCollectsExpiredFreezes() {
        RedstoneLagDetectorModule.WorldState state = new RedstoneLagDetectorModule.WorldState();
        long keyA = RedstoneBlockKey.packBlock(10, 64, 10);
        long keyB = RedstoneBlockKey.packBlock(12, 64, 12);

        state.recordFreeze(keyA, 1_000L);
        state.recordFreeze(keyA, 1_000L);
        state.recordFreeze(keyB, 5_000L);

        state.collectExpiredFreezes(2_000L);
        assertEquals(1, state.activeFreezes.size());
        assertEquals(1, state.recoveryQueue.size());

        long[] firstBatch = state.recoveryQueue.drain(8);
        assertEquals(1, firstBatch.length);
        assertEquals(keyA, firstBatch[0]);

        state.collectAllActiveFreezes();
        assertEquals(0, state.activeFreezes.size());
        long[] secondBatch = state.recoveryQueue.drain(8);
        assertEquals(1, secondBatch.length);
        assertEquals(keyB, secondBatch[0]);
    }

    @Test
    void recoveryRingGrowsBeyondInitialCapacityWithoutDroppingEntries() {
        RedstoneLagDetectorModule.RecoveryRing ring =
                new RedstoneLagDetectorModule.RecoveryRing(512, 4096);
        int inserted = 1200;
        for (int i = 0; i < inserted; i++) {
            ring.add(RedstoneBlockKey.packBlock(i, 64, i * 2));
        }
        assertEquals(inserted, ring.size());
        assertTrue(ring.capacity() >= inserted);

        long[] drained = ring.drain(inserted);
        assertEquals(inserted, drained.length);
        assertEquals(RedstoneBlockKey.packBlock(0, 64, 0), drained[0]);
        assertEquals(RedstoneBlockKey.packBlock(inserted - 1, 64, (inserted - 1) * 2),
                drained[inserted - 1]);
        assertEquals(0, ring.size());
    }

    @Test
    void worldStateChunkCacheStaysBoundedAtCapacity() {
        RedstoneLagDetectorModule.WorldState state = new RedstoneLagDetectorModule.WorldState();
        for (int i = 0; i < 8_020; i++) {
            state.chunks.put(RedstoneBlockKey.packChunk(i, i), new RedstoneLagDetectorModule.ChunkHeat());
        }
        assertEquals(8_000, state.chunks.size());
        assertNull(state.chunks.peek(RedstoneBlockKey.packChunk(0, 0)));
        assertNotNull(state.chunks.peek(RedstoneBlockKey.packChunk(8_019, 8_019)));
    }

    @Test
    void longLongLruMapSupportsPrimitivePutPromotionEvictionAndFiltering() {
        RedstoneLagDetectorModule.LongLongLruMap map = new RedstoneLagDetectorModule.LongLongLruMap(4);
        map.put(1L, 100L);
        map.put(2L, 200L);
        map.put(3L, 300L);
        map.put(4L, 400L);
        map.put(1L, 101L);
        map.put(5L, 500L);

        assertEquals(4, map.size());
        assertEquals(101L, map.peekOrDefault(1L, -1L));
        assertEquals(-1L, map.peekOrDefault(2L, -1L));
        assertEquals(500L, map.peekOrDefault(5L, -1L));

        assertTrue(map.remove(3L));
        assertFalse(map.remove(3L));
        assertEquals(3, map.size());

        map.pruneAll((slot, val) -> val < 450L);
        assertEquals(1, map.size());
        assertEquals(500L, map.peekOrDefault(5L, -1L));

        map.removeMatchingKeys(key -> key == 5L);
        assertTrue(map.isEmpty());
    }
}
