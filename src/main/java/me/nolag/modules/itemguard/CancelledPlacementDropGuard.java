package me.nolag.modules.itemguard;

import me.nolag.NoLag;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

public final class CancelledPlacementDropGuard implements Listener {

    private static final long PENDING_LIFETIME_NANOS = 150_000_000L;
    private static final int MAX_PENDING_RECORDS = 128;
    private static final double HORIZONTAL_RADIUS = 0.85D;
    private static final double MIN_VERTICAL_OFFSET = -0.35D;
    private static final double MAX_VERTICAL_OFFSET = 1.25D;

    private record Settings(boolean enabled, boolean logBlockedAttempts) { }

    private record PendingPlacement(UUID playerId, UUID worldId, int blockX, int blockY, int blockZ,
                                    ItemStack placedItem, long expiresAtNanos) { }

    private final NoLag plugin;
    private final Object pendingLock = new Object();
    private final ArrayDeque<PendingPlacement> pendingPlacements = new ArrayDeque<>(MAX_PENDING_RECORDS);
    private final AtomicLong blockedDrops = new AtomicLong();
    private volatile Settings settings = new Settings(false, false);

    public CancelledPlacementDropGuard(NoLag plugin) {
        this.plugin = plugin;
        reload();
    }

    public void reload() {
        boolean enabled = plugin.getConfig().getBoolean("features.cancelled-placement-drop-guard.enabled", false);
        boolean logBlockedAttempts = plugin.getConfig().getBoolean("features.cancelled-placement-drop-guard.log-blocked-attempts", false);
        settings = new Settings(enabled, logBlockedAttempts);

        synchronized (pendingLock) {
            pruneExpired(System.nanoTime());
        }
    }

    public void stop() {
        settings = new Settings(false, false);
        HandlerList.unregisterAll(this);
        synchronized (pendingLock) {
            pendingPlacements.clear();
        }
    }

    public int trimCaches() {
        synchronized (pendingLock) {
            return pruneExpired(System.nanoTime());
        }
    }

    public boolean isEnabled() {
        return settings.enabled();
    }

    public long getBlockedDrops() {
        return blockedDrops.get();
    }

    public void resetStatistics() {
        blockedDrops.set(0L);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onBlockPlace(BlockPlaceEvent event) {
        if (!settings.enabled() || !event.isCancelled()) {
            return;
        }

        ItemStack heldItem = event.getItemInHand();
        if (heldItem == null || heldItem.getType().isAir() || !heldItem.getType().isBlock()) {
            return;
        }

        var block = event.getBlockPlaced();
        ItemStack recordedItem = heldItem.clone();
        recordedItem.setAmount(1);
        PendingPlacement pending = new PendingPlacement(
                event.getPlayer().getUniqueId(),
                block.getWorld().getUID(),
                block.getX(),
                block.getY(),
                block.getZ(),
                recordedItem,
                System.nanoTime() + PENDING_LIFETIME_NANOS
        );

        synchronized (pendingLock) {
            pruneExpired(System.nanoTime());
            while (pendingPlacements.size() >= MAX_PENDING_RECORDS) {
                pendingPlacements.removeFirst();
            }
            pendingPlacements.addLast(pending);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onItemSpawn(ItemSpawnEvent event) {
        if (!settings.enabled()) {
            return;
        }

        var entity = event.getEntity();
        ItemStack spawnedStack = entity.getItemStack();
        if (spawnedStack == null || spawnedStack.getType().isAir()) {
            return;
        }

        var location = entity.getLocation();
        var world = location.getWorld();
        if (world == null) {
            return;
        }

        UUID worldId = world.getUID();
        UUID throwerId = entity.getThrower();
        if (throwerId == null) {
            return;
        }
        double x = location.getX();
        double y = location.getY();
        double z = location.getZ();
        ItemStack spawnedItemKey = spawnedStack.clone();
        spawnedItemKey.setAmount(1);
        boolean matched = false;

        synchronized (pendingLock) {
            pruneExpired(System.nanoTime());
            Iterator<PendingPlacement> iterator = pendingPlacements.iterator();
            while (iterator.hasNext()) {
                PendingPlacement pending = iterator.next();
                if (!pending.worldId().equals(worldId)
                        || !pending.playerId().equals(throwerId)
                        || !isNearPlacement(pending, x, y, z)
                        || !pending.placedItem().isSimilar(spawnedItemKey)) {
                    continue;
                }

                iterator.remove();
                matched = true;
                break;
            }
        }

        if (!matched || !settings.enabled()) {
            return;
        }

        event.setCancelled(true);
        long total = blockedDrops.incrementAndGet();
        Settings currentSettings = settings;
        if (currentSettings.enabled() && currentSettings.logBlockedAttempts()
                && (total == 1L || total % 25L == 0L)) {
            plugin.getLogger().info("Blocked an item drop associated with a cancelled block placement. Total blocked: " + total);
        }
    }

    private boolean isNearPlacement(PendingPlacement pending, double x, double y, double z) {
        double centerX = pending.blockX() + 0.5D;
        double centerY = pending.blockY() + 0.5D;
        double centerZ = pending.blockZ() + 0.5D;
        return Math.abs(x - centerX) <= HORIZONTAL_RADIUS
                && y - centerY >= MIN_VERTICAL_OFFSET
                && y - centerY <= MAX_VERTICAL_OFFSET
                && Math.abs(z - centerZ) <= HORIZONTAL_RADIUS;
    }

    private int pruneExpired(long now) {
        int removed = 0;
        Iterator<PendingPlacement> iterator = pendingPlacements.iterator();
        while (iterator.hasNext()) {
            PendingPlacement pending = iterator.next();
            if (now - pending.expiresAtNanos() >= 0L) {
                iterator.remove();
                removed++;
            }
        }
        return removed;
    }
}
