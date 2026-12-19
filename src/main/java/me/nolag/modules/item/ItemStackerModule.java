package me.nolag.modules.item;

import me.nolag.NoLag;
import me.nolag.config.FeatureFlags;
import me.nolag.platform.SchedulerAdapter.TaskHandle;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.ItemMergeEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.inventory.ItemStack;

import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ItemStackerModule implements Listener {

    private static final int MAX_SCHEDULED_MERGES_PER_WINDOW = 8;
    private static final long WINDOW_NANOS = 50_000_000L;
    private static final int MAX_NEARBY_ENTITIES = 32;
    private static final int MAX_CHUNK_ENTITIES_INSPECTED = 256;
    private static final int MAX_CHUNKS_SCANNED_PER_TICK = 12;
    private static final int MAX_ENTITIES_SCANNED_PER_TICK = 512;
    private static final long MERGE_SLICE_BUDGET_NANOS = 200_000L;
    private static final long TICK_NANOS = 50_000_000L;
    private static final int MAX_RETRY_QUEUE_SIZE = 512;
    private static final double MERGE_RADIUS = 2.0D;
    private static final double MERGE_RADIUS_SQ = MERGE_RADIUS * MERGE_RADIUS;

    private final NoLag plugin;
    private final Set<UUID> pendingMerges = ConcurrentHashMap.newKeySet();
    private final Queue<UUID> retryQueue = new ConcurrentLinkedQueue<>();
    private final Set<UUID> retryQueuedIds = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean retryDrainScheduled = new AtomicBoolean();
    private final Object scanBudgetLock = new Object();

    private volatile boolean enabled = true;
    private TaskHandle retryDrainTask;
    private long mergeWindowStartNanos;
    private int scheduledMergesInWindow;
    private long activeScanTick = Long.MIN_VALUE;
    private int chunksScannedInTick;
    private int entitiesScannedInTick;

    public ItemStackerModule(NoLag plugin) {
        this.plugin = plugin;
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
        synchronized (scanBudgetLock) {
            activeScanTick = Long.MIN_VALUE;
            chunksScannedInTick = 0;
            entitiesScannedInTick = 0;
        }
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
            boolean requeued = false;
            try {
                boolean completed = mergeSpawnedItemInternal(item);
                if (!completed && enabled && canReceive(item)) {
                    requeued = enqueueRetry(itemId);
                }
            } finally {
                if (!requeued) {
                    pendingMerges.remove(itemId);
                }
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
        if (shouldPauseMerging() || !hasRemainingTickScanBudget()) {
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

    private long currentTickBucket() {
        try {
            if (Bukkit.getServer() != null) {
                return Bukkit.getCurrentTick();
            }
        } catch (RuntimeException | LinkageError ignored) {
        }
        return System.nanoTime() / TICK_NANOS;
    }

    private void rollTickScanBudgetIfNeeded(long tickBucket) {
        if (tickBucket != activeScanTick) {
            activeScanTick = tickBucket;
            chunksScannedInTick = 0;
            entitiesScannedInTick = 0;
        }
    }

    private boolean hasRemainingTickScanBudget() {
        long tickBucket = currentTickBucket();
        synchronized (scanBudgetLock) {
            rollTickScanBudgetIfNeeded(tickBucket);
            return canScanAnotherChunk(chunksScannedInTick, entitiesScannedInTick);
        }
    }

    private boolean tryReserveTickChunkScan() {
        long tickBucket = currentTickBucket();
        synchronized (scanBudgetLock) {
            rollTickScanBudgetIfNeeded(tickBucket);
            if (!canScanAnotherChunk(chunksScannedInTick, entitiesScannedInTick)) {
                return false;
            }
            chunksScannedInTick++;
            return true;
        }
    }

    private void recordTickEntitiesScanned(int count) {
        if (count <= 0) {
            return;
        }
        long tickBucket = currentTickBucket();
        synchronized (scanBudgetLock) {
            rollTickScanBudgetIfNeeded(tickBucket);
            entitiesScannedInTick = Math.min(Integer.MAX_VALUE, entitiesScannedInTick + count);
        }
    }

    private int remainingTickEntityBudget() {
        long tickBucket = currentTickBucket();
        synchronized (scanBudgetLock) {
            rollTickScanBudgetIfNeeded(tickBucket);
            return Math.max(0, MAX_ENTITIES_SCANNED_PER_TICK - entitiesScannedInTick);
        }
    }

    static boolean canScanAnotherChunk(int chunksScanned, int entitiesScanned) {
        return chunksScanned < MAX_CHUNKS_SCANNED_PER_TICK
                && entitiesScanned < MAX_ENTITIES_SCANNED_PER_TICK;
    }

    private boolean shouldPauseMerging() {
        if (plugin.getWorldModule() != null && plugin.getWorldModule().shouldPauseBackgroundWork()) {
            return true;
        }
        var monitor = plugin.getTPSMonitor();
        if (monitor == null) {
            return false;
        }
        double tps = monitor.getTPS();
        double mspt = monitor.getMSPT();
        return (Double.isFinite(tps) && tps < 16.0D)
                || (Double.isFinite(mspt) && mspt >= 45.0D);
    }

    private boolean isUsableItem(Item item) {
        if (!item.isValid() || item.isDead()) {
            return false;
        }
        ItemStack stack = item.getItemStack();
        return !stack.getType().isAir() && stack.getMaxStackSize() > 1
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
        mergeSpawnedItemInternal(spawned);
    }

    private boolean mergeSpawnedItemInternal(Item spawned) {
        if (!enabled || shouldPauseMerging() || !canReceive(spawned)) {
            return true;
        }

        World world = spawned.getWorld();
        Location spawnedLoc = spawned.getLocation();
        double sx = spawnedLoc.getX();
        double sy = spawnedLoc.getY();
        double sz = spawnedLoc.getZ();
        int originChunkX = (int) Math.floor(sx) >> 4;
        int originChunkZ = (int) Math.floor(sz) >> 4;
        int minChunkX = (int) Math.floor(sx - MERGE_RADIUS) >> 4;
        int maxChunkX = (int) Math.floor(sx + MERGE_RADIUS) >> 4;
        int minChunkZ = (int) Math.floor(sz - MERGE_RADIUS) >> 4;
        int maxChunkZ = (int) Math.floor(sz + MERGE_RADIUS) >> 4;

        Location otherLoc = new Location(world, 0.0D, 0.0D, 0.0D);
        int[] examined = {0, 0};
        long deadlineNanos = System.nanoTime() + MERGE_SLICE_BUDGET_NANOS;
        org.bukkit.Material spawnedType = spawned.getItemStack().getType();

        ScanOutcome centerOutcome = scanChunkForMerge(
                world, originChunkX, originChunkZ, spawned, spawnedType,
                sx, sy, sz, otherLoc, examined, deadlineNanos);
        if (centerOutcome == ScanOutcome.COMPLETED) {
            return true;
        }
        if (centerOutcome == ScanOutcome.BUDGET_EXHAUSTED) {
            return false;
        }

        for (int cx = minChunkX; cx <= maxChunkX; cx++) {
            for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
                if (cx == originChunkX && cz == originChunkZ) {
                    continue;
                }
                ScanOutcome outcome = scanChunkForMerge(
                        world, cx, cz, spawned, spawnedType,
                        sx, sy, sz, otherLoc, examined, deadlineNanos);
                if (outcome == ScanOutcome.COMPLETED) {
                    return true;
                }
                if (outcome == ScanOutcome.BUDGET_EXHAUSTED) {
                    return false;
                }
            }
        }
        return true;
    }

    private ScanOutcome scanChunkForMerge(World world, int chunkX, int chunkZ, Item spawned,
                                          org.bukkit.Material spawnedType, double sx, double sy, double sz,
                                          Location otherLoc, int[] examined, long deadlineNanos) {
        if (System.nanoTime() >= deadlineNanos) {
            return ScanOutcome.BUDGET_EXHAUSTED;
        }
        if (!world.isChunkLoaded(chunkX, chunkZ)) {
            return ScanOutcome.CONTINUE;
        }
        Chunk chunk = world.getChunkAt(chunkX, chunkZ);
        if (!chunk.isEntitiesLoaded()) {
            return ScanOutcome.CONTINUE;
        }
        if (!tryReserveTickChunkScan()) {
            return ScanOutcome.BUDGET_EXHAUSTED;
        }

        int allowedTickEntities = remainingTickEntityBudget();
        if (allowedTickEntities <= 0) {
            return ScanOutcome.BUDGET_EXHAUSTED;
        }

        Entity[] entities = chunk.getEntities();
        int inspectedThisChunk = 0;
        try {
            for (Entity nearby : entities) {
                if (!enabled || !canReceive(spawned)) {
                    return ScanOutcome.COMPLETED;
                }
                if (examined[0] >= MAX_NEARBY_ENTITIES
                        || examined[1] >= MAX_CHUNK_ENTITIES_INSPECTED
                        || inspectedThisChunk >= allowedTickEntities
                        || System.nanoTime() >= deadlineNanos) {
                    return ScanOutcome.BUDGET_EXHAUSTED;
                }
                examined[1]++;
                inspectedThisChunk++;
                if (!(nearby instanceof Item other) || other == spawned || !canReceive(other)) {
                    continue;
                }
                ItemStack otherStack = other.getItemStack();
                if (otherStack.getType() != spawnedType) {
                    continue;
                }
                examined[0]++;
                other.getLocation(otherLoc);
                double dx = sx - otherLoc.getX();
                double dy = sy - otherLoc.getY();
                double dz = sz - otherLoc.getZ();
                if (dx * dx + dy * dy + dz * dz > MERGE_RADIUS_SQ || !sameOwnership(spawned, other)) {
                    continue;
                }

                ItemStack spawnedStack = spawned.getItemStack();
                if (!spawnedStack.isSimilar(otherStack)) {
                    continue;
                }

                merge(other, spawned);
                if (!canReceive(spawned)) {
                    return ScanOutcome.COMPLETED;
                }
            }
            return ScanOutcome.CONTINUE;
        } finally {
            recordTickEntitiesScanned(inspectedThisChunk);
        }
    }

    private enum ScanOutcome {
        CONTINUE,
        COMPLETED,
        BUDGET_EXHAUSTED
    }

    private void merge(Item source, Item target) {
        if (!enabled || source == target || !isUsableItem(source) || !canReceive(target)
                || !sameOwnership(source, target)) {
            return;
        }

        Location sourceLoc = source.getLocation();
        Location targetLoc = target.getLocation();
        if (sourceLoc.getWorld() == null || sourceLoc.getWorld() != targetLoc.getWorld()
                || sourceLoc.distanceSquared(targetLoc) > MERGE_RADIUS_SQ) {
            return;
        }

        ItemStack sourceStack = source.getItemStack();
        ItemStack targetStack = target.getItemStack();
        if (!sourceStack.isSimilar(targetStack)) {
            return;
        }
        int capacity = targetStack.getMaxStackSize() - targetStack.getAmount();
        int moved = Math.min(capacity, sourceStack.getAmount());
        if (moved <= 0) {
            return;
        }

        ItemMergeEvent mergeEvent = new ItemMergeEvent(source, target);
        Bukkit.getPluginManager().callEvent(mergeEvent);
        if (mergeEvent.isCancelled()) {
            return;
        }
        if (!enabled || source == target || !isUsableItem(source) || !canReceive(target)
                || !sameOwnership(source, target)) {
            return;
        }
        sourceStack = source.getItemStack();
        targetStack = target.getItemStack();
        if (!sourceStack.isSimilar(targetStack)) {
            return;
        }
        capacity = targetStack.getMaxStackSize() - targetStack.getAmount();
        moved = Math.min(capacity, sourceStack.getAmount());
        if (moved <= 0) {
            return;
        }

        int pickupDelay = Math.max(source.getPickupDelay(), target.getPickupDelay());
        int livedTicks = Math.max(1, Math.min(source.getTicksLived(), target.getTicksLived()));

        targetStack.setAmount(targetStack.getAmount() + moved);
        sourceStack.setAmount(sourceStack.getAmount() - moved);

        target.setItemStack(targetStack);
        target.setPickupDelay(pickupDelay);
        target.setTicksLived(livedTicks);

        boolean sourceConsumed = sourceStack.getAmount() <= 0;
        if (sourceConsumed) {
            source.remove();
        } else {
            source.setItemStack(sourceStack);
            source.setPickupDelay(pickupDelay);
            source.setTicksLived(livedTicks);
        }
    }

    public Listener createPaperListenerIfSupported() {
        try {
            Class.forName("com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent",
                    false, plugin.getClass().getClassLoader());
            return new PaperItemStackerListener(this);
        } catch (ClassNotFoundException | LinkageError ignored) {
            return null;
        }
    }

    void handleEntityRemoved(Entity entity) {
        if (entity instanceof Item item) {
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
}
