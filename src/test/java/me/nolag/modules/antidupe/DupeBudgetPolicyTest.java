package me.nolag.modules.antidupe;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DupeBudgetPolicyTest {

    private static final int ONE_MEGABYTE = 1024 * 1024;

    @Test
    void emptyIncomingDataNeverBlocks() {
        assertFalse(DupeBudgetPolicy.exceedsByDelta(0L, 0L, ONE_MEGABYTE));
        assertFalse(DupeBudgetPolicy.exceedsByDelta(ONE_MEGABYTE, -5L, ONE_MEGABYTE));
    }

    @Test
    void disabledBudgetNeverBlocks() {
        assertFalse(DupeBudgetPolicy.exceedsByDelta(Long.MAX_VALUE / 2, ONE_MEGABYTE, 0));
        assertFalse(DupeBudgetPolicy.exceedsTotal(Long.MAX_VALUE / 2, ONE_MEGABYTE, 0));
    }

    @Test
    void legitimateContainerStaysBelowTheLimit() {
        assertFalse(DupeBudgetPolicy.exceedsByDelta(64 * 1024L, 8 * 1024L, ONE_MEGABYTE));
    }

    @Test
    void unknownChunkOnlyBlocksActuallyOversizedItems() {
        assertFalse(DupeBudgetPolicy.exceedsByDelta(0L, 64 * 1024L, ONE_MEGABYTE));
        assertTrue(DupeBudgetPolicy.exceedsByDelta(0L, 2L * ONE_MEGABYTE, ONE_MEGABYTE));
    }

    @Test
    void headroomKeepsATightChunkFromBeingRejected() {
        long established = ONE_MEGABYTE - 1024L;
        assertFalse(DupeBudgetPolicy.exceedsByDelta(established, 4 * 1024L, ONE_MEGABYTE));
        assertTrue(DupeBudgetPolicy.exceedsByDelta(established, 512 * 1024L, ONE_MEGABYTE));
    }

    @Test
    void alreadyOverBudgetChunkBlocksFurtherWrites() {
        assertTrue(DupeBudgetPolicy.exceedsByDelta(4L * ONE_MEGABYTE, 1L, ONE_MEGABYTE));
    }

    @Test
    void totalFormComparesTheResultingTotal() {
        assertFalse(DupeBudgetPolicy.exceedsTotal(0L, 0L, ONE_MEGABYTE));
        assertFalse(DupeBudgetPolicy.exceedsTotal(64 * 1024L, 8 * 1024L, ONE_MEGABYTE));
        assertTrue(DupeBudgetPolicy.exceedsTotal(4L * ONE_MEGABYTE, 1L, ONE_MEGABYTE));
        assertTrue(DupeBudgetPolicy.exceedsTotal(ONE_MEGABYTE, 512 * 1024L, ONE_MEGABYTE));
        assertFalse(DupeBudgetPolicy.exceedsTotal(ONE_MEGABYTE, 0L, ONE_MEGABYTE));
    }

    @Test
    void itemBudgetUsesStrictComparison() {
        assertFalse(DupeBudgetPolicy.exceedsItemBudget(100L, 100));
        assertTrue(DupeBudgetPolicy.exceedsItemBudget(101L, 100));
        assertFalse(DupeBudgetPolicy.exceedsItemBudget(Long.MAX_VALUE, 0));
    }

    @Test
    void containerCapAllowsExactlyTheConfiguredMaximum() {
        assertFalse(DupeBudgetPolicy.containerCapExceeded(256, 0, false, 256, 64));
        assertTrue(DupeBudgetPolicy.containerCapExceeded(257, 0, false, 256, 64));
        assertFalse(DupeBudgetPolicy.containerCapExceeded(10, 10, true, 256, 64));
        assertFalse(DupeBudgetPolicy.containerCapExceeded(64, 64, true, 256, 64));
        assertTrue(DupeBudgetPolicy.containerCapExceeded(64, 65, true, 256, 64));
        assertFalse(DupeBudgetPolicy.containerCapExceeded(64, 64, false, 256, 64));
    }

    @Test
    void itemSizeShardEnforcesEntryAndByteBudgets() {
        DupeProtectionModule.ItemSizeShard shard = new DupeProtectionModule.ItemSizeShard(4, 2048);
        long now = 1_000_000L;
        long future = now + 60_000_000L;

        shard.put("k1", 512, future, 900);
        shard.put("k2", 512, future, 900);
        assertEquals(2, shard.size());
        assertEquals(1800, shard.totalBytes());

        shard.put("k3", 512, future, 900);
        assertTrue(shard.totalBytes() <= 2048);
        assertNull(shard.get("k1", now));
        assertEquals(512, shard.get("k2", now));
        assertEquals(512, shard.get("k3", now));

        DupeProtectionModule.ItemSizeShard countBounded = new DupeProtectionModule.ItemSizeShard(2, 65536);
        countBounded.put("a", 10, future, 64);
        countBounded.put("b", 20, future, 64);
        countBounded.put("c", 30, future, 64);
        assertEquals(2, countBounded.size());
        assertNull(countBounded.get("a", now));
        assertEquals(30, countBounded.get("c", now));
    }

    @Test
    void itemSizeShardReclaimsBytesWhenPruningExpiredEntries() {
        DupeProtectionModule.ItemSizeShard shard = new DupeProtectionModule.ItemSizeShard(8, 8192);
        long now = 10_000_000L;

        shard.put("expired", 256, now - 1L, 400);
        shard.put("fresh", 512, now + 5_000L, 600);

        int pruned = shard.pruneExpired(now);
        assertEquals(1, pruned);
        assertEquals(1, shard.size());
        assertEquals(600, shard.totalBytes());
        assertNull(shard.get("expired", now));
        assertEquals(512, shard.get("fresh", now));
    }

    @Test
    void simpleEnchantMetaExcludesContainersCrossbowsAndEnchantedBooks() {
        assertFalse(DupeProtectionModule.isSimpleEnchantMeta(
                metaProxy(org.bukkit.inventory.meta.BlockStateMeta.class)));
        assertFalse(DupeProtectionModule.isSimpleEnchantMeta(
                metaProxy(org.bukkit.inventory.meta.BlockDataMeta.class)));
        assertFalse(DupeProtectionModule.isSimpleEnchantMeta(
                metaProxy(org.bukkit.inventory.meta.BundleMeta.class)));
        assertFalse(DupeProtectionModule.isSimpleEnchantMeta(
                metaProxy(org.bukkit.inventory.meta.CrossbowMeta.class)));
        assertFalse(DupeProtectionModule.isSimpleEnchantMeta(
                metaProxy(org.bukkit.inventory.meta.EnchantmentStorageMeta.class)));
        assertTrue(DupeProtectionModule.isSimpleEnchantMeta(
                metaProxy(org.bukkit.inventory.meta.ItemMeta.class)));
    }

    @SuppressWarnings("unchecked")
    private static <T extends org.bukkit.inventory.meta.ItemMeta> T metaProxy(Class<T> iface) {
        org.bukkit.persistence.PersistentDataContainer pdc =
                (org.bukkit.persistence.PersistentDataContainer) java.lang.reflect.Proxy.newProxyInstance(
                        iface.getClassLoader(),
                        new Class<?>[]{org.bukkit.persistence.PersistentDataContainer.class},
                        (proxy, method, args) -> {
                            if ("isEmpty".equals(method.getName())) return true;
                            if (method.getReturnType() == boolean.class) return false;
                            if (method.getReturnType() == int.class) return 0;
                            return null;
                        });
        return (T) java.lang.reflect.Proxy.newProxyInstance(
                iface.getClassLoader(),
                new Class<?>[]{iface},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getPersistentDataContainer".equals(name)) return pdc;
                    if ("getEnchants".equals(name)) return java.util.Map.of();
                    if (method.getReturnType() == boolean.class) return false;
                    if (method.getReturnType() == int.class) return 0;
                    return null;
                });
    }
}
