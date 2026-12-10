package me.nolag.modules.item;

import me.nolag.NoLag;
import me.nolag.platform.SchedulerAdapter;
import me.nolag.platform.SchedulerAdapter.TaskHandle;
import org.bukkit.Chunk;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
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

public final class ItemExpiryModule implements Listener {

    public static final int VANILLA_LIFETIME_SECONDS = 300;
    public static final int DEFAULT_LIFETIME_SECONDS = VANILLA_LIFETIME_SECONDS;

    private final NoLag plugin;
    private final NamespacedKey expireKey;
    private final Map<UUID, ExpiryEntry> trackedItems = new ConcurrentHashMap<>();
    private Iterator<Map.Entry<UUID, ExpiryEntry>> sweepCursor;
    private final Map<UUID, Long> pendingExpirations = new ConcurrentHashMap<>();
    private final Set<TaskHandle> pendingExpiryTasks = ConcurrentHashMap.newKeySet();
    private SchedulerAdapter.TaskHandle sweepTask;
    private final Deque<BootstrapCoord> bootstrapCoords = new ArrayDeque<>();
    private Entity[] bootstrapEntities;
    private int bootstrapEntityCursor;

    private volatile boolean enabled = true;
    private static final long MAX_LIFETIME_SECONDS = 31_536_000L;
    private volatile int lifetimeSeconds = DEFAULT_LIFETIME_SECONDS;
    private volatile boolean protectNamedItems = true;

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
            ExpiryEntry replacement = new ExpiryEntry(new WeakReference<>(item), updatedExpiry);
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
        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        if (scheduler != null && scheduler.isFolia()) {
            scheduler.runEntity(item, () -> {
                if (enabled && item.isValid() && !item.isDead()) {
                    item.getPersistentDataContainer().set(expireKey, PersistentDataType.LONG, updatedExpiry);
                }
            });
            return;
        }
        if (item.isValid() && !item.isDead()) {
            item.getPersistentDataContainer().set(expireKey, PersistentDataType.LONG, updatedExpiry);
        }
    }

    private void loadConfiguration() {
        var cfg = plugin.getConfig();

        if (cfg.isConfigurationSection("features.item-expiry")) {
            this.enabled = cfg.getBoolean("features.item-expiry.enabled", true);
            this.lifetimeSeconds = clampLifetimeSeconds(
                    cfg.getInt("features.item-expiry.lifetime-seconds", DEFAULT_LIFETIME_SECONDS));
            this.protectNamedItems = cfg.getBoolean("features.item-expiry.protect-named-items", true);
        } else if (cfg.isConfigurationSection("item-expiry")) {
            this.enabled = cfg.getBoolean("item-expiry.enabled", true);
            this.lifetimeSeconds = clampLifetimeSeconds(
                    cfg.getInt("item-expiry.lifetime-seconds", DEFAULT_LIFETIME_SECONDS));
            this.protectNamedItems = cfg.getBoolean("item-expiry.protect-named-items", true);
        } else {
            this.enabled = true;
            this.lifetimeSeconds = DEFAULT_LIFETIME_SECONDS;
            this.protectNamedItems = true;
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
        discoverLoadedItems();
        sweepExpired(512);
    }

    private void populateBootstrapCoords() {
        bootstrapCoords.clear();
        bootstrapEntities = null;
        bootstrapEntityCursor = 0;
        Set<BootstrapCoord> seen = new HashSet<>();
        for (org.bukkit.World world : org.bukkit.Bukkit.getWorlds()) {
            if (world == null) {
                continue;
            }
            UUID worldId = world.getUID();
            org.bukkit.Location spawn = world.getSpawnLocation();
            int scx = spawn.getBlockX() >> 4;
            int scz = spawn.getBlockZ() >> 4;
            int spawnRadius = 8;
            for (int dx = -spawnRadius; dx <= spawnRadius; dx++) {
                for (int dz = -spawnRadius; dz <= spawnRadius; dz++) {
                    BootstrapCoord coord = new BootstrapCoord(worldId, scx + dx, scz + dz);
                    if (seen.add(coord)) {
                        bootstrapCoords.addLast(coord);
                    }
                }
            }
            int viewRadius = Math.max(2, Math.min(16, world.getViewDistance()));
            for (org.bukkit.entity.Player player : world.getPlayers()) {
                org.bukkit.Location loc = player.getLocation();
                int pcx = loc.getBlockX() >> 4;
                int pcz = loc.getBlockZ() >> 4;
                for (int dx = -viewRadius; dx <= viewRadius; dx++) {
                    for (int dz = -viewRadius; dz <= viewRadius; dz++) {
                        BootstrapCoord coord = new BootstrapCoord(worldId, pcx + dx, pcz + dz);
                        if (seen.add(coord)) {
                            bootstrapCoords.addLast(coord);
                        }
                    }
                }
            }
        }
    }

    private void discoverLoadedItems() {
        if ((bootstrapCoords.isEmpty() && bootstrapEntities == null)
                || plugin.getSchedulerAdapter().isFolia()) {
            return;
        }
        int inspected = 0;
        int chunksInspected = 0;
        long deadline = System.nanoTime() + 1_000_000L;

        while (inspected < 256 && chunksInspected < 8 && System.nanoTime() < deadline) {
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
                    TaskHandle handle = plugin.getSchedulerAdapter().runEntity(item, () -> {
                        try {
                            processScheduledExpiry(id, entry.expireAtMillis());
                        } finally {
                            pendingExpirations.remove(id, scheduledAt);
                        }
                    }, () -> pendingExpirations.remove(id, scheduledAt));
                    if (handle == null || handle.isCancelled()) {
                        pendingExpirations.remove(id, scheduledAt);
                    } else {
                        if (pendingExpiryTasks.size() >= 256) {
                            pendingExpiryTasks.removeIf(TaskHandle::isCancelled);
                        }
                        pendingExpiryTasks.add(handle);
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
            bootstrapCoords.clear();
            bootstrapEntities = null;
            bootstrapEntityCursor = 0;
        }
    }

    public int trimCaches() {
        java.util.concurrent.atomic.AtomicInteger removed = new java.util.concurrent.atomic.AtomicInteger();

        if (plugin.getSchedulerAdapter().isFolia()) {
            trackedItems.forEach((id, entry) -> {
                if (entry.getItem() == null && trackedItems.remove(id, entry)) {
                    removed.incrementAndGet();
                }
            });
        } else {
            trackedItems.forEach((id, entry) -> {
                Item item = entry.getItem();
                if ((item == null || !item.isValid() || item.isDead()) && trackedItems.remove(id, entry)) {
                    removed.incrementAndGet();
                }
            });
        }
        pendingExpirations.forEach((id, ignored) -> {
            if (!trackedItems.containsKey(id) && pendingExpirations.remove(id) != null) {
                removed.incrementAndGet();
            }
        });
        return removed.get();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onItemSpawn(ItemSpawnEvent event) {
        if (!enabled) return;
        Item item = event.getEntity();

        TaskHandle handle = plugin.getSchedulerAdapter().runEntityLater(item, () -> registerSpawnedItem(item), 1L);
        if (handle == null || handle.isCancelled()) {
            registerSpawnedItem(item);
        }
    }

    private void registerSpawnedItem(Item item) {
        if (!enabled || isProtected(item)) return;
        long now = System.currentTimeMillis();
        long stored = getStoredExpiry(item, 0L);
        registerItemAt(item, stored > 0 ? stored : now + getConfiguredLifetimeMillis());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(EntitiesLoadEvent event) {
        if (!enabled) return;

        for (Entity entity : event.getEntities()) {
            if (!(entity instanceof Item item) || !item.isValid() || item.isDead()) {
                continue;
            }
            if (isProtected(item)) {
                continue;
            }

            long now = System.currentTimeMillis();
            long expiry = getStoredExpiry(item, now + getConfiguredLifetimeMillis());

            if (now >= expiry) {
                try {
                    item.remove();
                } catch (RuntimeException ignored) {
                }
                continue;
            }

            registerItemAt(item, expiry);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(EntitiesUnloadEvent event) {
        for (Entity entity : event.getEntities()) {
            if (entity instanceof Item item) {

                unregisterItem(item.getUniqueId());
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityRemoved(com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent event) {

        if (event.getEntity() instanceof Item item) unregisterItem(item.getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onItemMerge(ItemMergeEvent event) {
        if (!enabled) return;
        Item source = event.getEntity();
        Item target = event.getTarget();
        if (source == null || target == null) return;

        ItemStack sourceStack = source.getItemStack();
        ItemStack targetStack = target.getItemStack();
        int maxStackSize = Math.max(1, targetStack.getMaxStackSize());
        int targetRemainingCapacity = Math.max(0, maxStackSize - targetStack.getAmount());
        boolean fullyConsumed = sourceStack.getAmount() <= targetRemainingCapacity;

        long now = System.currentTimeMillis();
        long lifetime = getConfiguredLifetimeMillis();
        long fallback = now > Long.MAX_VALUE - lifetime ? Long.MAX_VALUE : now + lifetime;
        long sourceExpiry = getStoredExpiry(source, fallback);
        long mergedExpiry = Math.max(sourceExpiry, getStoredExpiry(target, fallback));
        if (fullyConsumed) {
            unregisterItem(source.getUniqueId());
        } else if (isProtected(source)) {
            unregisterItem(source.getUniqueId());
        } else {
            registerItemAt(source, sourceExpiry);
        }
        if (isProtected(target)) {
            unregisterItem(target.getUniqueId());
        } else {
            registerItemAt(target, mergedExpiry);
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

    public boolean isProtected(Item item) {
        if (item == null || !item.isValid() || item.isDead()) {
            return true;
        }
        return isProtectedItemStack(item.getItemStack(), protectNamedItems, expireKey);
    }

    static boolean isProtectedItemStack(ItemStack stack, boolean protectNamedItems) {
        return isProtectedItemStack(stack, protectNamedItems, null);
    }

    static boolean isProtectedItemStack(ItemStack stack, boolean protectNamedItems, NamespacedKey ignoredPdcKey) {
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
        if (meta.hasLore() || meta.hasEnchants() || meta.hasAttributeModifiers()
                || !meta.getItemFlags().isEmpty()) {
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
    }

    public void registerItem(Item item) {
        registerItem(item, lifetimeSeconds);
    }

    public void registerItem(Item item, long lifetimeSecs) {
        if (item == null || !item.isValid() || item.isDead() || isProtected(item)) return;
        long safeLifetimeSeconds = Math.max(1L, Math.min(MAX_LIFETIME_SECONDS, lifetimeSecs));
        long lifetimeMillis = safeLifetimeSeconds * 1_000L;
        long now = System.currentTimeMillis();
        long expiry = now > Long.MAX_VALUE - lifetimeMillis
                ? Long.MAX_VALUE : now + lifetimeMillis;
        registerItemAt(item, expiry);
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
        registerItemAt(item, expiryAtMillis);
    }

    private void registerItemAt(Item item, long expiryAtMillis) {
        if (!enabled || item == null || !item.isValid() || item.isDead() || isProtected(item)) return;
        item.getPersistentDataContainer().set(expireKey, PersistentDataType.LONG, expiryAtMillis);
        UUID id = item.getUniqueId();
        ExpiryEntry entry = new ExpiryEntry(new WeakReference<>(item), expiryAtMillis);
        trackedItems.put(id, entry);
    }

    private void processScheduledExpiry(UUID id, long expectedExpiry) {
        if (!enabled || id == null) return;

        ExpiryEntry entry = trackedItems.get(id);
        if (entry == null || entry.expireAtMillis() != expectedExpiry) return;

        Item item = entry.getItem();
        if (item == null || !item.isValid() || item.isDead()) {
            trackedItems.remove(id, entry);
            return;
        }

        long stored = getStoredExpiry(item, entry.expireAtMillis());
        if (stored != entry.expireAtMillis()) {
            registerItemAt(item, stored);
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
            Long stored = item.getPersistentDataContainer().get(expireKey, PersistentDataType.LONG);
            return stored == null || stored <= 0L ? fallback : stored;
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    private record ExpiryEntry(WeakReference<Item> itemRef, long expireAtMillis) {
        Item getItem() {
            return itemRef != null ? itemRef.get() : null;
        }
    }

    private record BootstrapCoord(UUID worldId, int x, int z) {
    }
}
