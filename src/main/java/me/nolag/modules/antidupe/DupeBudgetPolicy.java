package me.nolag.modules.antidupe;

final class DupeBudgetPolicy {

    static final double CHUNK_BUDGET_HEADROOM = 0.15D;

    private DupeBudgetPolicy() {
    }

    static boolean exceedsItemBudget(long bytes, int maxBytes) {
        return maxBytes > 0 && bytes > maxBytes;
    }

    static boolean exceedsByDelta(long establishedBytes, long additionalBytes, int configuredMax) {
        if (configuredMax <= 0 || additionalBytes <= 0L) {
            return false;
        }
        return exceedsLimit(establishedBytes, additionalBytes, limitFor(configuredMax));
    }

    static boolean exceedsTotal(long establishedBytes, long updatedTotalBytes, int configuredMax) {
        if (configuredMax <= 0 || updatedTotalBytes <= 0L) {
            return false;
        }
        return exceedsLimit(establishedBytes, updatedTotalBytes, limitFor(configuredMax));
    }

    static boolean containerCapExceeded(int containers, int shulkers, boolean placingShulker,
                                        int maxContainers, int maxShulkers) {
        return (maxContainers > 0 && containers > maxContainers)
                || (placingShulker && maxShulkers > 0 && shulkers > maxShulkers);
    }

    private static long limitFor(int configuredMax) {
        return configuredMax + (long) (configuredMax * CHUNK_BUDGET_HEADROOM);
    }

    private static boolean exceedsLimit(long establishedBytes, long incomingBytes, long limit) {
        if (establishedBytes <= 0L) {
            return incomingBytes > limit;
        }
        if (establishedBytes >= limit) {
            return true;
        }
        return incomingBytes > limit - establishedBytes;
    }
}
