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

public final class ItemExpiryModule implements Listener {

    public static final int VANILLA_LIFETIME_SECONDS = 300;
    public static final int DEFAULT_LIFETIME_SECONDS = VANILLA_LIFETIME_SECONDS;
    private static final long VANILLA_DESPAWN_GRACE_MILLIS = 5_000L;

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
            ExpiryEntry replacement = new ExpiryEntry(new WeakReference<>(item), updatedExpiry, true);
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
            this.protectEnchantedItems = cfg.getBoolean("features.item-expiry.protect-enchanted-items", true);
            this.protectCustomMetaItems = cfg.getBoolean("features.item-expiry.protect-custom-meta-items", false);
        } else if (cfg.isConfigurationSection("item-expiry")) {
            this.enabled = cfg.getBoolean("item-expiry.enabled", true);
            this.lifetimeSeconds = clampLifetimeSeconds(
                    cfg.getInt("item-expiry.lifetime-seconds", DEFAULT_LIFETIME_SECONDS));
            this.protectNamedItems = cfg.getBoolean("item-expiry.protect-named-items", true);
            this.protectEnchantedItems = cfg.getBoolean("item-expiry.protect-enchanted-items", true);
            this.protectCustomMetaItems = cfg.getBoolean("item-expiry.protect-custom-meta-items", false);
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
        discoverLoadedItems();
        sweepExpired(512);
    }

    private void populateBootstrapCoords() {
        bootstrapCoords.clear();
        bootstrapEntities = null;
        bootstrapEntityCursor = 0;
        Set<BootstrapCoord> seen = new HashSet<>();
        for (org.bukkit.World world : org.bukkit.Bukkit.getWorlds()) {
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
        registerItemAt(item, hasStored ? stored : fallback, false, hasStored);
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
        if (!enabled || isProtected(item)) {
            return;
        }
        long now = System.currentTimeMillis();
        long fallback = computeInitialExpiryMillis(now, lifetimeSeconds, readSafeTicksLived(item));
        long stored = getStoredExpiry(item, 0L);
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
        registerItemAt(item, expiry, false, hasStored);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(EntitiesUnloadEvent event) {
        for (Entity entity : event.getEntities()) {
            if (entity instanceof Item item) {
                ExpiryEntry entry = trackedItems.remove(item.getUniqueId());
                pendingExpirations.remove(item.getUniqueId());
                if (enabled && entry != null && entry.needsPdcFlush()
                        && (lifetimeSeconds != VANILLA_LIFETIME_SECONDS || entry.explicitCustom())
                        && item.isValid() && !item.isDead() && !isProtected(item)) {
                    try {
                        item.getPersistentDataContainer().set(expireKey, PersistentDataType.LONG, entry.expireAtMillis());
                    } catch (RuntimeException ignored) {
                    }
                }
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

        ItemStack sourceStack = source.getItemStack();
        ItemStack targetStack = target.getItemStack();
        int maxStackSize = Math.max(1, targetStack.getMaxStackSize());
        int targetRemainingCapacity = Math.max(0, maxStackSize - targetStack.getAmount());
        boolean fullyConsumed = sourceStack.getAmount() <= targetRemainingCapacity;
        handleMerge(source, target, fullyConsumed);
    }

    public void onItemsMerged(Item source, Item target, boolean sourceFullyConsumed) {
        if (!enabled || source == null || target == null) {
            return;
        }
        handleMerge(source, target, sourceFullyConsumed);
    }

    private void handleMerge(Item source, Item target, boolean fullyConsumed) {
        long now = System.currentTimeMillis();
        long sourceFallback = computeInitialExpiryMillis(now, lifetimeSeconds, readSafeTicksLived(source));
        long targetFallback = computeInitialExpiryMillis(now, lifetimeSeconds, readSafeTicksLived(target));
        long sourceExpiry = resolveKnownExpiry(source, sourceFallback);
        long targetExpiry = resolveKnownExpiry(target, targetFallback);
        long mergedExpiry = computeMergedExpiry(sourceExpiry, targetExpiry);
        if (fullyConsumed || isProtected(source)) {
            unregisterItem(source.getUniqueId());
        } else {
            registerItemAt(source, sourceExpiry, false, false);
        }
        if (isProtected(target)) {
            unregisterItem(target.getUniqueId());
        } else {
            registerItemAt(target, mergedExpiry, false, true);
        }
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

    private long resolveKnownExpiry(Item item, long fallback) {
        ExpiryEntry tracked = trackedItems.get(item.getUniqueId());
        if (tracked != null) {
            return tracked.expireAtMillis();
        }
        return getStoredExpiry(item, fallback);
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
        registerItemAt(item, expiry, true, true);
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
        registerItemAt(item, expiryAtMillis, true, true);
    }

    private void registerItemAt(Item item, long expiryAtMillis, boolean writePdc, boolean explicitCustom) {
        if (!enabled || isProtected(item)) return;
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
            registerItemAt(item, stored, false, true);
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
