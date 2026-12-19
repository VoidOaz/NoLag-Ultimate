package me.nolag.modules.item;

import me.nolag.NoLag;
import me.nolag.platform.SchedulerAdapter;
import me.nolag.platform.SchedulerAdapter.TaskHandle;
import org.bukkit.Chunk;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.ItemMergeEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.event.world.EntitiesUnloadEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class ItemExpiryModule implements Listener {

    public static final int VANILLA_LIFETIME_SECONDS = 300;
    public static final int DEFAULT_LIFETIME_SECONDS = 240;
    private static final long VANILLA_DESPAWN_GRACE_MILLIS = 5_000L;

    static final int MAX_BOOTSTRAP_CHUNKS = 4_096;
    static final int MAX_BOOTSTRAP_SPAWN_RADIUS = 8;
    static final int MAX_BOOTSTRAP_PLAYER_RADIUS = 6;

    private final NoLag plugin;
    private final NamespacedKey expireKey;
    private final Map<UUID, ExpiryEntry> trackedItems = new ConcurrentHashMap<>();
    private Iterator<Map.Entry<UUID, ExpiryEntry>> sweepCursor;
    private final Map<UUID, Long> pendingExpirations = new ConcurrentHashMap<>();
    private final Map<UUID, Long> failedUnloadExpiries = new java.util.LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<UUID, Long> eldest) {
            return size() > MAX_FAILED_UNLOAD_EXPIRIES;
        }
    };
    private final Object failedUnloadLock = new Object();
    private final java.util.concurrent.atomic.AtomicLong lastPdcFlushWarnNanos =
            new java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE);
    private final Set<TaskHandle> pendingExpiryTasks = ConcurrentHashMap.newKeySet();
    private SchedulerAdapter.TaskHandle sweepTask;
    private final Deque<BootstrapCoord> bootstrapCoords = new ArrayDeque<>();
    private Entity[] bootstrapEntities;
    private int bootstrapEntityCursor;

    private volatile boolean enabled = true;
    private static final long MAX_LIFETIME_SECONDS = 31_536_000L;
    private static final int MAX_FAILED_UNLOAD_EXPIRIES = 2_048;
    private static final long PDC_WARN_COOLDOWN_NANOS = 60_000_000_000L;
    private volatile int lifetimeSeconds = DEFAULT_LIFETIME_SECONDS;
    private volatile boolean protectNamedItems = true;
    private volatile boolean protectEnchantedItems = true;
    private volatile boolean protectCustomMetaItems = false;

    public ItemExpiryModule(NoLag plugin) {
        this.plugin = plugin;
        this.expireKey = new NamespacedKey(plugin, "item_expire_at");
        loadConfiguration();
    }

    public synchronized void reload() {
        boolean wasRunning = sweepTask != null && !sweepTask.isCancelled();
        int previousLifetimeSeconds = this.lifetimeSeconds;
        loadConfiguration();

        if (!this.enabled) {
            stop();
        } else if (!wasRunning) {
            start();
        } else if (this.lifetimeSeconds != previousLifetimeSeconds) {
            recalculateTrackedExpiries(previousLifetimeSeconds, this.lifetimeSeconds);
        }
    }

    private void recalculateTrackedExpiries(int previousLifetimeSeconds, int newLifetimeSeconds) {
        if (trackedItems.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        long deltaMillis = (newLifetimeSeconds - (long) previousLifetimeSeconds) * 1_000L;
        long newLifetimeMillis = newLifetimeSeconds * 1_000L;
        long maxExpiry = now > Long.MAX_VALUE - newLifetimeMillis
                ? Long.MAX_VALUE : now + newLifetimeMillis;

        for (Map.Entry<UUID, ExpiryEntry> mapEntry : trackedItems.entrySet()) {
            UUID id = mapEntry.getKey();
            ExpiryEntry current = mapEntry.getValue();
            Item item = current.getItem();
            if (item == null) {
                trackedItems.remove(id, current);
                continue;
            }
            long updatedExpiry = computeAdjustedExpiry(
                    current.expireAtMillis(), deltaMillis, now, maxExpiry);
            if (updatedExpiry == current.expireAtMillis()) {
                continue;
            }
            ExpiryEntry replacement = new ExpiryEntry(new WeakReference<>(item), updatedExpiry, true, true);
            if (trackedItems.replace(id, current, replacement)) {
                syncItemPersistentExpiry(item, updatedExpiry);
            }
        }
    }

    static long computeAdjustedExpiry(long oldExpiryMillis, long deltaMillis, long nowMillis, long maxExpiryMillis) {
        long shifted;
        if (deltaMillis >= 0L) {
            shifted = oldExpiryMillis > Long.MAX_VALUE - deltaMillis
                    ? Long.MAX_VALUE : oldExpiryMillis + deltaMillis;
        } else {
            shifted = oldExpiryMillis < Long.MIN_VALUE - deltaMillis
                    ? Long.MIN_VALUE : oldExpiryMillis + deltaMillis;
        }
        return Math.max(nowMillis, Math.min(maxExpiryMillis, shifted));
    }

    private void syncItemPersistentExpiry(Item item, long updatedExpiry) {
        UUID id = item.getUniqueId();
        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        if (scheduler != null && scheduler.isFolia()) {
            scheduler.runEntity(item, () -> {
                if (enabled && item.isValid() && !item.isDead()) {
                    try {
                        item.getPersistentDataContainer().set(expireKey, PersistentDataType.LONG, updatedExpiry);
                        clearPdcFlushFlag(id, updatedExpiry);
                    } catch (RuntimeException ignored) {
                    }
                }
            });
            return;
        }
        if (item.isValid() && !item.isDead()) {
            try {
                item.getPersistentDataContainer().set(expireKey, PersistentDataType.LONG, updatedExpiry);
                clearPdcFlushFlag(id, updatedExpiry);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void clearPdcFlushFlag(UUID id, long expectedExpiry) {
        trackedItems.computeIfPresent(id, (key, entry) ->
                entry.expireAtMillis() == expectedExpiry && entry.needsPdcFlush()
                        ? new ExpiryEntry(entry.itemRef(), entry.expireAtMillis(), entry.explicitCustom(), false)
                        : entry);
    }

    private void loadConfiguration() {
        var cfg = plugin.getConfig();

        if (cfg.isConfigurationSection("features.item-expiry")) {
            this.enabled = cfg.getBoolean("features.item-expiry.enabled", true);
            this.lifetimeSeconds = clampLifetimeSeconds(
                    cfg.getInt("features.item-expiry.lifetime-seconds", DEFAULT_LIFETIME_SECONDS));
            this.protectNamedItems = cfg.getBoolean("features.item-expiry.protect-named-items", true);
            this.protectEnchantedItems = cfg.getBoolean("features.item-expiry.protect-enchanted-items", true);
            this.protectCustomMetaItems = cfg.getBoolean("features.item-expiry.protect-custom-meta-items", false);
        } else {
            this.enabled = true;
            this.lifetimeSeconds = DEFAULT_LIFETIME_SECONDS;
            this.protectNamedItems = true;
            this.protectEnchantedItems = true;
            this.protectCustomMetaItems = false;
        }
        if (this.enabled && this.lifetimeSeconds != VANILLA_LIFETIME_SECONDS) {
            plugin.getLogger().info("[ItemExpiry] Dropped items despawn after " + lifetimeSeconds
                    + "s (vanilla: " + VANILLA_LIFETIME_SECONDS + "s). Set lifetime-seconds to "
                    + VANILLA_LIFETIME_SECONDS + " for vanilla parity.");
        }
    }

    public static int getVanillaLifetimeSeconds() {
        return VANILLA_LIFETIME_SECONDS;
    }

    public synchronized void start() {
        if (sweepTask != null) {
            sweepTask.cancel();
            sweepTask = null;
        }
        if (!enabled) {
            cancelScheduledTasks(true);
            return;
        }
        if (!plugin.getSchedulerAdapter().isFolia()) {
            populateBootstrapCoords();
        }

        sweepTask = plugin.getSchedulerAdapter().runGlobalTimer(this::performExpirySweep, 10L, 10L);
    }

    public synchronized void stop() {
        if (sweepTask != null) {
            sweepTask.cancel();
            sweepTask = null;
        }
        cancelScheduledTasks(true);
    }

    private void performExpirySweep() {
        SweepBudget budget = currentSweepBudget();
        discoverLoadedItems(budget);
        sweepExpired(budget.expirySweepBudget());
    }

    private SweepBudget currentSweepBudget() {
        var monitor = plugin.getTPSMonitor();
        if (monitor == null) {
            return resolveSweepBudget(20.0D, 0.0D);
        }
        return resolveSweepBudget(monitor.getTPS(), monitor.getMSPT());
    }

    static SweepBudget resolveSweepBudget(double tps, double mspt) {
        double safeTps = Double.isFinite(tps) ? tps : 20.0D;
        double safeMspt = Double.isFinite(mspt) ? mspt : 0.0D;
        if (safeTps < 15.0D || safeMspt >= 55.0D) {
            return new SweepBudget(0, 0, 0L, 64);
        }
        if (safeTps < 17.5D || safeMspt >= 42.0D) {
            return new SweepBudget(64, 2, 350_000L, 192);
        }
        if (safeTps < 19.0D || safeMspt >= 30.0D) {
            return new SweepBudget(128, 4, 600_000L, 320);
        }
        return new SweepBudget(256, 8, 1_000_000L, 512);
    }

    record SweepBudget(int discoveryEntityLimit, int discoveryChunkLimit,
                       long discoveryBudgetNanos, int expirySweepBudget) {
    }

    static int clampBootstrapPlayerRadius(int worldViewDistance) {
        return Math.max(2, Math.min(MAX_BOOTSTRAP_PLAYER_RADIUS, worldViewDistance));
    }

    private static long packChunkKey(int cx, int cz) {
        return ((long) cx << 32) | (cz & 0xFFFFFFFFL);
    }

    private void populateBootstrapCoords() {
        bootstrapCoords.clear();
        bootstrapEntities = null;
        bootstrapEntityCursor = 0;
        Set<Long> seenChunksInWorld = new HashSet<>(512);
        for (org.bukkit.World world : org.bukkit.Bukkit.getWorlds()) {
            if (bootstrapCoords.size() >= MAX_BOOTSTRAP_CHUNKS) {
                return;
            }
            seenChunksInWorld.clear();
            UUID worldId = world.getUID();
            org.bukkit.Location spawn = world.getSpawnLocation();
            int scx = spawn.getBlockX() >> 4;
            int scz = spawn.getBlockZ() >> 4;
            for (int dx = -MAX_BOOTSTRAP_SPAWN_RADIUS; dx <= MAX_BOOTSTRAP_SPAWN_RADIUS; dx++) {
                for (int dz = -MAX_BOOTSTRAP_SPAWN_RADIUS; dz <= MAX_BOOTSTRAP_SPAWN_RADIUS; dz++) {
                    if (bootstrapCoords.size() >= MAX_BOOTSTRAP_CHUNKS) {
                        return;
                    }
                    int cx = scx + dx;
                    int cz = scz + dz;
                    if (!world.isChunkLoaded(cx, cz)) {
                        continue;
                    }
                    if (seenChunksInWorld.add(packChunkKey(cx, cz))) {
                        bootstrapCoords.addLast(new BootstrapCoord(worldId, cx, cz));
                    }
                }
            }
            int viewRadius = clampBootstrapPlayerRadius(world.getViewDistance());
            for (org.bukkit.entity.Player player : world.getPlayers()) {
                if (bootstrapCoords.size() >= MAX_BOOTSTRAP_CHUNKS) {
                    return;
                }
                org.bukkit.Location loc = player.getLocation();
                int pcx = loc.getBlockX() >> 4;
                int pcz = loc.getBlockZ() >> 4;
                for (int dx = -viewRadius; dx <= viewRadius; dx++) {
                    for (int dz = -viewRadius; dz <= viewRadius; dz++) {
                        if (bootstrapCoords.size() >= MAX_BOOTSTRAP_CHUNKS) {
                            return;
                        }
                        int cx = pcx + dx;
                        int cz = pcz + dz;
                        if (!world.isChunkLoaded(cx, cz)) {
                            continue;
                        }
                        if (seenChunksInWorld.add(packChunkKey(cx, cz))) {
                            bootstrapCoords.addLast(new BootstrapCoord(worldId, cx, cz));
                        }
                    }
                }
            }
        }
    }

    private void discoverLoadedItems(SweepBudget budget) {
        if ((bootstrapCoords.isEmpty() && bootstrapEntities == null)
                || plugin.getSchedulerAdapter().isFolia()
                || budget.discoveryEntityLimit() <= 0
                || budget.discoveryChunkLimit() <= 0
                || budget.discoveryBudgetNanos() <= 0L) {
            return;
        }
        if (plugin.getWorldModule() != null && plugin.getWorldModule().shouldPauseBackgroundWork()) {
            return;
        }
        int inspected = 0;
        int chunksInspected = 0;
        long deadline = System.nanoTime() + budget.discoveryBudgetNanos();

        while (inspected < budget.discoveryEntityLimit()
                && chunksInspected < budget.discoveryChunkLimit()
                && System.nanoTime() < deadline) {
            if (bootstrapEntities != null && bootstrapEntityCursor < bootstrapEntities.length) {
                Entity entity = bootstrapEntities[bootstrapEntityCursor];
                bootstrapEntities[bootstrapEntityCursor++] = null;
                inspected++;
                if (entity instanceof Item item && !trackedItems.containsKey(item.getUniqueId())) {
                    registerSpawnedItem(item);
                }
                continue;
            }

            bootstrapEntities = null;
            bootstrapEntityCursor = 0;
            BootstrapCoord coord = bootstrapCoords.pollFirst();
            if (coord == null) {
                return;
            }
            chunksInspected++;
            org.bukkit.World world = org.bukkit.Bukkit.getWorld(coord.worldId());
            if (world != null && world.isChunkLoaded(coord.x(), coord.z())) {
                Chunk chunk = world.getChunkAt(coord.x(), coord.z());
                if (chunk.isEntitiesLoaded()) {
                    bootstrapEntities = chunk.getEntities();
                }
            }
        }
    }

    public int requestCleanup() {
        return sweepExpired(2048);
    }

    private synchronized int sweepExpired(int budget) {
        if (!enabled) return 0;
        int scheduled = 0;
        long now = System.currentTimeMillis();

        int toInspect = Math.min(budget, trackedItems.size());
        for (int i = 0; i < toInspect; i++) {
            if (sweepCursor == null || !sweepCursor.hasNext()) {
                sweepCursor = trackedItems.entrySet().iterator();
                if (!sweepCursor.hasNext()) return scheduled;
            }
            UUID id = sweepCursor.next().getKey();
            ExpiryEntry entry = trackedItems.get(id);
            if (entry == null) {
                pendingExpirations.remove(id);
                continue;
            }
            Item item = entry.getItem();
            if (item == null) {
                trackedItems.remove(id, entry);
                pendingExpirations.remove(id);
                continue;
            }

            if (now >= entry.expireAtMillis()) {
                Long pendingSince = pendingExpirations.putIfAbsent(id, now);
                boolean scheduledNow = pendingSince == null
                        || (now - pendingSince > 10_000L && pendingExpirations.replace(id, pendingSince, now));
                if (scheduledNow) {
                    long scheduledAt = now;
                    AtomicReference<TaskHandle> handleRef = new AtomicReference<>();
                    AtomicBoolean finished = new AtomicBoolean();
                    Runnable releaseTracking = () -> {
                        finished.set(true);
                        pendingExpirations.remove(id, scheduledAt);
                        TaskHandle completed = handleRef.get();
                        if (completed != null) {
                            pendingExpiryTasks.remove(completed);
                        }
                    };
                    TaskHandle handle = plugin.getSchedulerAdapter().runEntity(item, () -> {
                        try {
                            processScheduledExpiry(id, entry.expireAtMillis());
                        } finally {
                            releaseTracking.run();
                        }
                    }, releaseTracking);
                    if (handle == null || handle.isCancelled()) {
                        releaseTracking.run();
                    } else {
                        handleRef.set(handle);
                        if (!finished.get() && !handle.isCancelled()) {
                            pendingExpiryTasks.add(handle);
                            if (finished.get() || handle.isCancelled()) {
                                pendingExpiryTasks.remove(handle);
                            }
                        }
                        scheduled++;
                    }
                }
            }
        }
        return scheduled;
    }

    private synchronized void cancelScheduledTasks(boolean clearEntries) {
        for (TaskHandle task : pendingExpiryTasks) {
            if (task != null && !task.isCancelled()) {
                task.cancel();
            }
        }
        pendingExpiryTasks.clear();
        if (clearEntries) {
            trackedItems.clear();
            sweepCursor = null;
            pendingExpirations.clear();
            synchronized (failedUnloadLock) {
                failedUnloadExpiries.clear();
            }
            bootstrapCoords.clear();
            bootstrapEntities = null;
            bootstrapEntityCursor = 0;
        }
    }

    public int trimCaches() {
        int removed = 0;
        boolean folia = plugin.getSchedulerAdapter().isFolia();
        for (Map.Entry<UUID, ExpiryEntry> mapEntry : trackedItems.entrySet()) {
            UUID id = mapEntry.getKey();
            ExpiryEntry entry = mapEntry.getValue();
            Item item = entry.getItem();
            boolean stale = folia
                    ? item == null
                    : (item == null || !item.isValid() || item.isDead());
            if (stale && trackedItems.remove(id, entry)) {
                removed++;
            }
        }
        for (UUID id : pendingExpirations.keySet()) {
            if (!trackedItems.containsKey(id) && pendingExpirations.remove(id) != null) {
                removed++;
            }
        }
        pendingExpiryTasks.removeIf(TaskHandle::isCancelled);
        return removed;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onItemSpawn(ItemSpawnEvent event) {
        if (!enabled) return;
        registerSpawnedItem(event.getEntity());
    }

    private void registerSpawnedItem(Item item) {
        if (!enabled || isProtected(item)) return;
        long now = System.currentTimeMillis();
        long fallback = computeInitialExpiryMillis(now, lifetimeSeconds, readSafeTicksLived(item));
        long stored = getStoredExpiry(item, 0L);
        boolean hasStored = stored > 0L;
        registerItemAtPrevalidated(item, hasStored ? stored : fallback, false, hasStored);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(EntitiesLoadEvent event) {
        if (!enabled) return;

        for (Entity entity : event.getEntities()) {
            if (!(entity instanceof Item item) || item.isDead()) {
                continue;
            }
            if (isProtectedItemStack(item.getItemStack(), protectNamedItems,
                    protectEnchantedItems, protectCustomMetaItems, expireKey)) {
                continue;
            }
            registerOrExpireLoadedItem(item);
        }
    }

    private void registerOrExpireLoadedItem(Item item) {
        if (!enabled || !item.isValid() || item.isDead()) {
            return;
        }
        long now = System.currentTimeMillis();
        long fallback = computeInitialExpiryMillis(now, lifetimeSeconds, readSafeTicksLived(item));
        Long recovered;
        synchronized (failedUnloadLock) {
            recovered = failedUnloadExpiries.remove(item.getUniqueId());
        }
        long stored = getStoredExpiry(item, 0L);
        if (stored <= 0L && recovered != null && recovered > 0L) {
            stored = recovered;
        }
        boolean hasStored = stored > 0L;
        long expiry = hasStored ? stored : fallback;
        if (now >= expiry) {
            unregisterItem(item.getUniqueId());
            try {
                item.remove();
            } catch (RuntimeException ignored) {
            }
            return;
        }
        registerItemAtPrevalidated(item, expiry, recovered != null && recovered > 0L, hasStored);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(EntitiesUnloadEvent event) {
        for (Entity entity : event.getEntities()) {
            if (entity instanceof Item item) {
                UUID itemId = item.getUniqueId();
                ExpiryEntry entry = trackedItems.remove(itemId);
                pendingExpirations.remove(itemId);
                if (enabled && entry != null && entry.needsPdcFlush()
                        && (lifetimeSeconds != VANILLA_LIFETIME_SECONDS || entry.explicitCustom())
                        && item.isValid() && !item.isDead() && !isProtected(item)) {
                    try {
                        item.getPersistentDataContainer().set(expireKey, PersistentDataType.LONG, entry.expireAtMillis());
                        synchronized (failedUnloadLock) {
                            failedUnloadExpiries.remove(itemId);
                        }
                    } catch (RuntimeException exception) {
                        synchronized (failedUnloadLock) {
                            failedUnloadExpiries.put(itemId, entry.expireAtMillis());
                        }
                        logPdcFlushFailure(itemId, exception);
                    }
                }
            }
        }
    }

    private void logPdcFlushFailure(UUID itemId, RuntimeException exception) {
        long now = System.nanoTime();
        long previous = lastPdcFlushWarnNanos.get();
        if (previous == Long.MIN_VALUE || now - previous >= PDC_WARN_COOLDOWN_NANOS) {
            if (lastPdcFlushWarnNanos.compareAndSet(previous, now)) {
                plugin.getLogger().warning("[ItemExpiry] Failed to persist expiry PDC for item "
                        + itemId + " on chunk unload (" + exception.getClass().getSimpleName()
                        + "); cached expiry fallback retained for reload.");
            }
        }
    }

    public Listener createPaperListenerIfSupported() {
        try {
            Class.forName("com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent",
                    false, plugin.getClass().getClassLoader());
            return new PaperItemExpiryListener(this);
        } catch (ClassNotFoundException | LinkageError ignored) {
            return null;
        }
    }

    void handleEntityRemoved(Entity entity) {
        if (entity instanceof Item item) {
            unregisterItem(item.getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onItemMerge(ItemMergeEvent event) {
        if (!enabled) return;
        Item source = event.getEntity();
        Item target = event.getTarget();

        ItemStack sourceStack = source.getItemStack();
        ItemStack targetStack = target.getItemStack();
        int maxStackSize = Math.max(1, targetStack.getMaxStackSize());
        int targetRemainingCapacity = Math.max(0, maxStackSize - targetStack.getAmount());
        boolean fullyConsumed = sourceStack.getAmount() <= targetRemainingCapacity;
        boolean sourceProtected = isProtectedItemStack(sourceStack, protectNamedItems,
                protectEnchantedItems, protectCustomMetaItems, expireKey);
        boolean targetProtected = isProtectedItemStack(targetStack, protectNamedItems,
                protectEnchantedItems, protectCustomMetaItems, expireKey);
        handleMerge(source, target, fullyConsumed, sourceProtected, targetProtected);
    }

    public void onItemsMerged(Item source, Item target, boolean sourceFullyConsumed) {
        if (!enabled || source == null || target == null) {
            return;
        }
        handleMerge(source, target, sourceFullyConsumed, isProtected(source), isProtected(target));
    }

    private void handleMerge(Item source, Item target, boolean fullyConsumed,
                             boolean sourceProtected, boolean targetProtected) {
        if (targetProtected) {
            if (fullyConsumed || sourceProtected) {
                unregisterItem(source.getUniqueId());
            }
            unregisterItem(target.getUniqueId());
            if (!fullyConsumed && !sourceProtected) {
                long sourceExpiry = resolveKnownOrFallbackExpiry(source, System.currentTimeMillis());
                ExpiryEntry existingSource = trackedItems.get(source.getUniqueId());
                boolean preserveExplicit = existingSource != null && existingSource.explicitCustom();
                registerItemAtPrevalidated(source, sourceExpiry, false, preserveExplicit);
            }
            return;
        }

        long now = System.currentTimeMillis();
        long sourceExpiry = resolveKnownOrFallbackExpiry(source, now);
        if (fullyConsumed || sourceProtected) {
            unregisterItem(source.getUniqueId());
        } else {
            registerItemAtPrevalidated(source, sourceExpiry, false, false);
        }
        ExpiryEntry existingTarget = trackedItems.get(target.getUniqueId());
        long targetExpiry = existingTarget != null
                ? existingTarget.expireAtMillis()
                : resolveKnownOrFallbackExpiry(target, now);
        long mergedExpiry = computeMergedExpiry(sourceExpiry, targetExpiry);
        if (existingTarget != null && existingTarget.expireAtMillis() == mergedExpiry) {
            return;
        }
        registerItemAtPrevalidated(target, mergedExpiry, false, true);
    }

    private long resolveKnownOrFallbackExpiry(Item item, long nowMillis) {
        ExpiryEntry tracked = trackedItems.get(item.getUniqueId());
        if (tracked != null) {
            return tracked.expireAtMillis();
        }
        long fallback = computeInitialExpiryMillis(nowMillis, lifetimeSeconds, readSafeTicksLived(item));
        return getStoredExpiry(item, fallback);
    }

    static long computeMergedExpiry(long sourceExpiryMillis, long targetExpiryMillis) {
        return Math.min(sourceExpiryMillis, targetExpiryMillis);
    }

    static long computeInitialExpiryMillis(long nowMillis, int configuredLifetimeSeconds, int ticksLived) {
        long lifetimeMillis = Math.max(1L, configuredLifetimeSeconds) * 1_000L;
        long livedMillis = Math.max(0, ticksLived) * 50L;
        long remainingMillis = Math.max(0L, lifetimeMillis - livedMillis);
        if (configuredLifetimeSeconds >= VANILLA_LIFETIME_SECONDS) {
            remainingMillis = remainingMillis > Long.MAX_VALUE - VANILLA_DESPAWN_GRACE_MILLIS
                    ? Long.MAX_VALUE : remainingMillis + VANILLA_DESPAWN_GRACE_MILLIS;
        }
        return nowMillis > Long.MAX_VALUE - remainingMillis ? Long.MAX_VALUE : nowMillis + remainingMillis;
    }

    private static int readSafeTicksLived(Item item) {
        try {
            return Math.max(0, item.getTicksLived());
        } catch (RuntimeException | LinkageError ignored) {
            return 0;
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public int getConfiguredLifetimeSeconds() {
        return lifetimeSeconds;
    }

    public long getConfiguredLifetimeMillis() {
        return lifetimeSeconds * 1000L;
    }

    public NamespacedKey getExpireKey() {
        return expireKey;
    }

    public int getTrackedItemCount() {
        return trackedItems.size();
    }

    public boolean isProtectNamedItems() {
        return protectNamedItems;
    }

    public boolean isProtectEnchantedItems() {
        return protectEnchantedItems;
    }

    public boolean isProtectCustomMetaItems() {
        return protectCustomMetaItems;
    }

    public boolean isProtected(Item item) {
        if (item == null || !item.isValid() || item.isDead()) {
            return true;
        }
        return isProtectedItemStack(item.getItemStack(), protectNamedItems,
                protectEnchantedItems, protectCustomMetaItems, expireKey);
    }

    static boolean isProtectedItemStack(ItemStack stack, boolean protectNamedItems) {
        return isProtectedItemStack(stack, protectNamedItems, true, false, null);
    }

    static boolean isProtectedItemStack(ItemStack stack, boolean protectNamedItems, NamespacedKey ignoredPdcKey) {
        return isProtectedItemStack(stack, protectNamedItems, true, false, ignoredPdcKey);
    }

    static boolean isProtectedItemStack(ItemStack stack, boolean protectNamedItems,
                                        boolean protectEnchantedItems, boolean protectCustomMetaItems,
                                        NamespacedKey ignoredPdcKey) {
        if (stack == null || stack.getType().isAir()) {
            return true;
        }
        if (isValuableProtectedMaterial(stack.getType())) {
            return true;
        }
        if (!stack.hasItemMeta()) {
            return false;
        }

        ItemMeta meta = stack.getItemMeta();
        if (meta == null) {
            return true;
        }
        if (protectNamedItems && meta.hasDisplayName()) {
            return true;
        }
        if (protectEnchantedItems && hasNonCurseEnchantment(meta)) {
            return true;
        }
        if (!protectCustomMetaItems) {
            return false;
        }
        if (meta.hasLore() || meta.hasAttributeModifiers() || !meta.getItemFlags().isEmpty()) {
            return true;
        }
        if (meta.getPersistentDataContainer().isEmpty()) {
            return false;
        }
        if (ignoredPdcKey == null) {
            return true;
        }
        for (NamespacedKey key : meta.getPersistentDataContainer().getKeys()) {
            if (!key.equals(ignoredPdcKey)) {
                return true;
            }
        }
        return false;
    }

    static boolean hasNonCurseEnchantment(ItemMeta meta) {
        if (meta == null || !meta.hasEnchants()) {
            return false;
        }
        return hasNonCurseEnchantments(meta.getEnchants().keySet());
    }

    static boolean hasNonCurseEnchantments(Iterable<Enchantment> enchantments) {
        if (enchantments == null) {
            return false;
        }
        for (Enchantment enchantment : enchantments) {
            if (enchantment != null
                    && !enchantment.equals(Enchantment.BINDING_CURSE)
                    && !enchantment.equals(Enchantment.VANISHING_CURSE)) {
                return true;
            }
        }
        return false;
    }

    static boolean isValuableProtectedMaterial(Material material) {
        if (material == null || material.isAir()) {
            return true;
        }
        return switch (material) {
            case SHULKER_BOX,
                 TOTEM_OF_UNDYING,
                 ELYTRA,
                 TRIDENT,
                 MACE,
                 HEAVY_CORE,
                 NETHER_STAR,
                 DRAGON_EGG,
                 BEACON,
                 HEART_OF_THE_SEA,
                 ENCHANTED_BOOK,
                 WRITTEN_BOOK,
                 ENCHANTED_GOLDEN_APPLE,
                 BUNDLE -> true;
            default -> {
                String name = material.name();
                yield name.endsWith("_SHULKER_BOX") || name.endsWith("_BUNDLE");
            }
        };
    }

    public void unregisterItem(UUID uuid) {
        if (uuid == null) return;
        trackedItems.remove(uuid);
        pendingExpirations.remove(uuid);
        synchronized (failedUnloadLock) {
            failedUnloadExpiries.remove(uuid);
        }
    }

    public void registerItem(Item item) {
        registerItem(item, lifetimeSeconds);
    }

    public void registerItem(Item item, long lifetimeSecs) {
        if (isProtected(item)) return;
        long safeLifetimeSeconds = Math.max(1L, Math.min(MAX_LIFETIME_SECONDS, lifetimeSecs));
        long lifetimeMillis = safeLifetimeSeconds * 1_000L;
        long now = System.currentTimeMillis();
        long expiry = now > Long.MAX_VALUE - lifetimeMillis
                ? Long.MAX_VALUE : now + lifetimeMillis;
        registerItemAtPrevalidated(item, expiry, true, true);
    }

    static int clampLifetimeSeconds(int configuredSeconds) {
        return (int) Math.max(5L, Math.min(MAX_LIFETIME_SECONDS, configuredSeconds));
    }

    public void updateExpiry(Item item, long expiryAtMillis) {
        if (item == null) return;
        if (isProtected(item)) {
            unregisterItem(item.getUniqueId());
            return;
        }
        registerItemAtPrevalidated(item, expiryAtMillis, true, true);
    }

    private void registerItemAtPrevalidated(Item item, long expiryAtMillis, boolean writePdc, boolean explicitCustom) {
        if (!enabled || item == null || !item.isValid() || item.isDead()) return;
        if (writePdc) {
            item.getPersistentDataContainer().set(expireKey, PersistentDataType.LONG, expiryAtMillis);
        }
        UUID id = item.getUniqueId();
        ExpiryEntry entry = new ExpiryEntry(new WeakReference<>(item), expiryAtMillis, explicitCustom, !writePdc);
        trackedItems.put(id, entry);
    }

    private void processScheduledExpiry(UUID id, long expectedExpiry) {
        if (!enabled) return;

        ExpiryEntry entry = trackedItems.get(id);
        if (entry == null || entry.expireAtMillis() != expectedExpiry) return;

        Item item = entry.getItem();
        if (item == null || !item.isValid() || item.isDead()) {
            trackedItems.remove(id, entry);
            return;
        }

        long stored = getStoredExpiry(item, entry.expireAtMillis());
        if (stored != entry.expireAtMillis()) {
            if (isProtected(item)) {
                trackedItems.remove(id, entry);
            } else {
                registerItemAtPrevalidated(item, stored, false, true);
            }
            return;
        }
        long remaining = entry.expireAtMillis() - System.currentTimeMillis();
        if (remaining <= 0L) {
            trackedItems.remove(id, entry);
            if (isProtected(item)) return;
            try {
                item.remove();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private long getStoredExpiry(Item item, long fallback) {
        try {
            if (!item.getPersistentDataContainer().has(expireKey, PersistentDataType.LONG)) {
                return fallback;
            }
            Long stored = item.getPersistentDataContainer().get(expireKey, PersistentDataType.LONG);
            return stored == null || stored <= 0L ? fallback : stored;
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    private record ExpiryEntry(WeakReference<Item> itemRef, long expireAtMillis,
                               boolean explicitCustom, boolean needsPdcFlush) {
        private ExpiryEntry(WeakReference<Item> itemRef, long expireAtMillis, boolean explicitCustom) {
            this(itemRef, expireAtMillis, explicitCustom, false);
        }

        Item getItem() {
            return itemRef.get();
        }
    }

    private record BootstrapCoord(UUID worldId, int x, int z) {
    }
}
