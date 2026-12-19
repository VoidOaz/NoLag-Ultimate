package me.nolag.modules.antidupe;

final class DupeBudgetPolicy {

    static final double CHUNK_BUDGET_HEADROOM = 0.15D;

    private DupeBudgetPolicy() {
    }

    static boolean exceedsItemBudget(long bytes, int maxBytes) {
        return maxBytes > 0 && bytes > maxBytes;
    }

    static boolean exceedsChunkBudget(long existingBytes, long incomingOrSliceBytes, int configuredMax) {
        if (configuredMax <= 0 || incomingOrSliceBytes <= 0L) {
            return false;
        }
        long limit = limitFor(configuredMax);
        long remaining = limit - Math.max(0L, existingBytes);
        return incomingOrSliceBytes > remaining;
    }

    static boolean containerCapExceeded(int containers, int shulkers, boolean placingShulker,
                                        int maxContainers, int maxShulkers) {
        return (maxContainers > 0 && containers > maxContainers)
                || (placingShulker && maxShulkers > 0 && shulkers > maxShulkers);
    }

    static long limitFor(int configuredMax) {
        long base = Math.max(0L, configuredMax);
        return base + (long) (base * CHUNK_BUDGET_HEADROOM);
    }
}