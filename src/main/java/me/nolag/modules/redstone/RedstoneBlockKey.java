package me.nolag.modules.redstone;

import java.util.UUID;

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
