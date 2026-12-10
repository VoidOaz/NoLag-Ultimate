package me.nolag.modules.mobstacker;

final class MobScanCursor {
    private MobScanCursor() {
    }

    static int startIndex(int currentOffset, int entityCount) {
        if (entityCount <= 0) {
            return 0;
        }
        return Math.floorMod(currentOffset, entityCount);
    }

    static int nextOffset(int startIndex, int inspected, int entityCount) {
        if (entityCount <= 0 || inspected <= 0) {
            return 0;
        }
        return (startIndex + inspected) % entityCount;
    }
}
