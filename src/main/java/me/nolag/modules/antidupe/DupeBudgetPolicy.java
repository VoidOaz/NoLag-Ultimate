package me.nolag.modules.antidupe;

final class DupeBudgetPolicy {

    static final double CHUNK_BUDGET_HEADROOM = 0.15D;

    private DupeBudgetPolicy() {
    }

    static boolean exceedsItemBudget(long bytes, int maxBytes) {
        return maxBytes > 0 && bytes > maxBytes;
    }

    static boolean exceedsByDelta(long establishedBytes, long additionalBytes, int configuredMax) {
        return exceedsBudget(establishedBytes, additionalBytes, configuredMax);
    }

    static boolean exceedsTotal(long otherBytes, long updatedTotalBytes, int configuredMax) {
        return exceedsBudget(otherBytes, updatedTotalBytes, configuredMax);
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

    private static boolean exceedsBudget(long establishedBytes, long incomingBytes, int configuredMax) {
        if (configuredMax <= 0 || incomingBytes <= 0L) {
            return false;
        }
        long limit = limitFor(configuredMax);
        long remaining = limit - Math.max(0L, establishedBytes);
        return incomingBytes > remaining;
    }
}