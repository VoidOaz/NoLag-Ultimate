package me.nolag.modules.item;

import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;
import me.nolag.NoLag;
import me.nolag.config.FeatureFlags;
import me.nolag.platform.SchedulerAdapter.TaskHandle;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;

import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ItemStackerModule implements Listener {

    private static final int MAX_SCHEDULED_MERGES_PER_WINDOW = 12;
    private static final long WINDOW_NANOS = 50_000_000L;
    private static final int MAX_NEARBY_ENTITIES = 32;
    private static final int MAX_CHUNK_ENTITIES_INSPECTED = 256;
    private static final int MAX_RETRY_QUEUE_SIZE = 512;
    private static final double MERGE_RADIUS = 2.0D;
    private static final double MERGE_RADIUS_SQ = MERGE_RADIUS * MERGE_RADIUS;

    private final NoLag plugin;
    private final NamespacedKey expireKey;
    private final Set<UUID> pendingMerges = ConcurrentHashMap.newKeySet();
    private final Queue<UUID> retryQueue = new ConcurrentLinkedQueue<>();
    private final Set<UUID> retryQueuedIds = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean retryDrainScheduled = new AtomicBoolean();

    private volatile boolean enabled = true;
    private TaskHandle retryDrainTask;
    private long mergeWindowStartNanos;
    private int scheduledMergesInWindow;

    public ItemStackerModule(NoLag plugin) {
        this.plugin = plugin;
        this.expireKey = new NamespacedKey(plugin, "item_expire_at");
        reload();
    }

    public synchronized void reload() {
        enabled = FeatureFlags.itemStackerEnabled(plugin.getConfig())
                && !plugin.getSchedulerAdapter().isFolia();
        if (!enabled) {
            stop();
        }
    }

    public synchronized void stop() {
        enabled = false;
        if (retryDrainTask != null) {
            retryDrainTask.cancel();
            retryDrainTask = null;
        }
        pendingMerges.clear();
        retryQueue.clear();
        retryQueuedIds.clear();
        retryDrainScheduled.set(false);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onItemSpawn(ItemSpawnEvent event) {
        if (!enabled || shouldPauseMerging()) {
            return;
        }

        Item item = event.getEntity();
        if (!isUsableItem(item)) {
            return;
        }

        UUID itemId = item.getUniqueId();
        if (!pendingMerges.add(itemId)) {
            return;
        }
        if (!acquireScheduleSlot()) {
            if (!enqueueRetry(itemId)) {
                pendingMerges.remove(itemId);
            }
            return;
        }

        scheduleEntityMerge(item, itemId);
    }

    private void scheduleEntityMerge(Item item, UUID itemId) {
        TaskHandle task = plugin.getSchedulerAdapter().runEntityLater(item, () -> {
            try {
                mergeSpawnedItem(item);
            } finally {
                pendingMerges.remove(itemId);
            }
        }, () -> pendingMerges.remove(itemId), 1L);

        if (task == null || task.isCancelled()) {
            pendingMerges.remove(itemId);
        }
    }

    private boolean enqueueRetry(UUID itemId) {
        if (retryQueuedIds.size() >= MAX_RETRY_QUEUE_SIZE || !retryQueuedIds.add(itemId)) {
            return false;
        }
        retryQueue.offer(itemId);
        scheduleRetryDrain();
        return true;
    }

    private synchronized void scheduleRetryDrain() {
        if (!enabled || !retryDrainScheduled.compareAndSet(false, true)) {
            return;
        }
        TaskHandle handle = plugin.getSchedulerAdapter().runGlobalLater(this::drainRetryQueue, 2L);
        if (handle == null || handle.isCancelled()) {
            retryDrainScheduled.set(false);
            retryDrainTask = null;
        } else {
            retryDrainTask = handle;
        }
    }

    private void drainRetryQueue() {
        retryDrainScheduled.set(false);
        if (!enabled) {
            retryQueue.clear();
            retryQueuedIds.clear();
            pendingMerges.clear();
            return;
        }
        if (shouldPauseMerging()) {
            if (!retryQueue.isEmpty()) {
                scheduleRetryDrain();
            }
            return;
        }

        int processed = 0;
        while (processed < MAX_SCHEDULED_MERGES_PER_WINDOW) {
            UUID itemId = retryQueue.poll();
            if (itemId == null) {
                break;
            }
            retryQueuedIds.remove(itemId);
            Entity entity = Bukkit.getEntity(itemId);
            if (!(entity instanceof Item item) || !canReceive(item)) {
                pendingMerges.remove(itemId);
                continue;
            }
            if (!acquireScheduleSlot()) {
                if (!enqueueRetry(itemId)) {
                    pendingMerges.remove(itemId);
                }
                break;
            }
            processed++;
            scheduleEntityMerge(item, itemId);
        }

        if (!retryQueue.isEmpty()) {
            scheduleRetryDrain();
        }
    }

    private synchronized boolean acquireScheduleSlot() {
        long now = System.nanoTime();
        if (now - mergeWindowStartNanos >= WINDOW_NANOS || now < mergeWindowStartNanos) {
            mergeWindowStartNanos = now;
            scheduledMergesInWindow = 0;
        }
        if (scheduledMergesInWindow >= MAX_SCHEDULED_MERGES_PER_WINDOW) {
            return false;
        }
        scheduledMergesInWindow++;
        return true;
    }

    private boolean shouldPauseMerging() {
        if (plugin.getWorldModule() != null && plugin.getWorldModule().shouldPauseBackgroundWork()) {
            return true;
        }
        var monitor = plugin.getTPSMonitor();
        if (monitor == null) {
            // The module can be loaded before the monitor exists; merging must not fail then.
            return false;
        }
        double tps = monitor.getTPS();
        double mspt = monitor.getMSPT();
        return (Double.isFinite(tps) && tps < 16.0D)
                || (Double.isFinite(mspt) && mspt >= 45.0D);
    }

    private boolean isUsableItem(Item item) {
        if (item == null || !item.isValid() || item.isDead()) {
            return false;
        }
        ItemStack stack = item.getItemStack();
        return stack != null && !stack.getType().isAir() && stack.getMaxStackSize() > 1
                && stack.getAmount() > 0;
    }

    private boolean canReceive(Item item) {
        if (!isUsableItem(item) || item.getPickupDelay() > 1_000) {
            return false;
        }
        ItemStack stack = item.getItemStack();
        return stack.getAmount() < stack.getMaxStackSize();
    }

    public void mergeSpawnedItem(Item spawned) {
        if (!enabled || shouldPauseMerging() || !canReceive(spawned)) {
            return;
        }

        World world = spawned.getWorld();
        Location spawnedLoc = spawned.getLocation();
        double sx = spawnedLoc.getX();
        double sy = spawnedLoc.getY();
        double sz = spawnedLoc.getZ();
        int minChunkX = (int) Math.floor(sx - MERGE_RADIUS) >> 4;
        int maxChunkX = (int) Math.floor(sx + MERGE_RADIUS) >> 4;
        int minChunkZ = (int) Math.floor(sz - MERGE_RADIUS) >> 4;
        int maxChunkZ = (int) Math.floor(sz + MERGE_RADIUS) >> 4;

        Location otherLoc = new Location(world, 0.0D, 0.0D, 0.0D);
        int examinedItems = 0;
        int examinedEntities = 0;

        for (int cx = minChunkX; cx <= maxChunkX; cx++) {
            for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
                if (!world.isChunkLoaded(cx, cz)) {
                    continue;
                }
                Chunk chunk = world.getChunkAt(cx, cz);
                if (!chunk.isEntitiesLoaded()) {
                    continue;
                }

                for (Entity nearby : chunk.getEntities()) {
                    if (examinedItems >= MAX_NEARBY_ENTITIES
                            || examinedEntities >= MAX_CHUNK_ENTITIES_INSPECTED
                            || !enabled || !canReceive(spawned)) {
                        return;
                    }
                    examinedEntities++;
                    if (!(nearby instanceof Item other) || other == spawned || !canReceive(other)) {
                        continue;
                    }
                    examinedItems++;
                    other.getLocation(otherLoc);
                    double dx = sx - otherLoc.getX();
                    double dy = sy - otherLoc.getY();
                    double dz = sz - otherLoc.getZ();
                    if (dx * dx + dy * dy + dz * dz > MERGE_RADIUS_SQ || !sameOwnership(spawned, other)) {
                        continue;
                    }

                    ItemStack spawnedStack = spawned.getItemStack();
                    ItemStack otherStack = other.getItemStack();
                    if (!spawnedStack.isSimilar(otherStack)) {
                        continue;
                    }

                    merge(other, spawned);
                    if (!canReceive(spawned)) {
                        return;
                    }
                }
            }
        }
    }

    private void merge(Item source, Item target) {
        if (!enabled || source == target || !isUsableItem(source) || !canReceive(target)
                || !sameOwnership(source, target)
                || source.getLocation().distanceSquared(target.getLocation()) > MERGE_RADIUS_SQ) {
            return;
        }

        ItemStack sourceStack = source.getItemStack();
        ItemStack targetStack = target.getItemStack();
        if (!sourceStack.isSimilar(targetStack)) {
            return;
        }
        int capacity = targetStack.getMaxStackSize() - targetStack.getAmount();
        if (Math.min(capacity, sourceStack.getAmount()) <= 0) {
            return;
        }

        if (!enabled || !isUsableItem(source)
                || !canReceive(target) || !sameOwnership(source, target)
                || source == target || source.getWorld() != target.getWorld()
                || source.getLocation().distanceSquared(target.getLocation()) > MERGE_RADIUS_SQ) {
            return;
        }

        sourceStack = source.getItemStack();
        targetStack = target.getItemStack();
        if (!sourceStack.isSimilar(targetStack)) {
            return;
        }

        capacity = targetStack.getMaxStackSize() - targetStack.getAmount();
        int moved = Math.min(capacity, sourceStack.getAmount());
        if (moved <= 0) {
            return;
        }

        long expiry = mergedExpiry(source, target);
        int pickupDelay = Math.max(source.getPickupDelay(), target.getPickupDelay());
        int livedTicks = Math.max(1, Math.min(source.getTicksLived(), target.getTicksLived()));

        targetStack.setAmount(targetStack.getAmount() + moved);
        sourceStack.setAmount(sourceStack.getAmount() - moved);

        target.setItemStack(targetStack);
        target.setPickupDelay(pickupDelay);
        target.setTicksLived(livedTicks);
        writeExpiry(target, expiry);

        if (sourceStack.getAmount() <= 0) {
            if (plugin.getItemExpiryModule() != null) {
                plugin.getItemExpiryModule().unregisterItem(source.getUniqueId());
            }
            source.remove();
            return;
        }

        source.setItemStack(sourceStack);
        source.setPickupDelay(pickupDelay);
        source.setTicksLived(livedTicks);
        writeExpiry(source, expiry);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityRemoved(EntityRemoveFromWorldEvent event) {
        if (event.getEntity() instanceof Item item) {
            UUID itemId = item.getUniqueId();
            pendingMerges.remove(itemId);
            retryQueuedIds.remove(itemId);
        }
    }

    public boolean isEnabled() {
        return enabled && !plugin.getSchedulerAdapter().isFolia();
    }

    private boolean sameOwnership(Item first, Item second) {
        return first.getWorld() == second.getWorld()
                && Objects.equals(first.getOwner(), second.getOwner())
                && Objects.equals(first.getThrower(), second.getThrower())
                && first.getPickupDelay() <= 1_000
                && second.getPickupDelay() <= 1_000;
    }

    private long mergedExpiry(Item source, Item target) {
        long now = System.currentTimeMillis();
        long lifetime = plugin.getItemExpiryModule() != null
                ? plugin.getItemExpiryModule().getConfiguredLifetimeMillis()
                : ItemExpiryModule.DEFAULT_LIFETIME_SECONDS * 1_000L;
        long fallback = now > Long.MAX_VALUE - lifetime ? Long.MAX_VALUE : now + lifetime;
        return Math.max(readExpiry(source, fallback), readExpiry(target, fallback));
    }

    private long readExpiry(Item item, long fallback) {
        Long expiry = item.getPersistentDataContainer().get(expireKey, PersistentDataType.LONG);
        return expiry == null || expiry <= 0L ? fallback : expiry;
    }

    private void writeExpiry(Item item, long expiry) {
        item.getPersistentDataContainer().set(expireKey, PersistentDataType.LONG, expiry);
        if (plugin.getItemExpiryModule() != null) {
            plugin.getItemExpiryModule().updateExpiry(item, expiry);
        }
    }
}
