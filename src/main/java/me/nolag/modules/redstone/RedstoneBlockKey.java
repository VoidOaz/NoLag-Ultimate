package me.nolag.modules.redstone;

import java.util.UUID;

/**
 * Packs block and chunk coordinates into single {@code long} map keys.
 *
 * <p>Block layout, from the most significant bit: 26 bits of {@code x}, 12 bits of {@code y},
 * 26 bits of {@code z}. That covers every coordinate a Minecraft world can use (|x|, |z| < 33M,
 * y in -2048..2047) with no collisions. Chunk layout: {@code x} in the high 32 bits and {@code z}
 * in the low 32 bits.</p>
 *
 * <p>The accessors sign-extend the packed fields, so a negative {@code y} (for example -64) comes
 * back as -64 instead of 4032.</p>
 */
public final class RedstoneBlockKey {

    private RedstoneBlockKey() {
    }

    static long packBlock(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38)
                | ((long) (y & 0xFFF) << 26)
                | (z & 0x3FFFFFFL);
    }

    static long packChunk(int x, int z) {
        return ((long) x << 32) ^ (z & 0xFFFFFFFFL);
    }

    static long chunkFromBlockKey(long packed) {
        return packChunk(blockX(packed) >> 4, blockZ(packed) >> 4);
    }

    static int blockX(long packed) {
        return (int) (packed >> 38);
    }

    static int blockY(long packed) {
        return (int) ((packed << 26) >> 52);
    }

    static int blockZ(long packed) {
        return (int) ((packed << 38) >> 38);
    }

    /**
     * World-scoped block key for maps that store more than one world. The hash reuses the packed
     * coordinates, so two modules cannot disagree about which block a key means.
     */
    public record WorldBlock(UUID worldId, int x, int y, int z) {
        public WorldBlock {
            if (worldId == null) {
                throw new IllegalArgumentException("worldId cannot be null");
            }
        }

        @Override
        public int hashCode() {
            return 31 * worldId.hashCode() + Long.hashCode(packBlock(x, y, z));
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            return other instanceof WorldBlock block
                    && x == block.x && y == block.y && z == block.z
                    && worldId.equals(block.worldId);
        }
    }
}
