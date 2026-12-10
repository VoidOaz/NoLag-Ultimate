package me.nolag.modules.redstone;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class RedstoneBlockKeyTest {

    @Test
    void roundTripsNegativeCoordinates() {
        long key = RedstoneBlockKey.packBlock(100, -64, -200);
        assertEquals(100, RedstoneBlockKey.blockX(key));
        assertEquals(-64, RedstoneBlockKey.blockY(key));
        assertEquals(-200, RedstoneBlockKey.blockZ(key));
    }

    @Test
    void roundTripsWorldHeightLimits() {
        for (int y : new int[]{-2032, -64, 0, 319, 2031}) {
            long key = RedstoneBlockKey.packBlock(-30_000_000, y, 30_000_000);
            assertEquals(-30_000_000, RedstoneBlockKey.blockX(key));
            assertEquals(y, RedstoneBlockKey.blockY(key));
            assertEquals(30_000_000, RedstoneBlockKey.blockZ(key));
        }
    }

    @Test
    void chunkKeyUsesFloorDivision() {
        long key = RedstoneBlockKey.packBlock(-1_000, 70, -1_000);
        assertEquals(RedstoneBlockKey.packChunk(-63, -63), RedstoneBlockKey.chunkFromBlockKey(key));
    }

    @Test
    void neighbouringBlocksDoNotCollide() {
        assertNotEquals(RedstoneBlockKey.packBlock(1, 64, 1), RedstoneBlockKey.packBlock(1, 65, 1));
        assertNotEquals(RedstoneBlockKey.packBlock(1, 64, 1), RedstoneBlockKey.packBlock(2, 64, 1));
        assertNotEquals(RedstoneBlockKey.packBlock(1, 64, 1), RedstoneBlockKey.packBlock(1, 64, 2));
    }
}
