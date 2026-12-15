package me.nolag.modules.antidupe;

import me.nolag.NoLag;
import me.nolag.performance.PerformanceImpactAnalyzer;
import me.nolag.platform.SchedulerAdapter;
import me.nolag.text.AdventureText;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.DoubleChest;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.block.data.type.Tripwire;
import org.bukkit.entity.ChestBoat;
import org.bukkit.entity.ChestedHorse;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.FallingBlock;
import org.bukkit.entity.Item;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.minecart.HopperMinecart;
import org.bukkit.entity.minecart.StorageMinecart;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDispenseEvent;
import org.bukkit.event.block.BlockDropItemEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityMountEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityPortalEnterEvent;
import org.bukkit.event.entity.EntityPortalEvent;
import org.bukkit.event.entity.EntityTeleportEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerEditBookEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.vehicle.VehicleDamageEvent;
import org.bukkit.event.vehicle.VehicleDestroyEvent;
import org.bukkit.event.vehicle.VehicleEnterEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.EntitiesUnloadEvent;
import org.bukkit.inventory.BlockInventoryHolder;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.BannerMeta;
import org.bukkit.inventory.meta.BlockDataMeta;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.BookMeta;
import org.bukkit.inventory.meta.BundleMeta;
import org.bukkit.inventory.meta.CrossbowMeta;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.FireworkEffectMeta;
import org.bukkit.inventory.meta.FireworkMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.inventory.meta.WritableBookMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

public final class DupeProtectionModule implements Listener {

    private static final long CONTAINER_LOCK_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long CONTAINER_BREAK_RACE_NANOS = TimeUnit.MILLISECONDS.toNanos(300);
    private static final long PHYSICAL_INTACT_RECHECK_NANOS = TimeUnit.MILLISECONDS.toNanos(250);
    private static final long ENTITY_LOCK_NANOS = TimeUnit.SECONDS.toNanos(3);
    private static final long ENTITY_MUTATION_WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
    private static final long ENTITY_PORTAL_TELEPORT_RACE_NANOS = TimeUnit.MILLISECONDS.toNanos(150);
    private static final long DISCONNECT_CYCLE_TTL_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final int DISCONNECT_CLEANUP_THRESHOLD = 512;
    private static final long PORTAL_DEDUP_TTL_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long TRIPWIRE_DROP_COOLDOWN_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
    private static final long ITEM_SIZE_CACHE_TTL_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long WARN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final long ADMIN_NOTIFY_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final long MUTATION_RETENTION_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final long WARN_RETENTION_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final long CHUNK_TRACKER_FOLIA_TTL_NANOS = TimeUnit.MINUTES.toNanos(5);
    private static final int ITEM_SIZE_CACHE_MAX = 2048;
    private static final int ITEM_SIZE_CACHE_SHARDS = 16;
    private static final int ITEM_SIZE_CACHE_SHARD_MAX = ITEM_SIZE_CACHE_MAX / ITEM_SIZE_CACHE_SHARDS;
    private static final int ITEM_SIZE_CACHE_SHARD_BYTES_MAX = 128 * 1024;
    private static final int ITEM_SIZE_MAX_ENTRY_BYTES = 32_768;
    private static final int CHUNK_BYTES_CACHE_MAX = 2048;
    private static final long CHUNK_SEED_BUDGET_NANOS = 1_500_000L;
    private static final int DEFAULT_CHUNK_SEED_MAX_CONTAINERS = 64;
    private static final int MAX_CACHED_ITEM_DEPTH = 2;
    private static final long SUSPICIOUS_SNBT_FLOOR_BYTES = 2048L;
    private static final int OVERSIZED_ITEM_BYTES = 16 * 1024 * 1024;
    private static final long NESTED_ITEM_OVERHEAD_BYTES = 64L;
    private static final double MAX_ENTITY_INTERACT_DISTANCE_SQ = 64.0D;
    private static final int MAX_ITEM_META_DEPTH = 4;
    private static final String DEFAULT_PREFIX = "&8[&6NoLag&8] &r";
    private static final BlockFace[] ALL_FACES = {
            BlockFace.UP, BlockFace.DOWN, BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST
    };
    private static final BlockFace[] HORIZONTAL_FACES = {
            BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST
    };

    private static final EnumSet<Material> SHULKER_MATERIALS = buildShulkerMaterials();
    private static final EnumSet<Material> CONTAINER_MATERIALS = buildContainerMaterials();
    private static final EnumSet<Material> GRAVITY_MATERIALS = buildGravityMaterials();
    private static final EnumSet<Material> PORTAL_MATERIALS = EnumSet.of(
            Material.END_PORTAL, Material.END_GATEWAY, Material.NETHER_PORTAL
    );
    private static final EnumSet<Material> LIQUID_BUCKET_MATERIALS = buildLiquidBucketMaterials();
    private static final EnumSet<EntityType> CHESTED_RAFT_TYPES = buildChestedRaftTypes();
    private static final MethodHandle OWNED_BY_REGION_WORLD_CHUNK = findOwnedByRegionWorldChunk();
    private static final MethodHandle OWNED_BY_REGION_BLOCK = findOwnedByRegionBlock();

    private final NoLag plugin;

    private final Map<BlockCoord, Set<UUID>> openContainerViewers = new ConcurrentHashMap<>();
    private final Map<UUID, Set<BlockCoord>> viewerToContainerBlocks = new ConcurrentHashMap<>();
    private final Object containerViewerLock = new Object();
    private final Map<BlockCoord, Long> lockedContainersUntilNanos = new ConcurrentHashMap<>();
    private final Map<BlockCoord, Long> lastContainerMutationNanos = new ConcurrentHashMap<>();
    private final Map<BlockCoord, Long> lastPhysicalVerifyNanos = new ConcurrentHashMap<>();

    private final Map<UUID, UUID> openEntityViewers = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> viewerToEntity = new ConcurrentHashMap<>();
    private final Object entityViewerLock = new Object();
    private final Map<UUID, Long> deadOrRemovedEntities = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastEntityMutationNanos = new ConcurrentHashMap<>();

    private final ItemSizeShard[] itemSizeShards = createItemSizeShards();
    private final Map<ChunkCoord, ChunkDataTracker> chunkDataEstimates = new ConcurrentHashMap<>();

    private final Map<UUID, Long> neutralizedPortalEntities = new ConcurrentHashMap<>();

    private final Set<UUID> deadPlayers = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Long> disconnectingPlayersUntilNanos = new ConcurrentHashMap<>();

    private final Map<BlockCoord, Long> recentTripwireDropNanos = new ConcurrentHashMap<>();

    private final AtomicLong clickDeltaEpoch = new AtomicLong();
    private final ThreadLocal<ClickDeltaSlot> threadLocalClickDelta = ThreadLocal.withInitial(ClickDeltaSlot::new);
    private final ThreadLocal<DragDeltaSlot> threadLocalDragDelta = ThreadLocal.withInitial(DragDeltaSlot::new);
    private final AtomicBoolean chunkSeedTruncationWarned = new AtomicBoolean();
    private final AtomicBoolean inventoryCloseFallbackWarned = new AtomicBoolean();
    private final AtomicBoolean mountProtectionFoliaWarned = new AtomicBoolean();

    private final Map<UUID, Long> lastPlayerWarnNanos = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastAdminNotifyNanos = new ConcurrentHashMap<>();
    private final EnumMap<DupeCategory, AtomicLong> categoryLogNanos = new EnumMap<>(DupeCategory.class);
    private final EnumMap<DupeCategory, LongAdder> categoryCounters = new EnumMap<>(DupeCategory.class);
    private final LongAdder totalBlockedAttempts = new LongAdder();

    private volatile boolean enabled = true;
    private volatile boolean logBlockedAttempts = true;
    private volatile boolean notifyAdmins = false;
    private volatile boolean allowBypass = false;

    private volatile boolean protectPistonContainerDupe = true;
    private volatile boolean protectMountInventoryDupe = true;
    private volatile boolean protectChunkOverloadDupe = true;
    private volatile boolean protectPortalGravityDupe = true;
    private volatile boolean protectDeathDisconnectDupe = true;
    private volatile boolean protectStringTripwireDupe = true;

    private volatile int maxBookPages = 50;
    private volatile int maxBookPageBytes = 512;
    private volatile int maxBookTotalBytes = 8192;
    private volatile int maxItemDataBytes = 32768;
    private volatile int maxContainerDataBytes = 131072;
    private volatile int maxChunkDataBytes = 2097152;
    private volatile int maxContainersPerChunk = 256;
    private volatile int maxShulkersPerChunk = 64;
    private volatile int chunkSeedMaxContainers = DEFAULT_CHUNK_SEED_MAX_CONTAINERS;
    private volatile boolean blockContainerPistonMovement = true;
    private volatile boolean mountProtectionSuppressedOnFolia;
    private volatile String messagePrefix = DEFAULT_PREFIX;

    public DupeProtectionModule(NoLag plugin) {
        this.plugin = plugin;
        for (DupeCategory category : DupeCategory.values()) {
            categoryLogNanos.put(category, new AtomicLong(Long.MIN_VALUE));
            categoryCounters.put(category, new LongAdder());
        }
        reload();
    }

    public synchronized void reload() {
        var cfg = plugin.getConfig();
        this.enabled = cfg.getBoolean("features.dupe-protection.enabled", true);
        this.logBlockedAttempts = cfg.getBoolean("features.dupe-protection.log-blocked-attempts", true);
        this.notifyAdmins = cfg.getBoolean("features.dupe-protection.notify-admins", false);
        this.allowBypass = cfg.getBoolean("features.dupe-protection.allow-bypass", false);

        this.protectPistonContainerDupe = cfg.getBoolean("features.dupe-protection.protect-piston-container-dupe", true);
        boolean configuredMountProtection = cfg.getBoolean(
                "features.dupe-protection.protect-mount-inventory-dupe", true);
        boolean folia = isFolia();
        this.mountProtectionSuppressedOnFolia = configuredMountProtection && folia;
        this.protectMountInventoryDupe = configuredMountProtection && !folia;
        if (mountProtectionSuppressedOnFolia && mountProtectionFoliaWarned.compareAndSet(false, true)) {
            plugin.getLogger().severe("[DupeProtection] Mount-inventory protection is DISABLED on Folia: "
                    + "chested horse/minecart inventory dupe vectors stay unprotected on this server. "
                    + "The synchronous inventory events cannot safely inspect an entity owned by another region.");
        }
        this.protectChunkOverloadDupe = cfg.getBoolean("features.dupe-protection.protect-chunk-overload-dupe", true);
        this.protectPortalGravityDupe = cfg.getBoolean("features.dupe-protection.protect-portal-gravity-dupe", true);
        this.protectDeathDisconnectDupe = cfg.getBoolean("features.dupe-protection.protect-death-disconnect-dupe", true);
        this.protectStringTripwireDupe = cfg.getBoolean("features.dupe-protection.protect-string-tripwire-dupe", true);

        this.maxBookPages = clampSetting("features.dupe-protection.max-book-pages",
                cfg.getInt("features.dupe-protection.max-book-pages", 50), 1, 100);
        this.maxBookPageBytes = clampSetting("features.dupe-protection.max-book-page-bytes",
                cfg.getInt("features.dupe-protection.max-book-page-bytes", 512), 128, 4096);
        this.maxBookTotalBytes = clampSetting("features.dupe-protection.max-book-total-bytes",
                cfg.getInt("features.dupe-protection.max-book-total-bytes", 8192), 512, 65536);
        this.maxItemDataBytes = clampSetting("features.dupe-protection.max-item-data-bytes",
                cfg.getInt("features.dupe-protection.max-item-data-bytes", 32768), 2048, 262144);
        this.maxContainerDataBytes = clampSetting("features.dupe-protection.max-container-data-bytes",
                cfg.getInt("features.dupe-protection.max-container-data-bytes", Math.max(131072, maxItemDataBytes * 4)),
                maxItemDataBytes,
                1048576);
        this.maxChunkDataBytes = clampSetting("features.dupe-protection.max-chunk-data-bytes",
                cfg.getInt("features.dupe-protection.max-chunk-data-bytes", 2097152),
                maxContainerDataBytes,
                16777216);
        this.maxContainersPerChunk = clampSetting("features.dupe-protection.max-containers-per-chunk",
                cfg.getInt("features.dupe-protection.max-containers-per-chunk", 256), 16, 2048);
        this.maxShulkersPerChunk = clampSetting("features.dupe-protection.max-shulkers-per-chunk",
                cfg.getInt("features.dupe-protection.max-shulkers-per-chunk", 64), 4, 512);
        this.chunkSeedMaxContainers = clampSetting("features.dupe-protection.chunk-seed-max-containers",
                cfg.getInt("features.dupe-protection.chunk-seed-max-containers", DEFAULT_CHUNK_SEED_MAX_CONTAINERS),
                16, 2048);
        this.blockContainerPistonMovement = cfg.getBoolean(
                "features.dupe-protection.block-container-piston-movement", true);

        String prefix = cfg.getString("messages.prefix", DEFAULT_PREFIX);
        this.messagePrefix = prefix == null ? DEFAULT_PREFIX : prefix;

        if (!enabled) {
            clearState();
        } else {
            clearItemSizeCache();
            chunkDataEstimates.clear();
            clickDeltaEpoch.incrementAndGet();
        }
    }

    public synchronized void stop() {
        enabled = false;
        clearState();
        threadLocalClickDelta.remove();
        threadLocalDragDelta.remove();
    }

    private boolean isFolia() {
        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        return scheduler != null && scheduler.isFolia();
    }

    private void clearState() {
        synchronized (containerViewerLock) {
            openContainerViewers.clear();
            viewerToContainerBlocks.clear();
        }
        synchronized (entityViewerLock) {
            openEntityViewers.clear();
            viewerToEntity.clear();
        }
        lockedContainersUntilNanos.clear();
        lastContainerMutationNanos.clear();
        lastPhysicalVerifyNanos.clear();
        deadOrRemovedEntities.clear();
        lastEntityMutationNanos.clear();
        clearItemSizeCache();
        chunkDataEstimates.clear();
        neutralizedPortalEntities.clear();
        deadPlayers.clear();
        disconnectingPlayersUntilNanos.clear();
        recentTripwireDropNanos.clear();
        lastPlayerWarnNanos.clear();
        lastAdminNotifyNanos.clear();
        clickDeltaEpoch.incrementAndGet();
    }

    public int trimCaches() {
        long now = System.nanoTime();
        int removed = 0;

        removed += pruneLongMap(lockedContainersUntilNanos, now, -1L);
        removed += pruneLongMap(lastContainerMutationNanos, now, MUTATION_RETENTION_NANOS);
        removed += pruneLongMap(lastPhysicalVerifyNanos, now, MUTATION_RETENTION_NANOS);
        removed += pruneLongMap(deadOrRemovedEntities, now, -1L);
        removed += pruneLongMap(lastEntityMutationNanos, now, MUTATION_RETENTION_NANOS);
        removed += pruneLongMap(neutralizedPortalEntities, now, -1L);
        removed += pruneLongMap(disconnectingPlayersUntilNanos, now, -1L);
        removed += pruneLongMap(recentTripwireDropNanos, now, TRIPWIRE_DROP_COOLDOWN_NANOS * 4L);
        removed += pruneLongMap(lastPlayerWarnNanos, now, WARN_RETENTION_NANOS);
        removed += pruneLongMap(lastAdminNotifyNanos, now, WARN_RETENTION_NANOS);

        for (ItemSizeShard shard : itemSizeShards) {
            synchronized (shard) {
                removed += shard.pruneExpired(now);
            }
        }

        boolean folia = isFolia();
        for (Map.Entry<ChunkCoord, ChunkDataTracker> entry : chunkDataEstimates.entrySet()) {
            if (!shouldRetainChunkTracker(entry.getKey(), entry.getValue(), now, folia)
                    && chunkDataEstimates.remove(entry.getKey(), entry.getValue())) {
                removed++;
            }
        }

        boolean deepCheck = !folia && Bukkit.isPrimaryThread();
        removed += trimStaleContainerViewers(deepCheck);
        removed += trimStaleEntityViewers(deepCheck);

        for (UUID deadId : deadPlayers) {
            Player online = Bukkit.getPlayer(deadId);
            if ((online == null || !online.isOnline()) && deadPlayers.remove(deadId)) {
                removed++;
            }
        }
        return removed;
    }

    private int trimStaleContainerViewers(boolean deepCheck) {
        List<UUID> stale = new ArrayList<>();
        synchronized (containerViewerLock) {
            for (Map.Entry<UUID, Set<BlockCoord>> entry : viewerToContainerBlocks.entrySet()) {
                Player online = Bukkit.getPlayer(entry.getKey());
                if (online == null || !online.isOnline()
                        || (deepCheck && !isViewingTrackedContainer(online, entry.getValue()))) {
                    stale.add(entry.getKey());
                }
            }
        }
        for (UUID viewerId : stale) {
            unregisterContainerViewer(viewerId);
        }
        return stale.size();
    }

    private int trimStaleEntityViewers(boolean deepCheck) {
        List<UUID> stale = new ArrayList<>();
        synchronized (entityViewerLock) {
            for (Map.Entry<UUID, UUID> entry : viewerToEntity.entrySet()) {
                Player online = Bukkit.getPlayer(entry.getKey());
                if (online == null || !online.isOnline()
                        || (deepCheck && !isViewingTrackedEntity(online, entry.getValue()))) {
                    stale.add(entry.getKey());
                }
            }
        }
        for (UUID viewerId : stale) {
            unregisterEntityViewer(viewerId);
        }
        return stale.size();
    }

    private static boolean isViewingTrackedContainer(Player player, Set<BlockCoord> tracked) {
        InventoryHolder holder = holderOf(player.getOpenInventory().getTopInventory());
        if (holder == null) return false;
        for (BlockCoord coord : extractContainerCoords(holder)) {
            if (tracked.contains(coord)) return true;
        }
        return false;
    }

    private static boolean isViewingTrackedEntity(Player player, UUID entityId) {
        InventoryHolder holder = holderOf(player.getOpenInventory().getTopInventory());
        return holder instanceof Entity entity && entity.getUniqueId().equals(entityId);
    }

    private static boolean shouldRetainChunkTracker(ChunkCoord coord, ChunkDataTracker tracker, long now, boolean folia) {
        World world = Bukkit.getWorld(coord.worldId());
        if (world == null) return false;
        if (folia && !isOwnedByCurrentRegion(world, coord.x(), coord.z())) {
            return (now - tracker.updatedAtNanos) < CHUNK_TRACKER_FOLIA_TTL_NANOS;
        }
        try {
            return world.isChunkLoaded(coord.x(), coord.z());
        } catch (RuntimeException ex) {
            return folia && (now - tracker.updatedAtNanos) < CHUNK_TRACKER_FOLIA_TTL_NANOS;
        }
    }

    private static boolean isBeforeDeadline(long untilNanos, long nowNanos) {
        return (untilNanos - nowNanos) > 0L;
    }

    private static <K> int pruneLongMap(Map<K, Long> map, long referenceNanos, long maxAgeNanos) {
        int removed = 0;
        for (Map.Entry<K, Long> entry : map.entrySet()) {
            Long stamp = entry.getValue();
            boolean expired = stamp == null || (maxAgeNanos < 0L
                    ? !isBeforeDeadline(stamp, referenceNanos)
                    : (referenceNanos - stamp) >= maxAgeNanos);
            if (expired && map.remove(entry.getKey(), stamp)) {
                removed++;
            }
        }
        return removed;
    }

    private static boolean tryAcquire(Map<UUID, Long> limiter, UUID key, long now, long intervalNanos) {
        while (true) {
            Long last = limiter.get(key);
            if (last == null) {
                if (limiter.putIfAbsent(key, now) == null) {
                    return true;
                }
                continue;
            }
            if ((now - last) < intervalNanos) {
                return false;
            }
            if (limiter.replace(key, last, now)) {
                return true;
            }
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isMountProtectionSuppressedOnFolia() {
        return mountProtectionSuppressedOnFolia;
    }

    public long getTotalBlockedAttempts() {
        return totalBlockedAttempts.sum();
    }

    public long getPistonContainerBlocks() {
        return categoryCounters.get(DupeCategory.PISTON_CONTAINER).sum();
    }

    public long getMountInventoryBlocks() {
        return categoryCounters.get(DupeCategory.MOUNT_INVENTORY).sum();
    }

    public long getChunkOverloadBlocks() {
        return categoryCounters.get(DupeCategory.CHUNK_OVERLOAD).sum();
    }

    public long getPortalGravityBlocks() {
        return categoryCounters.get(DupeCategory.PORTAL_GRAVITY).sum();
    }

    public long getDeathDisconnectBlocks() {
        return categoryCounters.get(DupeCategory.DEATH_DISCONNECT).sum();
    }

    public long getStringTripwireBlocks() {
        return categoryCounters.get(DupeCategory.STRING_TRIPWIRE).sum();
    }

    public synchronized void resetStatistics() {
        totalBlockedAttempts.reset();
        for (LongAdder adder : categoryCounters.values()) {
            adder.reset();
        }
    }

    private boolean isBypassed(Player player) {
        return allowBypass && player != null && player.hasPermission("nolag.antidupe.bypass");
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerJoin(PlayerJoinEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        deadPlayers.remove(uuid);
        disconnectingPlayersUntilNanos.remove(uuid);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerRespawn(PlayerRespawnEvent event) {
        deadPlayers.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerDeath(PlayerDeathEvent event) {
        if (!enabled || !protectDeathDisconnectDupe) return;

        UUID uuid = event.getEntity().getUniqueId();
        deadPlayers.add(uuid);
        unregisterContainerViewer(uuid);
        unregisterEntityViewer(uuid);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerQuit(PlayerQuitEvent event) {
        if (!enabled) return;
        handleDisconnectCycle(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerKick(PlayerKickEvent event) {
        if (!enabled) return;
        handleDisconnectCycle(event.getPlayer());
    }

    private void handleDisconnectCycle(Player player) {
        UUID uuid = player.getUniqueId();
        long now = System.nanoTime();
        if (protectDeathDisconnectDupe) {
            if (disconnectingPlayersUntilNanos.size() >= DISCONNECT_CLEANUP_THRESHOLD) {
                pruneLongMap(disconnectingPlayersUntilNanos, now, -1L);
            }
            disconnectingPlayersUntilNanos.put(uuid, now + DISCONNECT_CYCLE_TTL_NANOS);
        }
        unregisterContainerViewer(uuid);
        unregisterEntityViewer(uuid);
        deadPlayers.remove(uuid);
        lastPlayerWarnNanos.remove(uuid);
        lastAdminNotifyNanos.remove(uuid);
    }

    private boolean blockDeadOrDisconnecting(Player player, boolean bypassed, Cancellable event,
                                             String action, boolean closeInventory) {
        if (!protectDeathDisconnectDupe || bypassed || !isPlayerActionBlocked(player)) {
            return false;
        }
        event.setCancelled(true);
        if (closeInventory) {
            scheduleCloseInventory(player);
        }
        recordBlock(DupeCategory.DEATH_DISCONNECT, player,
                "Blocked " + action + " while dead or disconnecting", null);
        return true;
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerDropItem(PlayerDropItemEvent event) {
        if (!enabled) return;
        Player player = event.getPlayer();
        blockDeadOrDisconnecting(player, isBypassed(player), event, "item drop", false);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerSwapHands(PlayerSwapHandItemsEvent event) {
        if (!enabled) return;
        Player player = event.getPlayer();
        boolean bypassed = isBypassed(player);
        if (bypassed) return;

        if (blockDeadOrDisconnecting(player, false, event, "hand swap", false)) {
            return;
        }
        if (protectChunkOverloadDupe
                && (isItemDataOversized(event.getMainHandItem()) || isItemDataOversized(event.getOffHandItem()))) {
            event.setCancelled(true);
            recordBlock(DupeCategory.CHUNK_OVERLOAD, player,
                    "Blocked swapping oversized item between hands",
                    "&cThis item exceeds safe chunk data size limits.");
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onEntityPickupItem(EntityPickupItemEvent event) {
        if (!enabled || !(event.getEntity() instanceof Player player)) return;
        blockDeadOrDisconnecting(player, isBypassed(player), event, "item pickup", false);
    }

    private boolean isPlayerActionBlocked(Player player) {
        UUID uuid = player.getUniqueId();
        if (!player.isOnline() || player.isDead() || deadPlayers.contains(uuid) || player.getHealth() <= 0.0D) {
            return true;
        }
        Long until = disconnectingPlayersUntilNanos.get(uuid);
        if (until != null) {
            if (isBeforeDeadline(until, System.nanoTime())) {
                return true;
            }
            disconnectingPlayersUntilNanos.remove(uuid, until);
        }
        return false;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInventoryOpen(InventoryOpenEvent event) {
        if (!enabled || !(event.getPlayer() instanceof Player player)) return;

        boolean bypassed = isBypassed(player);
        if (blockDeadOrDisconnecting(player, bypassed, event, "container open", false)) {
            return;
        }

        InventoryHolder holder = holderOf(event.getView().getTopInventory());
        UUID playerId = player.getUniqueId();
        if (holder == null) {
            unregisterContainerViewer(playerId);
            unregisterEntityViewer(playerId);
            return;
        }

        List<BlockCoord> coords = protectPistonContainerDupe ? extractContainerCoords(holder) : List.of();
        if (!coords.isEmpty() && !bypassed && anyContainerLocked(coords)) {
            event.setCancelled(true);
            recordBlock(DupeCategory.PISTON_CONTAINER, player,
                    "Blocked opening container during active piston/break lock",
                    "&cYou cannot open this container while it is being moved or broken.");
            return;
        }

        Entity entity = protectMountInventoryDupe ? extractProtectedEntity(holder) : null;
        if (entity != null) {
            UUID entityId = entity.getUniqueId();
            if (!bypassed && (!entity.isValid() || entity.isDead()
                    || isEntityLockedDead(entityId) || entity.getVehicle() != null)) {
                event.setCancelled(true);
                recordBlock(DupeCategory.MOUNT_INVENTORY, player,
                        "Blocked opening mount inventory while entity is invalid or embarked",
                        "&cYou cannot access this mount's inventory right now.");
                return;
            }
            if (!claimEntityViewer(playerId, entityId, bypassed)) {
                event.setCancelled(true);
                recordBlock(DupeCategory.MOUNT_INVENTORY, player,
                        "Blocked concurrent viewer opening mount inventory",
                        "&cAnother player is already viewing this mount's inventory.");
                return;
            }
        } else {
            unregisterEntityViewer(playerId);
        }

        unregisterContainerViewer(playerId);
        if (!coords.isEmpty()) {
            registerContainerViewer(playerId, coords);
        }
    }

    private boolean rejectDisplacedContainer(Player player, InventoryHolder holder, boolean bypassed, String action) {
        if (!protectPistonContainerDupe || bypassed || holder == null) return false;
        List<BlockCoord> coords = extractContainerCoords(holder);
        if (coords.isEmpty() || !(anyContainerLocked(coords) || !allContainersPhysicallyIntact(coords))) {
            return false;
        }
        unregisterContainerViewer(player.getUniqueId());
        scheduleCloseInventory(player);
        recordBlock(DupeCategory.PISTON_CONTAINER, player,
                "Blocked inventory " + action + " on displaced or broken container",
                "&cContainer changed state; interaction cancelled for safety.");
        return true;
    }

    private boolean rejectDesyncedMount(Player player, InventoryHolder holder, boolean bypassed, String action) {
        if (!protectMountInventoryDupe || holder == null) return false;
        Entity entity = extractProtectedEntity(holder);
        if (entity == null) return false;
        if (!bypassed && !validateMountViewerSession(player, entity)) {
            unregisterEntityViewer(player.getUniqueId());
            scheduleCloseInventory(player);
            recordBlock(DupeCategory.MOUNT_INVENTORY, player,
                    "Blocked invalid/desynced mount inventory " + action,
                    "&cMount inventory session closed for safety.");
            return true;
        }
        lastEntityMutationNanos.put(entity.getUniqueId(), System.nanoTime());
        return false;
    }

    private void touchContainers(InventoryHolder holder) {
        List<BlockCoord> coords = extractContainerCoords(holder);
        if (coords.isEmpty()) return;
        long now = System.nanoTime();
        for (BlockCoord coord : coords) {
            lastContainerMutationNanos.put(coord, now);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        if (!enabled || !(event.getWhoClicked() instanceof Player player)) return;

        try (PerformanceImpactAnalyzer.Timing ignored = startTiming(PerformanceImpactAnalyzer.OTHER)) {
            boolean bypassed = isBypassed(player);
            if (blockDeadOrDisconnecting(player, bypassed, event, "inventory click", true)) {
                return;
            }

            Inventory topInventory = event.getView().getTopInventory();
            InventoryHolder holder = holderOf(topInventory);

            if (rejectDisplacedContainer(player, holder, bypassed, "click")
                    || rejectDesyncedMount(player, holder, bypassed, "click")) {
                event.setCancelled(true);
                return;
            }

            if (protectChunkOverloadDupe && !bypassed) {
                boolean containerTop = isContainerTopInventory(topInventory, holder);
                if (checkOversizedItemsInClick(event, player, topInventory, holder, containerTop)) {
                    event.setCancelled(true);
                    threadLocalClickDelta.get().clearIfMatches(event);
                    recordBlock(DupeCategory.CHUNK_OVERLOAD, player,
                            "Blocked oversized item/book/shulker inventory click",
                            "&cThis item exceeds safe chunk data size limits.");
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryClickMonitor(InventoryClickEvent event) {
        if (!enabled || !(event.getWhoClicked() instanceof Player player)) return;

        Inventory topInventory = event.getView().getTopInventory();
        InventoryHolder holder = holderOf(topInventory);
        if (holder == null) {
            threadLocalClickDelta.get().clearIfMatches(event);
            return;
        }

        if (!affectsTopContainer(event, topInventory.getSize())) {
            threadLocalClickDelta.get().clearIfMatches(event);
            return;
        }

        if (protectPistonContainerDupe) {
            touchContainers(holder);
        }

        if (protectChunkOverloadDupe && isContainerTopInventory(topInventory, holder)) {
            int netDelta = consumeClickNetDelta(event, player, topInventory);
            boolean shiftIntoTop = event.isShiftClick() && event.getRawSlot() >= topInventory.getSize();
            commitContainerDelta(topInventory, holder, event.getRawSlot(), shiftIntoTop,
                    shiftIntoTop ? event.getCurrentItem() : null, netDelta);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (!enabled || !(event.getWhoClicked() instanceof Player player)) return;

        boolean bypassed = isBypassed(player);
        if (blockDeadOrDisconnecting(player, bypassed, event, "inventory drag", true)) {
            return;
        }

        Inventory topInventory = event.getView().getTopInventory();
        InventoryHolder holder = holderOf(topInventory);

        if (rejectDisplacedContainer(player, holder, bypassed, "drag")
                || rejectDesyncedMount(player, holder, bypassed, "drag")) {
            event.setCancelled(true);
            return;
        }

        if (protectChunkOverloadDupe && !bypassed) {
            int cursorBytes = estimateItemDataBytes(event.getOldCursor(), 0);
            if (cursorBytes > maxItemDataBytes) {
                event.setCancelled(true);
                threadLocalDragDelta.get().clearIfMatches(event);
                recordBlock(DupeCategory.CHUNK_OVERLOAD, player,
                        "Blocked dragging oversized item in inventory",
                        "&cThis item exceeds safe chunk data size limits.");
                return;
            }
            if (isContainerTopInventory(topInventory, holder) && dragTargetsTop(event, topInventory.getSize())
                    && wouldDragOverflowContainerOrChunk(event, topInventory, holder, cursorBytes)) {
                event.setCancelled(true);
                threadLocalDragDelta.get().clearIfMatches(event);
                recordBlock(DupeCategory.CHUNK_OVERLOAD, player,
                        "Blocked dragging oversized item into container/chunk",
                        "&cThis item exceeds safe chunk data size limits.");
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryDragMonitor(InventoryDragEvent event) {
        if (!enabled || !(event.getWhoClicked() instanceof Player)) {
            threadLocalDragDelta.get().clearIfMatches(event);
            return;
        }

        Inventory topInventory = event.getView().getTopInventory();
        InventoryHolder holder = holderOf(topInventory);
        if (holder == null || !dragTargetsTop(event, topInventory.getSize())) {
            threadLocalDragDelta.get().clearIfMatches(event);
            return;
        }

        if (protectPistonContainerDupe) {
            touchContainers(holder);
        }

        if (protectChunkOverloadDupe && isContainerTopInventory(topInventory, holder)) {
            commitDragDelta(event, topInventory, holder);
        } else {
            threadLocalDragDelta.get().clearIfMatches(event);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryClose(InventoryCloseEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        InventoryHolder closedHolder = holderOf(event.getView().getTopInventory());
        if (closedHolder == null) {
            return;
        }
        List<BlockCoord> closedCoords = extractContainerCoords(closedHolder);
        if (!closedCoords.isEmpty()) {
            unregisterContainerViewer(playerId, closedCoords);
        }
        Entity closedEntity = extractProtectedEntity(closedHolder);
        if (closedEntity != null) {
            unregisterEntityViewer(playerId, closedEntity.getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        if (!enabled) return;
        Block pistonBlock = event.getBlock();
        BlockFace moveDirection = event.getDirection();
        BlockFace headFacing = resolvePistonFacing(pistonBlock, moveDirection);
        handlePistonEvent(pistonBlock, event.getBlocks(), headFacing, moveDirection, true, event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        if (!enabled) return;
        handlePistonEvent(event.getBlock(), event.getBlocks(), null, event.getDirection(), false, event);
    }

    private static BlockFace resolvePistonFacing(Block pistonBlock, BlockFace fallback) {
        if (pistonBlock.getBlockData() instanceof Directional directional) {
            return directional.getFacing();
        }
        return fallback;
    }

    private void handlePistonEvent(Block pistonBlock, List<Block> movedBlocks,
                                   BlockFace headFacing, BlockFace moveDirection,
                                   boolean extending, Cancellable event) {
        try (PerformanceImpactAnalyzer.Timing ignored = startTiming(PerformanceImpactAnalyzer.PHYSICS)) {
            if (protectPortalGravityDupe) {
                for (Block moved : movedBlocks) {
                    if (!isGravityBlock(typeOf(moved))) continue;
                    Block destination = moved.getRelative(moveDirection);
                    if (isPortalBlockOrAdjacent(destination) || isPortalBlockOrAdjacent(moved)) {
                        event.setCancelled(true);
                        recordBlock(DupeCategory.PORTAL_GRAVITY, null,
                                "Blocked piston pushing gravity block into portal at " + formatBlock(destination),
                                null);
                        return;
                    }
                }
            }

            if (!protectPistonContainerDupe) {
                if (protectChunkOverloadDupe && extending) {
                    Set<Block> brokenShulkers = collectPistonBrokenShulkers(pistonBlock, moveDirection, headFacing, movedBlocks);
                    if (brokenShulkers != null) {
                        for (Block shulker : brokenShulkers) {
                            removeContainerFromChunkEstimate(shulker);
                        }
                    }
                }
                return;
            }

            long lockUntil = System.nanoTime() + CONTAINER_LOCK_NANOS;
            boolean shouldCancel = false;
            Set<Block> brokenShulkers = null;

            if (extending) {
                BlockFace effectiveHeadFacing = headFacing != null ? headFacing : moveDirection;
                Block headTarget = pistonBlock.getRelative(effectiveHeadFacing);
                Material headType = typeOf(headTarget);
                if (isContainerMaterial(headType)) {
                    BlockCoord headCoord = BlockCoord.of(headTarget);
                    lockedContainersUntilNanos.put(headCoord, lockUntil);
                    lastPhysicalVerifyNanos.remove(headCoord);
                    boolean hadViewers = closeContainerViewers(headCoord);
                    if (hadViewers || !isShulkerBox(headType)) {
                        shouldCancel = true;
                    } else if (protectChunkOverloadDupe) {
                        brokenShulkers = new HashSet<>();
                        brokenShulkers.add(headTarget);
                    }
                    if (isDoubleChestCandidate(headType)
                            && lockAndCheckHorizontalChestViewers(headTarget, lockUntil)) {
                        shouldCancel = true;
                    }
                }
            }

            for (Block moved : movedBlocks) {
                Block destination = moved.getRelative(moveDirection);
                Material movedType = typeOf(moved);
                Material destinationType = typeOf(destination);
                if (extending && protectChunkOverloadDupe && isShulkerBox(movedType)) {
                    if (brokenShulkers == null) {
                        brokenShulkers = new HashSet<>();
                    }
                    brokenShulkers.add(moved);
                }
                if (isContainerMaterial(movedType) || isContainerMaterial(destinationType)) {
                    BlockCoord srcCoord = BlockCoord.of(moved);
                    BlockCoord dstCoord = BlockCoord.of(destination);
                    lockedContainersUntilNanos.put(srcCoord, lockUntil);
                    lastPhysicalVerifyNanos.remove(srcCoord);
                    if (closeContainerViewers(srcCoord)) shouldCancel = true;
                    lockedContainersUntilNanos.put(dstCoord, lockUntil);
                    lastPhysicalVerifyNanos.remove(dstCoord);
                    if (closeContainerViewers(dstCoord)) shouldCancel = true;
                    if (isDoubleChestCandidate(movedType)
                            && lockAndCheckHorizontalChestViewers(moved, lockUntil)) {
                        shouldCancel = true;
                    }
                    if (isDoubleChestCandidate(destinationType)
                            && lockAndCheckHorizontalChestViewers(destination, lockUntil)) {
                        shouldCancel = true;
                    }
                    if (blockContainerPistonMovement
                            && (isImmovableContainer(movedType) || isImmovableContainer(destinationType))) {
                        shouldCancel = true;
                    }
                }
            }

            if (shouldCancel) {
                event.setCancelled(true);
                recordBlock(DupeCategory.PISTON_CONTAINER, null,
                        "Blocked piston movement affecting active/protected container at " + formatBlock(pistonBlock),
                        null);
            } else if (protectChunkOverloadDupe && brokenShulkers != null) {
                for (Block shulker : brokenShulkers) {
                    removeContainerFromChunkEstimate(shulker);
                }
            }
        }
    }

    private static Set<Block> collectPistonBrokenShulkers(Block pistonBlock,
                                                            BlockFace moveDirection,
                                                            BlockFace headFacing,
                                                            List<Block> movedBlocks) {
        Set<Block> broken = null;
        BlockFace effectiveHeadFacing = headFacing != null ? headFacing : moveDirection;
        Block headTarget = pistonBlock.getRelative(effectiveHeadFacing);
        if (isShulkerBox(typeOf(headTarget))) {
            broken = new HashSet<>();
            broken.add(headTarget);
        }
        for (Block moved : movedBlocks) {
            if (isShulkerBox(typeOf(moved))) {
                if (broken == null) {
                    broken = new HashSet<>();
                }
                broken.add(moved);
            }
        }
        return broken;
    }

    private static boolean isDoubleChestCandidate(Material type) {
        return type == Material.CHEST || type == Material.TRAPPED_CHEST;
    }

    private boolean lockAndCheckHorizontalChestViewers(Block center, long lockUntil) {
        if (openContainerViewers.isEmpty()) return false;
        boolean foundViewer = false;
        for (BlockFace face : HORIZONTAL_FACES) {
            Block adj = center.getRelative(face);
            if (!isDoubleChestCandidate(typeOf(adj))) continue;
            BlockCoord coord = BlockCoord.of(adj);
            if (hasContainerViewers(coord)) {
                lockedContainersUntilNanos.put(coord, lockUntil);
                lastPhysicalVerifyNanos.remove(coord);
                if (closeContainerViewers(coord)) {
                    foundViewer = true;
                }
            }
        }
        return foundViewer;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        if (!enabled) return;

        Block block = event.getBlock();
        Player player = event.getPlayer();
        boolean bypassed = isBypassed(player);
        Material type = block.getType();

        if (protectPistonContainerDupe && isContainerMaterial(type)) {
            BlockCoord coord = BlockCoord.of(block);
            long now = System.nanoTime();
            boolean hadViewers = hasContainerViewers(coord);
            Long lastMutation = lastContainerMutationNanos.get(coord);
            boolean recentClickRace = lastMutation != null && (now - lastMutation) < CONTAINER_BREAK_RACE_NANOS;

            if (!bypassed && (hadViewers || recentClickRace)) {
                event.setCancelled(true);
                recordBlock(DupeCategory.PISTON_CONTAINER, player,
                        "Blocked breaking container during active inventory race at " + formatBlock(block),
                        "&cWait a moment after closing the container before breaking it.");
                return;
            }

            lockedContainersUntilNanos.put(coord, now + CONTAINER_LOCK_NANOS);
            lastPhysicalVerifyNanos.remove(coord);
            closeContainerViewers(coord);
        }

        if (protectStringTripwireDupe && !bypassed && isTripwireOrHook(type)) {
            BlockData data = block.getBlockData();
            boolean invalidFluidTripwireState = data instanceof Tripwire tripwire
                    && tripwire.isDisarmed()
                    && tripwire.isAttached()
                    && hasAdjacentFluid(block);
            if (invalidFluidTripwireState) {
                event.setDropItems(false);
                recentTripwireDropNanos.put(BlockCoord.of(block), System.nanoTime());
                recordBlock(DupeCategory.STRING_TRIPWIRE, player,
                        "Prevented duplicate/invalid tripwire drop at " + formatBlock(block),
                        null);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreakMonitor(BlockBreakEvent event) {
        if (!enabled || !protectChunkOverloadDupe) return;
        Block block = event.getBlock();
        if (isContainerMaterial(block.getType())) {
            removeContainerFromChunkEstimate(block);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        if (!enabled || !protectPistonContainerDupe) return;
        sanitizeExplodedContainers(event.blockList());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockExplodeMonitor(BlockExplodeEvent event) {
        if (!enabled || !protectChunkOverloadDupe) return;
        removeExplodedContainersFromChunkEstimates(event.blockList());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        if (!enabled || !protectPistonContainerDupe) return;
        sanitizeExplodedContainers(event.blockList());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityExplodeMonitor(EntityExplodeEvent event) {
        if (!enabled || !protectChunkOverloadDupe) return;
        removeExplodedContainersFromChunkEstimates(event.blockList());
    }

    private void sanitizeExplodedContainers(List<Block> blocks) {
        if (blocks.isEmpty()) return;
        long now = System.nanoTime();
        long lockUntil = now + CONTAINER_LOCK_NANOS;
        Set<Block> protectedBlocks = null;

        for (Block block : blocks) {
            if (!isContainerMaterial(block.getType())) continue;
            BlockCoord coord = BlockCoord.of(block);
            Long lastMutation = lastContainerMutationNanos.get(coord);
            boolean recentClickRace = lastMutation != null && (now - lastMutation) < CONTAINER_BREAK_RACE_NANOS;
            if (hasContainerViewers(coord) || recentClickRace) {
                if (protectedBlocks == null) protectedBlocks = new HashSet<>();
                protectedBlocks.add(block);
            } else {
                lockedContainersUntilNanos.put(coord, lockUntil);
                lastPhysicalVerifyNanos.remove(coord);
            }
        }
        if (protectedBlocks != null) {
            blocks.removeIf(protectedBlocks::contains);
            recordBlock(DupeCategory.PISTON_CONTAINER, null,
                    "Protected " + protectedBlocks.size() + " actively viewed container(s) from explosion race",
                    null);
        }
    }

    private void removeExplodedContainersFromChunkEstimates(List<Block> blocks) {
        for (Block block : blocks) {
            if (isContainerMaterial(block.getType())) {
                removeContainerFromChunkEstimate(block);
            }
        }
    }

    private boolean hasOpenOrRecentlyMutatedInventory(UUID entityId, long windowNanos) {
        return openEntityViewers.containsKey(entityId) || hasRecentEntityMutation(entityId, windowNanos);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityDamage(EntityDamageEvent event) {
        if (!enabled || !protectMountInventoryDupe) return;
        Entity entity = event.getEntity();
        if (!isProtectedInventoryEntity(entity)) return;

        UUID entityId = entity.getUniqueId();
        boolean hadViewer = openEntityViewers.containsKey(entityId);
        if (hadViewer || hasRecentEntityMutation(entityId)) {
            closeViewerForEntity(entity);
            if (entity instanceof LivingEntity living && living.getHealth() - event.getFinalDamage() <= 0.0D) {
                deadOrRemovedEntities.put(entityId, System.nanoTime() + ENTITY_LOCK_NANOS);
            }
            if (hadViewer) {
                recordMitigation(DupeCategory.MOUNT_INVENTORY, null,
                        "Closed mount inventory upon entity damage (" + entity.getType() + ")",
                        null);
            }
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onEntityDeath(EntityDeathEvent event) {
        if (!enabled || !protectMountInventoryDupe) return;
        Entity entity = event.getEntity();
        if (!isProtectedInventoryEntity(entity)) return;

        UUID entityId = entity.getUniqueId();
        deadOrRemovedEntities.put(entityId, System.nanoTime() + ENTITY_LOCK_NANOS);
        if (openEntityViewers.containsKey(entityId)) {
            closeViewerForEntity(entity);
            recordMitigation(DupeCategory.MOUNT_INVENTORY, null,
                    "Closed mount inventory on entity death (" + entity.getType() + ")",
                    null);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onVehicleDamage(VehicleDamageEvent event) {
        if (!enabled || !protectMountInventoryDupe) return;
        Entity vehicle = event.getVehicle();
        if (!isProtectedInventoryEntity(vehicle)) return;

        UUID entityId = vehicle.getUniqueId();
        boolean hadViewer = openEntityViewers.containsKey(entityId);
        if (hadViewer || hasRecentEntityMutation(entityId)) {
            closeViewerForEntity(vehicle);
            if (hadViewer) {
                recordMitigation(DupeCategory.MOUNT_INVENTORY, null,
                        "Closed mount inventory upon vehicle damage (" + vehicle.getType() + ")",
                        null);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onVehicleDestroy(VehicleDestroyEvent event) {
        if (!enabled || !protectMountInventoryDupe) return;
        Entity vehicle = event.getVehicle();
        if (!isProtectedInventoryEntity(vehicle)) return;

        UUID entityId = vehicle.getUniqueId();
        deadOrRemovedEntities.put(entityId, System.nanoTime() + ENTITY_LOCK_NANOS);
        if (openEntityViewers.containsKey(entityId)) {
            closeViewerForEntity(vehicle);
            recordMitigation(DupeCategory.MOUNT_INVENTORY, null,
                    "Closed mount inventory on vehicle destroy (" + vehicle.getType() + ")",
                    null);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onVehicleEnter(VehicleEnterEvent event) {
        if (!enabled || !protectMountInventoryDupe) return;

        Entity entered = event.getEntered();
        if (isProtectedInventoryEntity(entered)
                && hasOpenOrRecentlyMutatedInventory(entered.getUniqueId(), ENTITY_MUTATION_WINDOW_NANOS)) {
            event.setCancelled(true);
            closeViewerForEntity(entered);
            recordBlock(DupeCategory.MOUNT_INVENTORY, null,
                    "Blocked chested entity entering vehicle while inventory open/mutated",
                    null);
            return;
        }

        Entity vehicle = event.getVehicle();
        if (isProtectedInventoryEntity(vehicle)) {
            UUID activeViewer = openEntityViewers.get(vehicle.getUniqueId());
            if (activeViewer != null && !activeViewer.equals(entered.getUniqueId())) {
                Player enteringPlayer = entered instanceof Player p ? p : null;
                if (!isBypassed(enteringPlayer)) {
                    event.setCancelled(true);
                    recordBlock(DupeCategory.MOUNT_INVENTORY, enteringPlayer,
                            "Blocked entering chested vehicle while another player views its inventory",
                            "&cCannot enter this vehicle while someone else is viewing its inventory.");
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityMount(EntityMountEvent event) {
        if (!enabled || !protectMountInventoryDupe) return;

        Entity rider = event.getEntity();
        Entity mount = event.getMount();

        if (isProtectedInventoryEntity(rider)
                && hasOpenOrRecentlyMutatedInventory(rider.getUniqueId(), ENTITY_MUTATION_WINDOW_NANOS)) {
            event.setCancelled(true);
            closeViewerForEntity(rider);
            recordBlock(DupeCategory.MOUNT_INVENTORY, null,
                    "Blocked mount with open inventory from riding another entity",
                    null);
            return;
        }

        if (isProtectedInventoryEntity(mount)) {
            UUID activeViewer = openEntityViewers.get(mount.getUniqueId());
            if (activeViewer != null && !activeViewer.equals(rider.getUniqueId())) {
                Player riderPlayer = rider instanceof Player p ? p : null;
                if (!isBypassed(riderPlayer)) {
                    event.setCancelled(true);
                    recordBlock(DupeCategory.MOUNT_INVENTORY, riderPlayer,
                            "Blocked mounting entity while another player views its inventory",
                            "&cCannot ride this mount while someone else is viewing its inventory.");
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityTeleport(EntityTeleportEvent event) {
        if (!enabled || !protectMountInventoryDupe) return;
        Entity entity = event.getEntity();
        if (!isProtectedInventoryEntity(entity)) return;

        UUID entityId = entity.getUniqueId();
        boolean hasViewer = openEntityViewers.containsKey(entityId);
        if (hasViewer || hasRecentEntityMutation(entityId, ENTITY_PORTAL_TELEPORT_RACE_NANOS)) {
            event.setCancelled(true);
            if (hasViewer) {
                closeViewerForEntity(entity);
            }
            recordBlock(DupeCategory.MOUNT_INVENTORY, null,
                    "Blocked mount teleport while inventory open/recently mutated",
                    null);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntitiesUnload(EntitiesUnloadEvent event) {
        if (!enabled || !protectMountInventoryDupe) return;
        long lockUntil = System.nanoTime() + ENTITY_LOCK_NANOS;
        for (Entity entity : event.getEntities()) {
            if (!isProtectedInventoryEntity(entity)) continue;
            UUID entityId = entity.getUniqueId();
            if (openEntityViewers.containsKey(entityId)) {
                deadOrRemovedEntities.put(entityId, lockUntil);
                closeViewerForEntity(entity);
                recordMitigation(DupeCategory.MOUNT_INVENTORY, null,
                        "Closed mount inventory on chunk entity unload",
                        null);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerEditBook(PlayerEditBookEvent event) {
        if (!enabled || !protectChunkOverloadDupe) return;
        Player player = event.getPlayer();
        if (isBypassed(player)) return;

        BookMeta meta = event.getNewBookMeta();
        String serializedMeta = readSerializedMetaString(meta);
        int serializedBytes = serializedMeta != null ? utf8ByteLength(serializedMeta) : 0;
        if (isWritableBookOversized(meta) || serializedBytes > maxItemDataBytes) {
            event.setCancelled(true);
            recordBlock(DupeCategory.CHUNK_OVERLOAD, player,
                    "Blocked oversized book edit (pages/byte overload)",
                    "&cThis book exceeds maximum safe page or data size limits.");
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        if (!enabled || !protectChunkOverloadDupe) return;
        Player player = event.getPlayer();
        if (isBypassed(player)) return;

        int handBytes = estimateItemDataBytes(event.getItemInHand(), 0);
        if (handBytes > maxItemDataBytes) {
            event.setCancelled(true);
            recordBlock(DupeCategory.CHUNK_OVERLOAD, player,
                    "Blocked placing container/item exceeding safe data budget (" + handBytes + "B)",
                    "&cThis block contains too much data to place safely.");
            return;
        }

        Block block = event.getBlock();
        Material placedType = block.getType();
        if (!isContainerMaterial(placedType)) return;

        ChunkCoord chunkCoord = ChunkCoord.ofBlock(block);
        if (handBytes > 0 && wouldExceedChunkDataBudget(chunkCoord, handBytes)) {
            event.setCancelled(true);
            recordBlock(DupeCategory.CHUNK_OVERLOAD, player,
                    "Blocked container placement exceeding chunk data byte budget",
                    "&cThis chunk has reached the safe container data limit.");
            return;
        }

        int[] counts = countChunkContainers(chunkCoord, block, placedType);
        if (counts == null) return;
        int containers = counts[0];
        int shulkers = counts[1];
        if (DupeBudgetPolicy.containerCapExceeded(containers, shulkers, isShulkerBox(placedType),
                maxContainersPerChunk, maxShulkersPerChunk)) {
            event.setCancelled(true);
            recordBlock(DupeCategory.CHUNK_OVERLOAD, player,
                    "Blocked container placement at chunk cap (containers=" + containers
                            + ", max=" + maxContainersPerChunk
                            + ", shulkers=" + shulkers + ")",
                    "&cThis chunk has reached the safe container/shulker density limit.");
        }
    }

    private int[] countChunkContainers(ChunkCoord chunkCoord, Block placed, Material placedType) {
        ChunkDataTracker tracker = resolveContainerCountTracker(chunkCoord, placed.getChunk());
        if (tracker == null) {
            return null;
        }
        return tracker.countsWithPendingPlacement(BlockCoord.of(placed), isShulkerBox(placedType));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerInteractEntity(PlayerInteractEntityEvent event) {
        if (!enabled) return;
        Player player = event.getPlayer();
        boolean bypassed = isBypassed(player);

        if (blockDeadOrDisconnecting(player, bypassed, event, "entity interaction", false)) {
            return;
        }

        if (protectChunkOverloadDupe && !bypassed && event.getRightClicked() instanceof ItemFrame) {
            PlayerInventory inv = player.getInventory();
            if (isItemDataOversized(inv.getItemInMainHand()) || isItemDataOversized(inv.getItemInOffHand())) {
                event.setCancelled(true);
                recordBlock(DupeCategory.CHUNK_OVERLOAD, player,
                        "Blocked inserting oversized item into ItemFrame",
                        "&cThis item exceeds safe chunk data size limits.");
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent event) {
        chunkDataEstimates.remove(ChunkCoord.of(event.getChunk()));
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onEntityPortal(EntityPortalEvent event) {
        if (!enabled) return;
        Entity entity = event.getEntity();

        if (protectPortalGravityDupe && entity instanceof FallingBlock falling) {
            event.setCancelled(true);
            handleFallingBlockPortalAttempt(falling, "portal transition");
            return;
        }

        if (protectMountInventoryDupe && isProtectedInventoryEntity(entity)) {
            UUID entityId = entity.getUniqueId();
            boolean hasViewer = openEntityViewers.containsKey(entityId);
            if (hasViewer || hasRecentEntityMutation(entityId, ENTITY_PORTAL_TELEPORT_RACE_NANOS)) {
                event.setCancelled(true);
                if (hasViewer) {
                    closeViewerForEntity(entity);
                }
                recordBlock(DupeCategory.MOUNT_INVENTORY, null,
                        "Blocked mount portal transition while inventory open/mutated",
                        null);
            }
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onEntityPortalEnter(EntityPortalEnterEvent event) {
        if (!enabled) return;
        Entity entity = event.getEntity();

        if (protectPortalGravityDupe && entity instanceof FallingBlock falling) {
            event.setCancelled(true);
            handleFallingBlockPortalAttempt(falling, "entering portal");
            return;
        }

        if (protectMountInventoryDupe && isProtectedInventoryEntity(entity)) {
            UUID entityId = entity.getUniqueId();
            boolean hasViewer = openEntityViewers.containsKey(entityId);
            if (hasViewer) {
                event.setCancelled(true);
                closeViewerForEntity(entity);
                recordBlock(DupeCategory.MOUNT_INVENTORY, null,
                        "Blocked mount entering portal while inventory open",
                        null);
            } else if (hasRecentEntityMutation(entityId, ENTITY_PORTAL_TELEPORT_RACE_NANOS)) {
                event.setCancelled(true);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityChangeBlock(EntityChangeBlockEvent event) {
        if (!enabled || !protectPortalGravityDupe) return;
        if (!(event.getEntity() instanceof FallingBlock falling)) return;

        if (isPortalBlock(event.getBlock().getType())) {
            event.setCancelled(true);
            handleFallingBlockPortalAttempt(falling, "converting inside portal block");
        }
    }

    private void handleFallingBlockPortalAttempt(FallingBlock falling, String reason) {
        UUID entityId = falling.getUniqueId();
        long now = System.nanoTime();
        Long existingUntil = neutralizedPortalEntities.get(entityId);
        if (existingUntil != null && isBeforeDeadline(existingUntil, now)) {
            return;
        }
        neutralizedPortalEntities.put(entityId, now + PORTAL_DEDUP_TTL_NANOS);
        neutralizeFallingBlock(falling);
        recordBlock(DupeCategory.PORTAL_GRAVITY, null,
                "Blocked FallingBlock " + reason + " (" + falling.getBlockData().getMaterial() + ")",
                null);
    }

    private static void neutralizeFallingBlock(FallingBlock falling) {
        try {
            falling.setDropItem(false);
        } catch (RuntimeException ignored) {
        }
        try {
            falling.remove();
        } catch (RuntimeException ignored) {
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockFromTo(BlockFromToEvent event) {
        if (!enabled || !protectStringTripwireDupe) return;
        if (!isFluid(event.getBlock().getType())) return;
        Block target = event.getToBlock();
        if (isTripwireOrHook(typeOf(target))) {
            event.setCancelled(true);
            recordBlock(DupeCategory.STRING_TRIPWIRE, null,
                    "Blocked fluid flow breaking tripwire/hook at " + formatBlock(target),
                    null);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlayerBucketEmpty(PlayerBucketEmptyEvent event) {
        if (!enabled || !protectStringTripwireDupe) return;
        Player player = event.getPlayer();
        if (isBypassed(player)) return;

        Block target = event.getBlock();
        Block fallbackTarget = event.getBlockClicked().getRelative(event.getBlockFace());

        if (isTripwireOrAdjacent(target) || isTripwireOrAdjacent(fallbackTarget)) {
            event.setCancelled(true);
            recordBlock(DupeCategory.STRING_TRIPWIRE, player,
                    "Blocked emptying bucket directly onto/adjacent to tripwire/hook",
                    "&cYou cannot empty fluid directly onto tripwire mechanisms.");
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockDispense(BlockDispenseEvent event) {
        if (!enabled || !protectStringTripwireDupe) return;
        ItemStack dispensed = event.getItem();
        if (!isLiquidBucket(dispensed.getType())) return;

        Block source = event.getBlock();
        if (source.getBlockData() instanceof Directional directional) {
            Block target = source.getRelative(directional.getFacing());
            if (isTripwireOrAdjacent(target)) {
                event.setCancelled(true);
                recordBlock(DupeCategory.STRING_TRIPWIRE, null,
                        "Blocked dispenser placing liquid onto tripwire/hook at " + formatBlock(target),
                        null);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlayerInteract(PlayerInteractEvent event) {
        if (!enabled) return;
        Player player = event.getPlayer();
        boolean bypassed = isBypassed(player);

        if (blockDeadOrDisconnecting(player, bypassed, event, "interaction", false)) {
            return;
        }

        if (protectStringTripwireDupe && !bypassed
                && event.getAction() == Action.RIGHT_CLICK_BLOCK
                && event.getClickedBlock() != null) {
            Block clicked = event.getClickedBlock();
            ItemStack item = event.getItem();
            if (isTripwireOrHook(clicked.getType()) && item != null && item.getType() == Material.SHEARS
                    && hasAdjacentFluid(clicked)) {
                event.setCancelled(true);
                recordBlock(DupeCategory.STRING_TRIPWIRE, player,
                        "Blocked shearing tripwire adjacent to fluid at " + formatBlock(clicked),
                        "&cShearing tripwire next to water or lava is disabled.");
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockPlaceMonitor(BlockPlaceEvent event) {
        if (!enabled) return;
        Block block = event.getBlock();
        Material type = block.getType();
        if (protectStringTripwireDupe && (type == Material.STRING || isTripwireOrHook(type))) {
            recentTripwireDropNanos.remove(BlockCoord.of(block));
        }
        if (protectChunkOverloadDupe && isContainerMaterial(type)) {
            int handBytes = estimateItemDataBytes(event.getItemInHand(), 0);
            recordPlacedContainerInChunk(ChunkCoord.ofBlock(block), BlockCoord.of(block),
                    Math.max(0, handBytes), isShulkerBox(type));
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockDropItem(BlockDropItemEvent event) {
        if (!enabled || !protectStringTripwireDupe) return;
        Player player = event.getPlayer();
        if (isBypassed(player)) return;

        Material blockType = event.getBlockState().getType();
        if (!isTripwireOrHook(blockType)) return;

        BlockCoord coord = BlockCoord.of(event.getBlock());
        long now = System.nanoTime();
        Long previousDrop = recentTripwireDropNanos.put(coord, now);
        boolean duplicateBurst = previousDrop != null
                && (now - previousDrop) < TRIPWIRE_DROP_COOLDOWN_NANOS;

        List<Item> drops = event.getItems();
        boolean keptPrimary = false;
        boolean clamped = false;
        Iterator<Item> it = drops.iterator();
        while (it.hasNext()) {
            Item drop = it.next();
            ItemStack stack = drop.getItemStack();
            Material dropType = stack.getType();
            if (dropType != Material.STRING && dropType != Material.TRIPWIRE_HOOK) continue;
            if (duplicateBurst || keptPrimary) {
                it.remove();
                clamped = true;
                continue;
            }
            keptPrimary = true;
            if (stack.getAmount() > 1) {
                ItemStack single = stack.clone();
                single.setAmount(1);
                drop.setItemStack(single);
                clamped = true;
            }
        }
        if (clamped) {
            recordBlock(DupeCategory.STRING_TRIPWIRE, player,
                    "Clamped excess tripwire drop to single item at " + formatBlock(event.getBlock()),
                    null);
        }
    }

    private ChunkDataTracker resolveTracker(ChunkCoord coord) {
        ChunkDataTracker tracker = chunkDataEstimates.get(coord);
        if (tracker != null && tracker.seedComplete) {
            return tracker;
        }
        World world = Bukkit.getWorld(coord.worldId());
        if (world == null || !isOwnedByCurrentRegion(world, coord.x(), coord.z())) {
            return tracker;
        }
        try {
            if (!world.isChunkLoaded(coord.x(), coord.z())) {
                return tracker;
            }
            return seedChunk(world.getChunkAt(coord.x(), coord.z()), tracker);
        } catch (RuntimeException ex) {
            return tracker;
        }
    }

    private ChunkDataTracker resolveContainerCountTracker(ChunkCoord coord, Chunk chunk) {
        ChunkDataTracker tracker = getOrCreateTracker(coord);
        if (tracker.countsSeeded) {
            return tracker;
        }
        synchronized (tracker.seedLock) {
            if (!tracker.countsSeeded) {
                BlockState[] tiles = readTileEntitiesNoSnapshot(chunk);
                if (tiles == null) {
                    return null;
                }
                tracker.seedContainerTypes(coord.worldId(), tiles);
            }
        }
        return tracker;
    }

    private ChunkDataTracker getOrCreateTracker(ChunkCoord chunkCoord) {
        ChunkDataTracker tracker = chunkDataEstimates.get(chunkCoord);
        if (tracker != null) {
            return tracker;
        }
        if (chunkDataEstimates.size() >= CHUNK_BYTES_CACHE_MAX) {
            evictOldestChunkEstimate();
        }
        ChunkDataTracker created = new ChunkDataTracker(System.nanoTime());
        ChunkDataTracker previous = chunkDataEstimates.putIfAbsent(chunkCoord, created);
        return previous != null ? previous : created;
    }

    private ChunkDataTracker seedChunk(Chunk chunk, ChunkDataTracker tracker) {
        ChunkCoord chunkCoord = ChunkCoord.of(chunk);
        if (tracker == null) {
            tracker = getOrCreateTracker(chunkCoord);
        }
        if (tracker.seedComplete) {
            return tracker;
        }

        synchronized (tracker.seedLock) {
            if (tracker.seedComplete) {
                return tracker;
            }
            BlockState[] tiles = readTileEntitiesNoSnapshot(chunk);
            if (tiles == null || tiles.length == 0) {
                tracker.seedContainerTypes(chunkCoord.worldId(), new BlockState[0]);
                tracker.seedComplete = true;
                tracker.seededContainers.clear();
                return tracker;
            }
            if (!tracker.countsSeeded) {
                tracker.seedContainerTypes(chunkCoord.worldId(), tiles);
            }
            long deadline = System.nanoTime() + CHUNK_SEED_BUDGET_NANOS;
            int containerLimit = Math.max(16, chunkSeedMaxContainers);
            int inspected = 0;
            boolean deferred = false;
            for (BlockState state : tiles) {
                if (!isContainerMaterial(state.getType())) continue;
                BlockCoord blockCoord = new BlockCoord(chunkCoord.worldId(), state.getX(), state.getY(), state.getZ());
                if (tracker.seededContainers.contains(blockCoord)) continue;
                if (inspected >= containerLimit || (deadline - System.nanoTime()) <= 0L) {
                    deferred = true;
                    break;
                }
                inspected++;
                int containerBytes = estimateContainerStateBytes(state);
                if (containerBytes < 0) {
                    int conservative = Math.min(Math.min(maxContainerDataBytes, maxChunkDataBytes),
                            Math.max(4096, maxItemDataBytes / 2));
                    tracker.setContainerBytes(blockCoord, conservative, System.nanoTime());
                    deferred = true;
                } else {
                    tracker.setContainerBytes(blockCoord, containerBytes, System.nanoTime());
                    tracker.seededContainers.add(blockCoord);
                }
            }
            if (deferred) {
                warnChunkSeedDeferral(chunkCoord, inspected, containerLimit);
            } else {
                tracker.seedComplete = true;
                tracker.seededContainers.clear();
            }
        }
        return tracker;
    }

    private void warnChunkSeedDeferral(ChunkCoord coord, int inspected, int containerLimit) {
        if (!chunkSeedTruncationWarned.compareAndSet(false, true)) return;
        plugin.getLogger().info("[DupeProtection] Chunk data scan for chunk "
                + coord.x() + "," + coord.z()
                + " inspected " + inspected + " container(s) (pass limit " + containerLimit
                + ") and will incrementally complete remaining containers on subsequent checks.");
    }

    private int estimateContainerStateBytes(BlockState state) {
        if (!(state instanceof InventoryHolder holder)) return 0;
        int cap = Math.min(maxContainerDataBytes, maxChunkDataBytes);
        long bytes = 0L;
        try {
            Inventory inventory = holder.getInventory();
            for (ItemStack stack : inventory.getContents()) {
                if (stack == null || stack.getType().isAir()) continue;
                bytes += Math.max(NESTED_ITEM_OVERHEAD_BYTES, estimateItemDataBytes(stack, 0));
                if (bytes >= cap) {
                    return cap;
                }
            }
        } catch (RuntimeException ignored) {
            return -1;
        }
        return (int) Math.min(cap, bytes);
    }

    private PerformanceImpactAnalyzer.Timing startTiming(String category) {
        PerformanceImpactAnalyzer analyzer = plugin.getPerformanceAnalyzer();
        return analyzer != null ? analyzer.startTiming(category) : null;
    }

    private void registerContainerViewer(UUID playerId, List<BlockCoord> coords) {
        synchronized (containerViewerLock) {
            Set<BlockCoord> tracked = viewerToContainerBlocks.computeIfAbsent(
                    playerId, ignored -> ConcurrentHashMap.newKeySet());
            for (BlockCoord coord : coords) {
                tracked.add(coord);
                openContainerViewers.computeIfAbsent(coord, ignored -> ConcurrentHashMap.newKeySet()).add(playerId);
            }
        }
    }

    private void unregisterContainerViewer(UUID playerId) {
        synchronized (containerViewerLock) {
            Set<BlockCoord> tracked = viewerToContainerBlocks.remove(playerId);
            if (tracked == null || tracked.isEmpty()) return;
            for (BlockCoord coord : tracked) {
                Set<UUID> viewers = openContainerViewers.get(coord);
                if (viewers != null) {
                    viewers.remove(playerId);
                    if (viewers.isEmpty()) {
                        openContainerViewers.remove(coord, viewers);
                    }
                }
            }
        }
    }

    private void unregisterContainerViewer(UUID playerId, List<BlockCoord> closedCoords) {
        synchronized (containerViewerLock) {
            Set<BlockCoord> tracked = viewerToContainerBlocks.get(playerId);
            if (tracked == null || tracked.isEmpty()) return;
            for (BlockCoord coord : closedCoords) {
                if (!tracked.remove(coord)) continue;
                Set<UUID> viewers = openContainerViewers.get(coord);
                if (viewers != null) {
                    viewers.remove(playerId);
                    if (viewers.isEmpty()) {
                        openContainerViewers.remove(coord, viewers);
                    }
                }
            }
            if (tracked.isEmpty()) {
                viewerToContainerBlocks.remove(playerId, tracked);
            }
        }
    }

    private boolean hasContainerViewers(BlockCoord coord) {
        Set<UUID> viewers = openContainerViewers.get(coord);
        return viewers != null && !viewers.isEmpty();
    }

    private boolean closeContainerViewers(BlockCoord coord) {
        List<UUID> removedViewers;
        synchronized (containerViewerLock) {
            Set<UUID> viewers = openContainerViewers.remove(coord);
            if (viewers == null || viewers.isEmpty()) {
                return false;
            }
            removedViewers = new ArrayList<>(viewers);
            for (UUID viewerId : removedViewers) {
                Set<BlockCoord> viewerBlocks = viewerToContainerBlocks.get(viewerId);
                if (viewerBlocks != null) {
                    viewerBlocks.remove(coord);
                    if (viewerBlocks.isEmpty()) {
                        viewerToContainerBlocks.remove(viewerId, viewerBlocks);
                    }
                }
            }
        }
        for (UUID viewerId : removedViewers) {
            scheduleCloseInventory(viewerId);
        }
        return true;
    }

    private boolean claimEntityViewer(UUID playerId, UUID entityId, boolean bypassed) {
        synchronized (entityViewerLock) {
            UUID existing = openEntityViewers.get(entityId);
            if (existing != null && !existing.equals(playerId)) {
                if (!bypassed) {
                    return false;
                }
                viewerToEntity.remove(existing, entityId);
            }
            UUID previousEntity = viewerToEntity.put(playerId, entityId);
            if (previousEntity != null && !previousEntity.equals(entityId)) {
                openEntityViewers.remove(previousEntity, playerId);
            }
            openEntityViewers.put(entityId, playerId);
            return true;
        }
    }

    private boolean anyContainerLocked(List<BlockCoord> coords) {
        long now = System.nanoTime();
        for (BlockCoord coord : coords) {
            Long until = lockedContainersUntilNanos.get(coord);
            if (until != null) {
                if (isBeforeDeadline(until, now)) {
                    return true;
                }
                lockedContainersUntilNanos.remove(coord, until);
            }
        }
        return false;
    }

    private boolean allContainersPhysicallyIntact(List<BlockCoord> coords) {
        long now = System.nanoTime();
        for (BlockCoord coord : coords) {
            Long verifiedAt = lastPhysicalVerifyNanos.get(coord);
            if (verifiedAt != null && (now - verifiedAt) < PHYSICAL_INTACT_RECHECK_NANOS) {
                continue;
            }
            World world = Bukkit.getWorld(coord.worldId());
            if (world == null) return false;
            int chunkX = coord.x() >> 4;
            int chunkZ = coord.z() >> 4;
            if (!isOwnedByCurrentRegion(world, chunkX, chunkZ)) continue;
            if (!world.isChunkLoaded(chunkX, chunkZ)) return false;
            if (!isContainerMaterial(world.getBlockAt(coord.x(), coord.y(), coord.z()).getType())) {
                lastPhysicalVerifyNanos.remove(coord);
                return false;
            }
            lastPhysicalVerifyNanos.put(coord, now);
        }
        return true;
    }

    private static InventoryHolder holderOf(Inventory inventory) {
        try {
            return inventory.getHolder(false);
        } catch (RuntimeException | LinkageError ignored) {
            return inventory.getHolder();
        }
    }

    private static List<BlockCoord> extractContainerCoords(InventoryHolder holder) {
        if (holder instanceof DoubleChest doubleChest) {
            List<BlockCoord> coords = new ArrayList<>(2);
            addHolderCoord(coords, doubleChest.getLeftSide(false));
            addHolderCoord(coords, doubleChest.getRightSide(false));
            if (coords.isEmpty()) {
                Location loc = doubleChest.getLocation();
                if (loc != null && loc.getWorld() != null) {
                    coords.add(new BlockCoord(loc.getWorld().getUID(), loc.getBlockX(), loc.getBlockY(), loc.getBlockZ()));
                }
            }
            return coords;
        }
        if (holder instanceof BlockInventoryHolder blockHolder) {
            return List.of(BlockCoord.of(blockHolder.getBlock()));
        }
        return List.of();
    }

    private static void addHolderCoord(List<BlockCoord> target, InventoryHolder side) {
        if (side instanceof BlockInventoryHolder blockHolder) {
            target.add(BlockCoord.of(blockHolder.getBlock()));
        }
    }

    private static Entity extractProtectedEntity(InventoryHolder holder) {
        if (holder instanceof Entity entity && isProtectedInventoryEntity(entity)) {
            return entity;
        }
        return null;
    }

    private static boolean isProtectedInventoryEntity(Entity entity) {
        return entity instanceof ChestedHorse
                || entity instanceof ChestBoat
                || entity instanceof StorageMinecart
                || entity instanceof HopperMinecart
                || CHESTED_RAFT_TYPES.contains(entity.getType());
    }

    private void unregisterEntityViewer(UUID playerId) {
        synchronized (entityViewerLock) {
            UUID entityId = viewerToEntity.remove(playerId);
            if (entityId != null) {
                openEntityViewers.remove(entityId, playerId);
            }
        }
    }

    private void unregisterEntityViewer(UUID playerId, UUID expectedEntityId) {
        synchronized (entityViewerLock) {
            UUID current = viewerToEntity.get(playerId);
            if (current == null || (expectedEntityId != null && !current.equals(expectedEntityId))) {
                return;
            }
            viewerToEntity.remove(playerId, current);
            openEntityViewers.remove(current, playerId);
        }
    }

    private boolean isEntityLockedDead(UUID entityId) {
        Long until = deadOrRemovedEntities.get(entityId);
        if (until == null) return false;
        if (isBeforeDeadline(until, System.nanoTime())) return true;
        deadOrRemovedEntities.remove(entityId, until);
        return false;
    }

    private boolean hasRecentEntityMutation(UUID entityId) {
        return hasRecentEntityMutation(entityId, ENTITY_MUTATION_WINDOW_NANOS);
    }

    private boolean hasRecentEntityMutation(UUID entityId, long windowNanos) {
        Long ts = lastEntityMutationNanos.get(entityId);
        return ts != null && (System.nanoTime() - ts) < windowNanos;
    }

    private boolean validateMountViewerSession(Player player, Entity entity) {
        UUID entityId = entity.getUniqueId();
        UUID playerId = player.getUniqueId();
        if (!entity.isValid() || entity.isDead() || isEntityLockedDead(entityId)) {
            return false;
        }
        if (entity.getVehicle() != null) {
            return false;
        }
        World playerWorld = player.getWorld();
        if (!playerWorld.equals(entity.getWorld())) {
            return false;
        }
        if (player.getLocation().distanceSquared(entity.getLocation()) > MAX_ENTITY_INTERACT_DISTANCE_SQ) {
            return false;
        }
        UUID owner = openEntityViewers.get(entityId);
        return owner == null || owner.equals(playerId);
    }

    private void closeViewerForEntity(Entity entity) {
        UUID entityId = entity.getUniqueId();
        UUID viewerId;
        synchronized (entityViewerLock) {
            viewerId = openEntityViewers.remove(entityId);
            if (viewerId == null) {
                return;
            }
            viewerToEntity.remove(viewerId, entityId);
        }
        scheduleCloseInventory(viewerId);
    }

    private static void closeInventoryNow(Player player) {
        try {
            player.closeInventory();
        } catch (RuntimeException ignored) {
        }
    }

    private void scheduleCloseInventory(Player player) {
        scheduleCloseInventory(player.getUniqueId());
    }

    private void scheduleCloseInventory(UUID playerId) {
        Player player = Bukkit.getPlayer(playerId);
        if (player == null || !player.isOnline()) return;

        Runnable task = () -> {
            if (player.isOnline()) {
                closeInventoryNow(player);
            }
        };

        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        if (scheduler != null) {
            SchedulerAdapter.TaskHandle handle = scheduler.isFolia()
                    ? scheduler.runEntity(player, task)
                    : scheduler.runGlobal(task);
            if (handle != null && !handle.isCancelled()) {
                return;
            }
        }
        if (inventoryCloseFallbackWarned.compareAndSet(false, true)) {
            plugin.getLogger().warning("[DupeProtection] Could not schedule an inventory close for "
                    + player.getName() + ": the scheduler adapter is unavailable or rejected the task.");
        }
    }

    private static boolean isContainerTopInventory(Inventory topInventory, InventoryHolder holder) {
        if (holder == null || holder instanceof Player) return false;
        return holder instanceof BlockInventoryHolder
                || holder instanceof DoubleChest
                || (holder instanceof Entity e && isProtectedInventoryEntity(e));
    }

    private static boolean affectsTopContainer(InventoryClickEvent event, int topSize) {
        int rawSlot = event.getRawSlot();
        if (rawSlot >= 0 && rawSlot < topSize) {
            return true;
        }
        if (event.isShiftClick() && rawSlot >= topSize) {
            return true;
        }
        return event.getClick() == ClickType.DOUBLE_CLICK
                || event.getAction() == InventoryAction.COLLECT_TO_CURSOR;
    }

    private static boolean dragTargetsTop(InventoryDragEvent event, int topSize) {
        for (int rawSlot : event.getRawSlots()) {
            if (rawSlot >= 0 && rawSlot < topSize) {
                return true;
            }
        }
        return false;
    }

    private boolean checkOversizedItemsInClick(InventoryClickEvent event,
                                              Player player,
                                              Inventory topInventory,
                                              InventoryHolder holder,
                                              boolean containerTop) {
        int topSize = topInventory.getSize();
        int rawSlot = event.getRawSlot();
        boolean clickedTop = containerTop && rawSlot >= 0 && rawSlot < topSize;
        boolean shiftIntoTop = containerTop && event.isShiftClick() && rawSlot >= topSize;

        ItemStack cursor = event.getCursor();
        int cursorBytes = estimateItemDataBytes(cursor, 0);
        if (cursorBytes > maxItemDataBytes) {
            return true;
        }

        ItemStack current = event.getCurrentItem();
        int currentBytes = estimateItemDataBytes(current, 0);
        if (currentBytes > maxItemDataBytes) {
            return true;
        }

        PlayerInventory playerInv = player.getInventory();
        ClickType clickType = event.getClick();
        int swapBytes = -1;

        if (clickType == ClickType.NUMBER_KEY) {
            int hotbar = event.getHotbarButton();
            if (hotbar >= 0 && hotbar < 9) {
                swapBytes = estimateItemDataBytes(playerInv.getItem(hotbar), 0);
                if (swapBytes > maxItemDataBytes) {
                    return true;
                }
            } else {
                swapBytes = 0;
            }
        } else if (clickType == ClickType.SWAP_OFFHAND) {
            swapBytes = estimateItemDataBytes(playerInv.getItemInOffHand(), 0);
            if (swapBytes > maxItemDataBytes) {
                return true;
            }
        }

        boolean doubleClick = clickType == ClickType.DOUBLE_CLICK
                || event.getAction() == InventoryAction.COLLECT_TO_CURSOR;
        if (containerTop && (clickedTop || shiftIntoTop || doubleClick)) {
            int netDelta = cacheAndGetClickNetDelta(
                    event, player, topInventory, cursorBytes, currentBytes, swapBytes);
            return (clickedTop || shiftIntoTop)
                    && netDelta > 0
                    && wouldOverflowContainerOrChunk(
                            topInventory, holder, rawSlot, shiftIntoTop, shiftIntoTop ? current : null, netDelta);
        }

        return false;
    }

    private int cacheAndGetClickNetDelta(InventoryClickEvent event,
                                         Player player,
                                         Inventory topInventory,
                                         int cursorBytes,
                                         int currentBytes,
                                         int swapBytes) {
        ClickDeltaSlot slot = threadLocalClickDelta.get();
        long epoch = clickDeltaEpoch.get();
        Integer existing = slot.getIfMatches(event, epoch);
        if (existing != null) {
            return existing;
        }
        int delta = computeClickNetDelta(event, player, topInventory, cursorBytes, currentBytes, swapBytes);
        slot.store(event, epoch, delta);
        return delta;
    }

    private int consumeClickNetDelta(InventoryClickEvent event, Player player, Inventory topInventory) {
        ClickDeltaSlot slot = threadLocalClickDelta.get();
        Integer cached = slot.consumeIfMatches(event, clickDeltaEpoch.get());
        if (cached != null) {
            return cached;
        }
        return computeClickNetDelta(event, player, topInventory, -1, -1, -1);
    }

    private int computeClickNetDelta(InventoryClickEvent event,
                                     Player player,
                                     Inventory topInventory,
                                     int precomputedCursorBytes,
                                     int precomputedCurrentBytes,
                                     int precomputedSwapBytes) {
        int topSize = topInventory.getSize();
        int rawSlot = event.getRawSlot();
        boolean clickedTop = rawSlot >= 0 && rawSlot < topSize;
        boolean shiftIntoTop = event.isShiftClick() && rawSlot >= topSize;

        ItemStack current = event.getCurrentItem();
        int currentBytes = precomputedCurrentBytes >= 0
                ? precomputedCurrentBytes
                : estimateItemDataBytes(current, 0);

        if (shiftIntoTop) {
            return Math.max(0, currentBytes);
        }

        ClickType clickType = event.getClick();
        if (clickType == ClickType.DOUBLE_CLICK || event.getAction() == InventoryAction.COLLECT_TO_CURSOR) {
            return computeDoubleClickDelta(topInventory, event.getCursor(), current, topSize, rawSlot);
        }

        if (!clickedTop) {
            return 0;
        }

        PlayerInventory playerInv = player.getInventory();

        if (clickType == ClickType.NUMBER_KEY) {
            int hotbar = event.getHotbarButton();
            if (hotbar >= 0 && hotbar < 9) {
                int hotbarBytes = precomputedSwapBytes >= 0
                        ? precomputedSwapBytes
                        : estimateItemDataBytes(playerInv.getItem(hotbar), 0);
                return hotbarBytes - currentBytes;
            }
            return 0;
        }

        if (clickType == ClickType.SWAP_OFFHAND) {
            int offhandBytes = precomputedSwapBytes >= 0
                    ? precomputedSwapBytes
                    : estimateItemDataBytes(playerInv.getItemInOffHand(), 0);
            return offhandBytes - currentBytes;
        }

        if (clickType == ClickType.SHIFT_LEFT || clickType == ClickType.SHIFT_RIGHT) {
            if (currentBytes <= 0 || !canFitFullStackInPlayerStorage(playerInv, current)) {
                return 0;
            }
            return -currentBytes;
        }

        if (clickType == ClickType.CONTROL_DROP) {
            return -currentBytes;
        }

        if (clickType == ClickType.DROP) {
            if (current != null && current.getAmount() > 1) {
                return 0;
            }
            return -currentBytes;
        }

        ItemStack cursor = event.getCursor();
        int cursorBytes = precomputedCursorBytes >= 0
                ? precomputedCursorBytes
                : estimateItemDataBytes(cursor, 0);
        if (cursor == null || cursor.getType().isAir()) {
            InventoryAction action = event.getAction();
            if ((action == InventoryAction.PICKUP_HALF
                    || action == InventoryAction.PICKUP_ONE
                    || action == InventoryAction.PICKUP_SOME)
                    && current != null && current.getAmount() > 1) {
                return 0;
            }
            return -currentBytes;
        }
        if (current == null || current.getType().isAir()) {
            return cursorBytes;
        }
        if (current.isSimilar(cursor)) {
            return Math.max(0, cursorBytes - currentBytes);
        }
        return cursorBytes - currentBytes;
    }

    private static boolean canFitFullStackInPlayerStorage(PlayerInventory playerInv, ItemStack incoming) {
        if (playerInv == null) {
            return false;
        }
        return canFitFullStack(playerInv.getStorageContents(), incoming);
    }

    static boolean canFitFullStack(ItemStack[] contents, ItemStack incoming) {
        if (contents == null || incoming == null || incoming.getType().isAir()) {
            return false;
        }
        int needed = incoming.getAmount();
        if (needed <= 0) {
            return false;
        }
        int maxStack = Math.max(1, incoming.getMaxStackSize());
        int limit = Math.min(36, contents.length);
        int freeCapacity = 0;
        for (int i = 0; i < limit; i++) {
            ItemStack existing = contents[i];
            if (existing == null || existing.getType().isAir()) {
                freeCapacity += maxStack;
            } else if (existing.getAmount() < maxStack && incoming.isSimilar(existing)) {
                freeCapacity += maxStack - existing.getAmount();
            }
            if (freeCapacity >= needed) {
                return true;
            }
        }
        return false;
    }

    private int computeDoubleClickDelta(Inventory topInventory,
                                        ItemStack cursor,
                                        ItemStack current,
                                        int topSize,
                                        int rawSlot) {
        if (topSize <= 0) {
            return 0;
        }
        boolean hasCursor = cursor != null && !cursor.getType().isAir();
        ItemStack target = hasCursor ? cursor : current;
        if (target == null || target.getType().isAir()) {
            return 0;
        }
        int maxStack = Math.max(1, target.getMaxStackSize());
        int initialCursorAmount = hasCursor ? Math.max(0, cursor.getAmount()) : 0;
        int remaining = Math.max(0, maxStack - initialCursorAmount);
        if (remaining <= 0) {
            return 0;
        }

        long removedBytes = 0L;
        boolean clickedTopSlotFirst = !hasCursor && rawSlot >= 0 && rawSlot < topSize
                && current != null && !current.getType().isAir();
        if (clickedTopSlotFirst) {
            int picked = Math.min(remaining, current.getAmount());
            if (picked >= current.getAmount()) {
                removedBytes += estimateItemDataBytes(current, 0);
            }
            remaining -= picked;
        }

        for (int slot = 0; slot < topSize && remaining > 0; slot++) {
            if (clickedTopSlotFirst && slot == rawSlot) {
                continue;
            }
            ItemStack slotItem = topInventory.getItem(slot);
            if (slotItem == null || slotItem.getType().isAir() || !target.isSimilar(slotItem)) {
                continue;
            }
            int take = Math.min(remaining, slotItem.getAmount());
            if (take >= slotItem.getAmount()) {
                removedBytes += estimateItemDataBytes(slotItem, 0);
            }
            remaining -= take;
        }
        return (int) -Math.min(OVERSIZED_ITEM_BYTES, removedBytes);
    }

    private boolean wouldDragOverflowContainerOrChunk(InventoryDragEvent event,
                                                      Inventory topInventory,
                                                      InventoryHolder holder,
                                                      int cursorBytes) {
        int topSize = topInventory.getSize();
        List<ContainerSlice> slices = extractContainerSlices(topInventory, holder);
        DragDelta dragDelta = computeDragSliceDeltas(event, topInventory, slices, cursorBytes);
        threadLocalDragDelta.get().store(event, clickDeltaEpoch.get(), dragDelta);

        if (dragDelta.totalNetDelta() <= 0L) {
            return false;
        }
        long totalContainerBytes = sumInventoryBytes(topInventory, 0, topSize);
        if (totalContainerBytes + dragDelta.totalNetDelta() > maxContainerDataBytes) {
            return true;
        }

        for (Map.Entry<ContainerSlice, Long> entry : dragDelta.sliceDeltas().entrySet()) {
            long sliceDelta = entry.getValue();
            if (sliceDelta <= 0L) continue;
            ContainerSlice slice = entry.getKey();
            long sliceCurrent = slices.size() == 1
                    ? totalContainerBytes
                    : sumInventoryBytes(topInventory, slice.startSlot(), slice.endSlotExclusive());
            if (wouldSliceExceedChunkBudget(slice, sliceCurrent + sliceDelta)) {
                return true;
            }
        }
        return false;
    }

    private void commitDragDelta(InventoryDragEvent event, Inventory topInventory, InventoryHolder holder) {
        DragDelta dragDelta = threadLocalDragDelta.get().consumeIfMatches(event, clickDeltaEpoch.get());
        if (dragDelta == null) {
            List<ContainerSlice> slices = extractContainerSlices(topInventory, holder);
            if (slices.isEmpty()) return;
            int cursorBytes = estimateItemDataBytes(event.getOldCursor(), 0);
            dragDelta = computeDragSliceDeltas(event, topInventory, slices, cursorBytes);
        }
        for (Map.Entry<ContainerSlice, Long> entry : dragDelta.sliceDeltas().entrySet()) {
            ContainerSlice slice = entry.getKey();
            long delta = entry.getValue();
            if (delta == 0L || addContainerBytesIfTracked(slice.chunkCoord(), slice.coord(), delta)) {
                continue;
            }
            ChunkDataTracker existingTracker = chunkDataEstimates.get(slice.chunkCoord());
            if (delta < 0L && (existingTracker == null || !existingTracker.seedComplete)) {
                continue;
            }
            long sliceCurrent = (existingTracker != null && existingTracker.seedComplete)
                    ? 0L
                    : sumInventoryBytes(topInventory, slice.startSlot(), slice.endSlotExclusive());
            long updatedBytes = Math.max(0L, sliceCurrent + delta);
            if (updatedBytes == 0L && existingTracker == null) {
                continue;
            }
            setContainerBytesInChunk(slice.chunkCoord(), slice.coord(), updatedBytes);
        }
    }

    private DragDelta computeDragSliceDeltas(InventoryDragEvent event,
                                             Inventory topInventory,
                                             List<ContainerSlice> slices,
                                             int cursorBytes) {
        int topSize = topInventory.getSize();
        long totalNetDelta = 0L;
        Map<ContainerSlice, Long> sliceDeltas = new LinkedHashMap<>(2);

        Map<Integer, ItemStack> newItems = event.getNewItems();
        if (!newItems.isEmpty()) {
            for (Map.Entry<Integer, ItemStack> entry : newItems.entrySet()) {
                int slot = entry.getKey();
                if (slot < 0 || slot >= topSize) continue;
                int newBytes = estimateItemDataBytes(entry.getValue(), 0);
                int oldBytes = estimateItemDataBytes(topInventory.getItem(slot), 0);
                long delta = (long) newBytes - oldBytes;
                totalNetDelta += delta;
                ContainerSlice slice = findSliceForSlot(slices, slot);
                if (slice != null) {
                    sliceDeltas.merge(slice, delta, Long::sum);
                }
            }
        } else {
            for (int rawSlot : event.getRawSlots()) {
                if (rawSlot < 0 || rawSlot >= topSize) continue;
                int oldBytes = estimateItemDataBytes(topInventory.getItem(rawSlot), 0);
                long delta = (long) cursorBytes - oldBytes;
                totalNetDelta += delta;
                ContainerSlice slice = findSliceForSlot(slices, rawSlot);
                if (slice != null) {
                    sliceDeltas.merge(slice, delta, Long::sum);
                }
            }
        }
        return new DragDelta(totalNetDelta, sliceDeltas);
    }

    private boolean wouldOverflowContainerOrChunk(Inventory container,
                                                  InventoryHolder holder,
                                                  int rawSlot,
                                                  boolean shiftIntoTop,
                                                  ItemStack incomingItem,
                                                  int netDelta) {
        if (netDelta <= 0) {
            return false;
        }
        long containerTotal = sumInventoryBytes(container, 0, container.getSize());
        if (containerTotal + netDelta > maxContainerDataBytes) {
            return true;
        }

        List<ContainerSlice> slices = extractContainerSlices(container, holder);
        if (slices.isEmpty()) {
            return false;
        }
        ContainerSlice targetSlice = resolveTargetSlice(slices, container, rawSlot, shiftIntoTop, incomingItem);
        if (targetSlice == null) {
            return false;
        }
        long sliceCurrent = slices.size() == 1
                ? containerTotal
                : sumInventoryBytes(container, targetSlice.startSlot(), targetSlice.endSlotExclusive());
        return wouldSliceExceedChunkBudget(targetSlice, sliceCurrent + netDelta);
    }

    private void commitContainerDelta(Inventory container,
                                      InventoryHolder holder,
                                      int rawSlot,
                                      boolean shiftIntoTop,
                                      ItemStack incomingItem,
                                      int netDelta) {
        if (netDelta == 0) {
            return;
        }
        List<ContainerSlice> slices = extractContainerSlices(container, holder);
        if (slices.isEmpty()) {
            return;
        }
        ContainerSlice targetSlice = resolveTargetSlice(slices, container, rawSlot, shiftIntoTop, incomingItem);
        if (targetSlice == null) {
            return;
        }
        if (addContainerBytesIfTracked(targetSlice.chunkCoord(), targetSlice.coord(), netDelta)) {
            return;
        }
        ChunkDataTracker existingTracker = chunkDataEstimates.get(targetSlice.chunkCoord());
        if (netDelta < 0 && (existingTracker == null || !existingTracker.seedComplete)) {
            return;
        }
        long sliceCurrent = (existingTracker != null && existingTracker.seedComplete)
                ? 0L
                : sumInventoryBytes(container, targetSlice.startSlot(), targetSlice.endSlotExclusive());
        long updatedBytes = Math.max(0L, sliceCurrent + netDelta);
        if (updatedBytes == 0L && existingTracker == null) {
            return;
        }
        setContainerBytesInChunk(targetSlice.chunkCoord(), targetSlice.coord(), updatedBytes);
    }

    private long sumInventoryBytes(Inventory inventory, int startSlot, int endSlotExclusive) {
        long total = 0L;
        ItemStack[] contents = inventory.getContents();
        int limit = Math.min(endSlotExclusive, contents.length);
        for (int i = Math.max(0, startSlot); i < limit; i++) {
            ItemStack existing = contents[i];
            if (existing == null || existing.getType().isAir()) continue;
            total += estimateItemDataBytes(existing, 0);
        }
        return total;
    }

    private boolean wouldSliceExceedChunkBudget(ContainerSlice slice, long updatedSliceBytes) {
        ChunkDataTracker tracker = resolveTracker(slice.chunkCoord());
        long otherBytes = tracker != null ? tracker.sumExcluding(slice.coord()) : 0L;
        return DupeBudgetPolicy.exceedsTotal(otherBytes, updatedSliceBytes, maxChunkDataBytes);
    }

    private boolean wouldExceedChunkDataBudget(ChunkCoord coord, int incomingBytes) {
        ChunkDataTracker tracker = resolveTracker(coord);
        long establishedBytes = tracker != null ? tracker.sumAll() : 0L;
        return DupeBudgetPolicy.exceedsByDelta(establishedBytes, incomingBytes, maxChunkDataBytes);
    }

    private boolean addContainerBytesIfTracked(ChunkCoord chunkCoord, BlockCoord containerCoord, long delta) {
        ChunkDataTracker tracker = chunkDataEstimates.get(chunkCoord);
        return tracker != null && tracker.addContainerBytes(containerCoord, delta, System.nanoTime());
    }

    private void setContainerBytesInChunk(ChunkCoord chunkCoord, BlockCoord containerCoord, long bytes) {
        ChunkDataTracker tracker = resolveTracker(chunkCoord);
        if (tracker != null) {
            tracker.setContainerBytes(containerCoord, bytes, System.nanoTime());
        }
    }

    private void recordPlacedContainerInChunk(ChunkCoord chunkCoord, BlockCoord containerCoord,
                                              long bytes, boolean shulker) {
        ChunkDataTracker tracker = resolveTracker(chunkCoord);
        if (tracker != null) {
            tracker.recordPlacedContainer(containerCoord, bytes, shulker, System.nanoTime());
        }
    }

    private void removeContainerFromChunkEstimate(Block block) {
        BlockCoord blockCoord = BlockCoord.of(block);
        lastPhysicalVerifyNanos.remove(blockCoord);
        ChunkDataTracker tracker = chunkDataEstimates.get(ChunkCoord.ofBlock(block));
        if (tracker != null) {
            tracker.removeContainer(blockCoord, System.nanoTime());
        }
    }

    private void evictOldestChunkEstimate() {
        long now = System.nanoTime();
        ChunkCoord oldestKey = null;
        ChunkDataTracker oldestVal = null;
        long maxAge = Long.MIN_VALUE;
        for (Map.Entry<ChunkCoord, ChunkDataTracker> entry : chunkDataEstimates.entrySet()) {
            ChunkDataTracker tracker = entry.getValue();
            long age = now - tracker.updatedAtNanos;
            if (age > maxAge) {
                maxAge = age;
                oldestKey = entry.getKey();
                oldestVal = tracker;
            }
        }
        if (oldestKey != null) {
            chunkDataEstimates.remove(oldestKey, oldestVal);
        }
    }

    private static List<ContainerSlice> extractContainerSlices(Inventory container, InventoryHolder holder) {
        if (holder instanceof DoubleChest doubleChest) {
            int size = container.getSize();
            int half = size / 2;
            List<ContainerSlice> slices = new ArrayList<>(2);
            if (doubleChest.getLeftSide(false) instanceof BlockInventoryHolder left) {
                BlockCoord leftCoord = BlockCoord.of(left.getBlock());
                slices.add(new ContainerSlice(leftCoord, ChunkCoord.ofBlockCoord(leftCoord), 0, half));
            }
            if (doubleChest.getRightSide(false) instanceof BlockInventoryHolder right) {
                BlockCoord rightCoord = BlockCoord.of(right.getBlock());
                slices.add(new ContainerSlice(rightCoord, ChunkCoord.ofBlockCoord(rightCoord), half, size));
            }
            if (!slices.isEmpty()) {
                return slices;
            }
            Location loc = doubleChest.getLocation();
            if (loc != null && loc.getWorld() != null) {
                BlockCoord coord = new BlockCoord(loc.getWorld().getUID(), loc.getBlockX(), loc.getBlockY(), loc.getBlockZ());
                return List.of(new ContainerSlice(coord, ChunkCoord.ofBlockCoord(coord), 0, size));
            }
            return List.of();
        }
        if (holder instanceof BlockInventoryHolder blockHolder) {
            BlockCoord coord = BlockCoord.of(blockHolder.getBlock());
            return List.of(new ContainerSlice(coord, ChunkCoord.ofBlockCoord(coord), 0, container.getSize()));
        }
        return List.of();
    }

    private static ContainerSlice resolveTargetSlice(List<ContainerSlice> slices,
                                                     Inventory container,
                                                     int rawSlot,
                                                     boolean shiftIntoTop,
                                                     ItemStack incomingItem) {
        if (slices.size() == 1) return slices.get(0);
        if (!shiftIntoTop && rawSlot >= 0) {
            ContainerSlice bySlot = findSliceForSlot(slices, rawSlot);
            if (bySlot != null) return bySlot;
        }
        ItemStack[] contents = container.getContents();
        if (incomingItem != null && !incomingItem.getType().isAir()) {
            int maxStack = Math.max(1, incomingItem.getMaxStackSize());
            for (ContainerSlice slice : slices) {
                int limit = Math.min(slice.endSlotExclusive(), contents.length);
                for (int i = slice.startSlot(); i < limit; i++) {
                    ItemStack existing = contents[i];
                    if (existing != null && !existing.getType().isAir()
                            && existing.getAmount() < maxStack
                            && incomingItem.isSimilar(existing)) {
                        return slice;
                    }
                }
            }
        }
        for (ContainerSlice slice : slices) {
            int limit = Math.min(slice.endSlotExclusive(), contents.length);
            for (int i = slice.startSlot(); i < limit; i++) {
                if (contents[i] == null || contents[i].getType().isAir()) {
                    return slice;
                }
            }
        }
        return slices.get(0);
    }

    private static ContainerSlice findSliceForSlot(List<ContainerSlice> slices, int slot) {
        for (ContainerSlice slice : slices) {
            if (slot >= slice.startSlot() && slot < slice.endSlotExclusive()) {
                return slice;
            }
        }
        return null;
    }

    private boolean isItemDataOversized(ItemStack stack) {
        if (stack == null || stack.getType().isAir()) return false;
        return DupeBudgetPolicy.exceedsItemBudget(estimateItemDataBytes(stack, 0), maxItemDataBytes);
    }

    private long accumulateNestedItem(long total, ItemStack inner, int depth) {
        if (inner == null || inner.getType().isAir()) {
            return total;
        }
        int innerBytes = estimateItemDataBytes(inner, depth + 1);
        if (innerBytes >= OVERSIZED_ITEM_BYTES || innerBytes > maxItemDataBytes) {
            return OVERSIZED_ITEM_BYTES;
        }
        return total + NESTED_ITEM_OVERHEAD_BYTES + innerBytes;
    }

    private long inspectNestedItems(ItemMeta meta, int depth) {
        long total = 0L;
        if (meta instanceof BlockStateMeta stateMeta) {
            try {
                if (stateMeta.hasBlockState() && stateMeta.getBlockState() instanceof InventoryHolder holder) {
                    for (ItemStack inner : holder.getInventory().getContents()) {
                        total = accumulateNestedItem(total, inner, depth);
                        if (total >= OVERSIZED_ITEM_BYTES || total > maxItemDataBytes) {
                            return total;
                        }
                    }
                }
            } catch (RuntimeException ignored) {
            }
        }
        if (meta instanceof BundleMeta bundleMeta) {
            for (ItemStack inner : bundleMeta.getItems()) {
                total = accumulateNestedItem(total, inner, depth);
                if (total >= OVERSIZED_ITEM_BYTES || total > maxItemDataBytes) {
                    return total;
                }
            }
        }
        if (meta instanceof CrossbowMeta crossbowMeta) {
            for (ItemStack inner : crossbowMeta.getChargedProjectiles()) {
                total = accumulateNestedItem(total, inner, depth);
                if (total >= OVERSIZED_ITEM_BYTES || total > maxItemDataBytes) {
                    return total;
                }
            }
        }
        return total;
    }

    private int estimateItemDataBytes(ItemStack stack, int depth) {
        if (stack == null || stack.getType().isAir()) return 0;
        if (depth > MAX_ITEM_META_DEPTH) return OVERSIZED_ITEM_BYTES;
        if (!stack.hasItemMeta()) return 0;

        ItemMeta meta = stack.getItemMeta();
        if (meta == null) return 0;

        if (meta instanceof WritableBookMeta writableBook && isWritableBookOversized(writableBook)) {
            return OVERSIZED_ITEM_BYTES;
        }

        if (isSimpleEnchantMeta(meta)) {
            long enchantBytes = meta.hasEnchants() ? meta.getEnchants().size() * 24L : 0L;
            return (int) Math.min(OVERSIZED_ITEM_BYTES, NESTED_ITEM_OVERHEAD_BYTES + enchantBytes);
        }

        long now = System.nanoTime();
        MetaCacheKey lookupKey = null;
        ItemSizeShard shard = null;
        if (depth <= MAX_CACHED_ITEM_DEPTH) {
            lookupKey = MetaCacheKey.lookup(stack.getType(), meta);
            if (lookupKey != null) {
                shard = shardFor(lookupKey);
                synchronized (shard) {
                    Integer cachedBytes = shard.get(lookupKey, now);
                    if (cachedBytes != null) {
                        return cachedBytes;
                    }
                }
            }
        }

        boolean containerMeta = isContainerItemMeta(meta);
        long nestedBytes = containerMeta ? inspectNestedItems(meta, depth) : 0L;
        if (nestedBytes >= OVERSIZED_ITEM_BYTES) {
            return OVERSIZED_ITEM_BYTES;
        }

        int result;
        if (containerMeta) {
            long total = NESTED_ITEM_OVERHEAD_BYTES + nestedBytes + estimateExtraMetaBytes(meta);
            result = (int) Math.min(OVERSIZED_ITEM_BYTES, total);
        } else {
            long lightweightBytes = estimateFallbackBytes(meta, nestedBytes);
            if (lightweightBytes >= OVERSIZED_ITEM_BYTES) {
                return OVERSIZED_ITEM_BYTES;
            }
            long suspiciousThreshold = Math.max(SUSPICIOUS_SNBT_FLOOR_BYTES,
                    Math.max(1L, maxItemDataBytes) / 4L);
            if (lightweightBytes < suspiciousThreshold) {
                result = (int) lightweightBytes;
            } else {
                String serializedSnbt = readSerializedMetaString(meta);
                long bytes = serializedSnbt != null && serializedSnbt.length() > 2
                        ? Math.max(lightweightBytes, utf8ByteLength(serializedSnbt))
                        : lightweightBytes;
                result = (int) Math.min(OVERSIZED_ITEM_BYTES, bytes);
            }
        }

        int maxCacheBytes = Math.min(ITEM_SIZE_MAX_ENTRY_BYTES, Math.max(8192, maxItemDataBytes));
        if (lookupKey != null && shard != null && result <= maxCacheBytes
                && (containerMeta || result >= 512)) {
            MetaCacheKey storedKey = lookupKey.copyForStorage();
            if (storedKey != null) {
                int cacheWeight = Math.max(256, Math.min(maxCacheBytes, result));
                synchronized (shard) {
                    shard.put(storedKey, result, now + ITEM_SIZE_CACHE_TTL_NANOS, cacheWeight);
                }
            }
        }
        return result;
    }

    private static boolean isContainerItemMeta(ItemMeta meta) {
        return meta instanceof BlockStateMeta
                || meta instanceof BundleMeta
                || meta instanceof CrossbowMeta;
    }

    static boolean isSimpleEnchantMeta(ItemMeta meta) {
        if (meta.hasDisplayName()
                || meta.hasLore()
                || meta.hasCustomModelData()
                || meta.hasAttributeModifiers()
                || meta instanceof BlockStateMeta
                || meta instanceof BlockDataMeta
                || meta instanceof BundleMeta
                || meta instanceof CrossbowMeta
                || meta instanceof EnchantmentStorageMeta
                || meta instanceof BookMeta
                || meta instanceof WritableBookMeta
                || meta instanceof FireworkMeta
                || meta instanceof FireworkEffectMeta
                || meta instanceof SkullMeta
                || meta instanceof BannerMeta
                || meta instanceof PotionMeta) {
            return false;
        }
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        return (pdc == null || pdc.isEmpty()) && (!meta.hasEnchants() || meta.getEnchants().size() <= 16);
    }

    private long estimateFallbackBytes(ItemMeta meta, long nestedBytes) {
        long bytes = NESTED_ITEM_OVERHEAD_BYTES + nestedBytes + estimateExtraMetaBytes(meta);

        if (meta instanceof BookMeta bookMeta) {
            String title = bookMeta.getTitle();
            String author = bookMeta.getAuthor();
            if (title != null) bytes += utf8ByteLength(title);
            if (author != null) bytes += utf8ByteLength(author);
            try {
                for (Component page : bookMeta.pages()) {
                    bytes += estimateComponentBytes(page, 16L);
                    if (bytes >= OVERSIZED_ITEM_BYTES) {
                        return OVERSIZED_ITEM_BYTES;
                    }
                }
            } catch (RuntimeException | LinkageError ignored) {
                for (String page : bookMeta.getPages()) {
                    bytes += utf8ByteLength(page);
                    if (bytes >= OVERSIZED_ITEM_BYTES) {
                        return OVERSIZED_ITEM_BYTES;
                    }
                }
            }
        }
        if (meta instanceof WritableBookMeta writableBook) {
            for (String page : writableBook.getPages()) {
                bytes += utf8ByteLength(page);
                if (bytes >= OVERSIZED_ITEM_BYTES) {
                    return OVERSIZED_ITEM_BYTES;
                }
            }
        }
        if (meta instanceof FireworkMeta fireworkMeta) {
            bytes += fireworkMeta.getEffectsSize() * NESTED_ITEM_OVERHEAD_BYTES;
        }
        return bytes;
    }

    private static long estimateExtraMetaBytes(ItemMeta meta) {
        long bytes = 0L;
        if (meta.hasEnchants()) {
            bytes += meta.getEnchants().size() * 24L;
        }
        if (meta.hasCustomModelData()) {
            bytes += 16L;
        }
        if (meta.hasAttributeModifiers()) {
            var modifiers = meta.getAttributeModifiers();
            if (modifiers != null) {
                bytes += modifiers.size() * 64L;
            }
        }
        if (meta instanceof BannerMeta bannerMeta) {
            bytes += bannerMeta.numberOfPatterns() * 32L;
        }
        if (meta instanceof PotionMeta potionMeta) {
            try {
                if (potionMeta.hasCustomEffects()) {
                    bytes += potionMeta.getCustomEffects().size() * 32L;
                }
                if (potionMeta.hasBasePotionType()) {
                    bytes += 16L;
                }
            } catch (RuntimeException | LinkageError ignored) {
            }
        }
        if (meta instanceof SkullMeta skullMeta && skullMeta.hasOwner()) {
            bytes += 256L;
        }
        if (meta instanceof FireworkEffectMeta effectMeta && effectMeta.hasEffect()) {
            bytes += 64L;
        }
        bytes += estimatePdcBytes(meta.getPersistentDataContainer(), 0);
        if (meta.hasDisplayName()) {
            bytes += estimateComponentBytes(meta.displayName(), 64L);
        }
        if (meta.hasLore()) {
            List<Component> loreLines = meta.lore();
            if (loreLines != null) {
                for (Component line : loreLines) {
                    bytes += 16L + estimateComponentBytes(line, 48L);
                }
            }
        }
        return bytes;
    }

    private static int utf8ByteLength(CharSequence seq) {
        if (seq.isEmpty()) {
            return 0;
        }
        int len = seq.length();
        int bytes = 0;
        for (int i = 0; i < len; i++) {
            char c = seq.charAt(i);
            if (c < 0x80) {
                bytes++;
            } else if (c < 0x800) {
                bytes += 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(seq.charAt(i + 1))) {
                bytes += 4;
                i++;
            } else {
                bytes += 3;
            }
        }
        return bytes;
    }

    private static ItemSizeShard[] createItemSizeShards() {
        ItemSizeShard[] shards = new ItemSizeShard[ITEM_SIZE_CACHE_SHARDS];
        for (int i = 0; i < shards.length; i++) {
            shards[i] = new ItemSizeShard();
        }
        return shards;
    }

    private ItemSizeShard shardFor(MetaCacheKey key) {
        int h = key.hashCode();
        h ^= (h >>> 16);
        return itemSizeShards[(h & 0x7FFFFFFF) % ITEM_SIZE_CACHE_SHARDS];
    }

    private void clearItemSizeCache() {
        for (ItemSizeShard shard : itemSizeShards) {
            synchronized (shard) {
                shard.clear();
            }
        }
    }

    private static String readSerializedMetaString(ItemMeta meta) {
        try {
            String componentStr = meta.getAsComponentString();
            if (componentStr != null && !componentStr.isEmpty() && !"[]".equals(componentStr) && !"{}".equals(componentStr)) {
                return componentStr;
            }
        } catch (RuntimeException | LinkageError ignored) {
        }
        try {
            String snbt = meta.getAsString();
            if (snbt != null && !snbt.isEmpty() && !"{}".equals(snbt)) {
                return snbt;
            }
        } catch (RuntimeException | LinkageError ignored) {
        }
        return null;
    }

    private static long estimateComponentBytes(Component component, long fallbackBytes) {
        if (component == null) return fallbackBytes;
        long bytes = estimateComponentTreeBytes(component, 0);
        return Math.max(fallbackBytes, bytes);
    }

    private static long estimateComponentTreeBytes(Component component, int depth) {
        if (component == null) {
            return 0L;
        }
        if (depth > 8) {
            return 64L;
        }
        long bytes = 16L;
        String plain = depth == 0 ? AdventureText.plain(component) : "";
        if (!plain.isEmpty()) {
            bytes += utf8ByteLength(plain);
        }
        var style = component.style();
        if (style.clickEvent() != null && style.clickEvent().value() != null) {
            bytes += 16L + utf8ByteLength(style.clickEvent().value());
        }
        if (style.hoverEvent() != null) {
            bytes += 64L;
        }
        if (style.insertion() != null) {
            bytes += utf8ByteLength(style.insertion());
        }
        List<Component> children = component.children();
        int count = Math.min(children.size(), 64);
        for (int i = 0; i < count; i++) {
            bytes += estimateComponentTreeBytes(children.get(i), depth + 1);
            if (bytes > OVERSIZED_ITEM_BYTES) {
                return OVERSIZED_ITEM_BYTES;
            }
        }
        if (children.size() > 64) {
            bytes += (long) (children.size() - 64) * 32L;
        }
        return bytes;
    }

    private static long estimatePdcBytes(PersistentDataContainer pdc, int depth) {
        if (pdc == null || depth > MAX_ITEM_META_DEPTH) return 0L;
        long bytes = 0L;
        for (NamespacedKey key : pdc.getKeys()) {
            bytes += key.toString().length() + 16L;
            try {
                if (pdc.has(key, PersistentDataType.STRING)) {
                    String s = pdc.get(key, PersistentDataType.STRING);
                    if (s != null) bytes += utf8ByteLength(s);
                    continue;
                }
                if (pdc.has(key, PersistentDataType.BYTE_ARRAY)) {
                    byte[] arr = pdc.get(key, PersistentDataType.BYTE_ARRAY);
                    if (arr != null) bytes += arr.length;
                    continue;
                }
                if (pdc.has(key, PersistentDataType.INTEGER_ARRAY)) {
                    int[] arr = pdc.get(key, PersistentDataType.INTEGER_ARRAY);
                    if (arr != null) bytes += (long) arr.length * 4L;
                    continue;
                }
                if (pdc.has(key, PersistentDataType.LONG_ARRAY)) {
                    long[] arr = pdc.get(key, PersistentDataType.LONG_ARRAY);
                    if (arr != null) bytes += (long) arr.length * 8L;
                    continue;
                }
                if (pdc.has(key, PersistentDataType.TAG_CONTAINER)) {
                    bytes += estimatePdcBytes(pdc.get(key, PersistentDataType.TAG_CONTAINER), depth + 1);
                    continue;
                }
                if (pdc.has(key, PersistentDataType.TAG_CONTAINER_ARRAY)) {
                    PersistentDataContainer[] arr = pdc.get(key, PersistentDataType.TAG_CONTAINER_ARRAY);
                    if (arr != null) {
                        for (PersistentDataContainer nested : arr) {
                            bytes += estimatePdcBytes(nested, depth + 1);
                        }
                    }
                    continue;
                }
            } catch (RuntimeException ignored) {
            }
            bytes += 32L;
        }
        return bytes;
    }

    private boolean isWritableBookOversized(WritableBookMeta writableBook) {
        if (writableBook.getPageCount() > maxBookPages) {
            return true;
        }
        long totalBytes = 0L;
        if (writableBook instanceof BookMeta bookMeta) {
            String title = bookMeta.getTitle();
            String author = bookMeta.getAuthor();
            if (title != null) totalBytes += utf8ByteLength(title);
            if (author != null) totalBytes += utf8ByteLength(author);
            try {
                List<Component> componentPages = bookMeta.pages();
                if (componentPages.size() > maxBookPages) {
                    return true;
                }
                long componentTotal = totalBytes;
                for (Component page : componentPages) {
                    long pageBytes = estimateComponentTreeBytes(page, 0);
                    if (pageBytes > maxBookPageBytes) {
                        return true;
                    }
                    componentTotal += pageBytes;
                    if (componentTotal > maxBookTotalBytes) {
                        return true;
                    }
                }
                return false;
            } catch (RuntimeException | LinkageError ignored) {
            }
        }

        List<String> pages = writableBook.getPages();
        if (pages.size() > maxBookPages) {
            return true;
        }
        for (String page : pages) {
            int pageBytes = utf8ByteLength(page);
            if (pageBytes > maxBookPageBytes) {
                return true;
            }
            totalBytes += pageBytes;
            if (totalBytes > maxBookTotalBytes) {
                return true;
            }
        }
        return totalBytes > maxBookTotalBytes;
    }

    private static BlockState[] readTileEntitiesNoSnapshot(Chunk chunk) {
        try {
            BlockState[] states = chunk.getTileEntities(false);
            if (states != null) return states;
        } catch (RuntimeException ignored) {
        }
        try {
            return chunk.getTileEntities();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static EnumSet<Material> buildShulkerMaterials() {
        EnumSet<Material> set = EnumSet.noneOf(Material.class);
        for (Material m : Material.values()) {
            if (m.isLegacy()) continue;
            if (m == Material.SHULKER_BOX || m.name().endsWith("_SHULKER_BOX")) {
                set.add(m);
            }
        }
        return set;
    }

    private static EnumSet<Material> buildContainerMaterials() {
        EnumSet<Material> set = EnumSet.noneOf(Material.class);
        for (Material m : Material.values()) {
            if (m.isLegacy() || m.isAir()) continue;
            switch (m) {
                case CHEST, TRAPPED_CHEST, BARREL, HOPPER, DISPENSER, DROPPER, FURNACE,
                     BLAST_FURNACE, SMOKER, BREWING_STAND, LECTERN -> set.add(m);
                default -> {
                    String name = m.name();
                    if (SHULKER_MATERIALS.contains(m)
                            || "COPPER_CHEST".equals(name)
                            || name.endsWith("_COPPER_CHEST")
                            || name.endsWith("_SHELF")
                            || "CRAFTER".equals(name)
                            || "CHISELED_BOOKSHELF".equals(name)
                            || "DECORATED_POT".equals(name)) {
                        set.add(m);
                    }
                }
            }
        }
        return set;
    }

    private static EnumSet<Material> buildGravityMaterials() {
        EnumSet<Material> set = EnumSet.noneOf(Material.class);
        for (Material m : Material.values()) {
            if (m.isLegacy() || m.isAir()) continue;
            switch (m) {
                case SAND, RED_SAND, GRAVEL, DRAGON_EGG, ANVIL, CHIPPED_ANVIL, DAMAGED_ANVIL -> set.add(m);
                default -> {
                    String name = m.name();
                    if (name.endsWith("_CONCRETE_POWDER")
                            || "SUSPICIOUS_SAND".equals(name)
                            || "SUSPICIOUS_GRAVEL".equals(name)
                            || (m.isBlock() && m.hasGravity())) {
                        set.add(m);
                    }
                }
            }
        }
        return set;
    }

    private static EnumSet<Material> buildLiquidBucketMaterials() {
        EnumSet<Material> set = EnumSet.noneOf(Material.class);
        for (Material m : Material.values()) {
            if (m.isLegacy()) continue;
            if (m == Material.WATER_BUCKET
                    || m == Material.LAVA_BUCKET
                    || m == Material.POWDER_SNOW_BUCKET
                    || (m.name().endsWith("_BUCKET") && m != Material.BUCKET && m != Material.MILK_BUCKET)) {
                set.add(m);
            }
        }
        return set;
    }

    private static EnumSet<EntityType> buildChestedRaftTypes() {
        EnumSet<EntityType> set = EnumSet.noneOf(EntityType.class);
        for (EntityType type : EntityType.values()) {
            if (type.name().endsWith("_CHEST_RAFT")) {
                set.add(type);
            }
        }
        return set;
    }

    private static Material typeOf(Block block) {
        if (!isOwnedByCurrentRegion(block)) {
            return Material.AIR;
        }
        return block.getType();
    }

    static boolean isOwnedByCurrentRegion(World world, int chunkX, int chunkZ) {
        if (world == null) {
            return false;
        }
        if (OWNED_BY_REGION_WORLD_CHUNK == null) {
            return Bukkit.getServer() == null || Bukkit.isPrimaryThread();
        }
        try {
            return (boolean) OWNED_BY_REGION_WORLD_CHUNK.invokeExact(world, chunkX, chunkZ);
        } catch (Error error) {
            throw error;
        } catch (Throwable ignored) {
            return Bukkit.getServer() == null || Bukkit.isPrimaryThread();
        }
    }

    static boolean isOwnedByCurrentRegion(Block block) {
        if (block == null) {
            return false;
        }
        if (OWNED_BY_REGION_BLOCK == null) {
            return Bukkit.getServer() == null || Bukkit.isPrimaryThread();
        }
        try {
            return (boolean) OWNED_BY_REGION_BLOCK.invokeExact(block);
        } catch (Error error) {
            throw error;
        } catch (Throwable ignored) {
            return Bukkit.getServer() == null || Bukkit.isPrimaryThread();
        }
    }

    private static MethodHandle findOwnedByRegionWorldChunk() {
        try {
            return MethodHandles.publicLookup().findStatic(
                    Bukkit.class,
                    "isOwnedByCurrentRegion",
                    MethodType.methodType(boolean.class, World.class, int.class, int.class));
        } catch (NoSuchMethodException | IllegalAccessException | LinkageError ignored) {
            return null;
        }
    }

    private static MethodHandle findOwnedByRegionBlock() {
        try {
            return MethodHandles.publicLookup().findStatic(
                    Bukkit.class,
                    "isOwnedByCurrentRegion",
                    MethodType.methodType(boolean.class, Block.class));
        } catch (NoSuchMethodException | IllegalAccessException | LinkageError ignored) {
            return null;
        }
    }

    private static boolean isContainerMaterial(Material type) {
        return CONTAINER_MATERIALS.contains(type);
    }

    private static boolean isImmovableContainer(Material type) {
        return CONTAINER_MATERIALS.contains(type) && !SHULKER_MATERIALS.contains(type);
    }

    private static boolean isShulkerBox(Material type) {
        return SHULKER_MATERIALS.contains(type);
    }

    private static boolean isGravityBlock(Material type) {
        return GRAVITY_MATERIALS.contains(type);
    }

    private static boolean isPortalBlock(Material type) {
        return PORTAL_MATERIALS.contains(type);
    }

    private static boolean isPortalBlockOrAdjacent(Block block) {
        if (isPortalBlock(typeOf(block))) return true;
        for (BlockFace face : ALL_FACES) {
            if (isPortalBlock(typeOf(block.getRelative(face)))) {
                return true;
            }
        }
        return false;
    }

    static boolean isTripwireOrHook(Material type) {
        return type == Material.TRIPWIRE || type == Material.TRIPWIRE_HOOK;
    }

    private static boolean isTripwireOrAdjacent(Block block) {
        if (isTripwireOrHook(typeOf(block))) return true;
        for (BlockFace face : HORIZONTAL_FACES) {
            if (isTripwireOrHook(typeOf(block.getRelative(face)))) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasAdjacentFluid(Block block) {
        if (isFluid(typeOf(block))) return true;
        for (BlockFace face : ALL_FACES) {
            if (isFluid(typeOf(block.getRelative(face)))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isFluid(Material type) {
        return type == Material.WATER || type == Material.LAVA;
    }

    private static boolean isLiquidBucket(Material type) {
        return LIQUID_BUCKET_MATERIALS.contains(type);
    }

    private void recordBlock(DupeCategory category, Player player, String logMessage, String playerNotice) {
        totalBlockedAttempts.increment();
        categoryCounters.get(category).increment();
        recordNotificationAndLog(category, player, logMessage, playerNotice);
    }

    private void recordMitigation(DupeCategory category, Player player, String logMessage, String playerNotice) {
        recordNotificationAndLog(category, player, logMessage, playerNotice);
    }

    private void recordNotificationAndLog(DupeCategory category, Player player, String logMessage, String playerNotice) {
        long now = System.nanoTime();

        if (player != null) {
            UUID playerId = player.getUniqueId();
            if (playerNotice != null && player.isOnline()
                    && tryAcquire(lastPlayerWarnNanos, playerId, now, WARN_INTERVAL_NANOS)) {
                player.sendMessage(AdventureText.prefixed(messagePrefix, playerNotice));
            }
            if (notifyAdmins && tryAcquire(lastAdminNotifyNanos, playerId, now, ADMIN_NOTIFY_INTERVAL_NANOS)) {
                notifyAdminPlayers(category, player.getName());
            }
        }

        if (logBlockedAttempts) {
            AtomicLong limiter = categoryLogNanos.get(category);
            long lastLog = limiter.get();
            if ((lastLog == Long.MIN_VALUE || (now - lastLog) >= LOG_INTERVAL_NANOS)
                    && limiter.compareAndSet(lastLog, now)) {
                String who = player != null ? " [" + player.getName() + "]" : "";
                plugin.getLogger().warning("[DupeProtection] " + category.label + who + ": " + logMessage);
            }
        }
    }

    private void notifyAdminPlayers(DupeCategory category, String playerName) {
        Component component = AdventureText.deserialize("&8[&cDupeGuard&8] &e")
                .append(Component.text(playerName))
                .append(AdventureText.deserialize(" &7triggered &c" + category.label));
        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        boolean folia = scheduler != null && scheduler.isFolia();
        for (Player online : Bukkit.getOnlinePlayers()) {
            if (folia) {
                scheduler.runEntity(online, () -> sendAlertIfPermitted(online, component));
            } else {
                sendAlertIfPermitted(online, component);
            }
        }
    }

    private static void sendAlertIfPermitted(Player online, Component component) {
        if (online.isOnline() && online.hasPermission("nolag.alerts")) {
            online.sendMessage(component);
        }
    }

    private static String formatBlock(Block block) {
        return block.getWorld().getName() + "(" + block.getX() + "," + block.getY() + "," + block.getZ() + ")";
    }

    private int clampSetting(String path, int configured, int minimum, int maximum) {
        int clamped = Math.max(minimum, Math.min(maximum, configured));
        if (clamped != configured) {
            plugin.getLogger().warning("[DupeProtection] " + path + "=" + configured
                    + " is outside " + minimum + ".." + maximum + "; using " + clamped + ".");
        }
        return clamped;
    }

    private enum DupeCategory {
        PISTON_CONTAINER("Piston-Container"),
        MOUNT_INVENTORY("Mount-Inventory"),
        CHUNK_OVERLOAD("Chunk-Overload"),
        PORTAL_GRAVITY("Portal-Gravity"),
        DEATH_DISCONNECT("Death-Disconnect"),
        STRING_TRIPWIRE("String-Tripwire");

        private final String label;

        DupeCategory(String label) {
            this.label = label;
        }
    }

    private record BlockCoord(UUID worldId, int x, int y, int z) {
        static BlockCoord of(Block block) {
            return new BlockCoord(block.getWorld().getUID(), block.getX(), block.getY(), block.getZ());
        }
    }

    private record ChunkCoord(UUID worldId, int x, int z) {
        static ChunkCoord of(Chunk chunk) {
            return new ChunkCoord(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ());
        }

        static ChunkCoord ofBlock(Block block) {
            return new ChunkCoord(block.getWorld().getUID(), block.getX() >> 4, block.getZ() >> 4);
        }

        static ChunkCoord ofBlockCoord(BlockCoord coord) {
            return new ChunkCoord(coord.worldId(), coord.x() >> 4, coord.z() >> 4);
        }
    }

    private record ContainerSlice(BlockCoord coord, ChunkCoord chunkCoord, int startSlot, int endSlotExclusive) {
    }

    private record DragDelta(long totalNetDelta, Map<ContainerSlice, Long> sliceDeltas) {
    }

    private static final class ClickDeltaSlot {
        private WeakReference<InventoryClickEvent> eventRef;
        private long epoch = -1L;
        private int delta;
        private WeakReference<InventoryClickEvent> prevEventRef;
        private long prevEpoch = -1L;
        private int prevDelta;

        Integer getIfMatches(InventoryClickEvent event, long currentEpoch) {
            if (epoch == currentEpoch && eventRef != null && eventRef.get() == event) {
                return delta;
            }
            if (prevEpoch == currentEpoch && prevEventRef != null && prevEventRef.get() == event) {
                return prevDelta;
            }
            return null;
        }

        Integer consumeIfMatches(InventoryClickEvent event, long currentEpoch) {
            if (epoch == currentEpoch && eventRef != null && eventRef.get() == event) {
                int result = delta;
                eventRef = prevEventRef;
                epoch = prevEpoch;
                delta = prevDelta;
                prevEventRef = null;
                prevEpoch = -1L;
                prevDelta = 0;
                return result;
            }
            if (prevEpoch == currentEpoch && prevEventRef != null && prevEventRef.get() == event) {
                int result = prevDelta;
                prevEventRef = null;
                prevEpoch = -1L;
                prevDelta = 0;
                return result;
            }
            return null;
        }

        void clearIfMatches(InventoryClickEvent event) {
            if (eventRef != null && eventRef.get() == event) {
                eventRef = prevEventRef;
                epoch = prevEpoch;
                delta = prevDelta;
                prevEventRef = null;
                prevEpoch = -1L;
                prevDelta = 0;
            } else if (prevEventRef != null && prevEventRef.get() == event) {
                prevEventRef = null;
                prevEpoch = -1L;
                prevDelta = 0;
            }
        }

        void store(InventoryClickEvent event, long currentEpoch, int delta) {
            this.prevEventRef = this.eventRef;
            this.prevEpoch = this.epoch;
            this.prevDelta = this.delta;
            this.eventRef = new WeakReference<>(event);
            this.epoch = currentEpoch;
            this.delta = delta;
        }
    }

    private static final class DragDeltaSlot {
        private WeakReference<InventoryDragEvent> eventRef;
        private long epoch = -1L;
        private DragDelta delta;

        DragDelta consumeIfMatches(InventoryDragEvent event, long currentEpoch) {
            if (epoch == currentEpoch && eventRef != null && eventRef.get() == event) {
                DragDelta result = delta;
                eventRef = null;
                epoch = -1L;
                delta = null;
                return result;
            }
            return null;
        }

        void clearIfMatches(InventoryDragEvent event) {
            if (eventRef != null && eventRef.get() == event) {
                eventRef = null;
                epoch = -1L;
                delta = null;
            }
        }

        void store(InventoryDragEvent event, long currentEpoch, DragDelta delta) {
            this.eventRef = new WeakReference<>(event);
            this.epoch = currentEpoch;
            this.delta = delta;
        }
    }

    private record MetaCacheKey(Material material, int metaHash, ItemMeta meta) {
        static MetaCacheKey lookup(Material material, ItemMeta meta) {
            try {
                return new MetaCacheKey(material, meta.hashCode(), meta);
            } catch (RuntimeException | LinkageError ignored) {
                return null;
            }
        }

        MetaCacheKey copyForStorage() {
            try {
                ItemMeta cloned = meta.clone();
                return new MetaCacheKey(material, cloned.hashCode(), cloned);
            } catch (RuntimeException | LinkageError ignored) {
                return null;
            }
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof MetaCacheKey other)) {
                return false;
            }
            return material == other.material
                    && metaHash == other.metaHash
                    && Objects.equals(meta, other.meta);
        }

        @Override
        public int hashCode() {
            return 31 * material.hashCode() + metaHash;
        }
    }

    static final class ItemSizeShard {
        private final int maxEntries;
        private final int maxBytes;
        private int totalBytes;
        private final Map<Object, CachedItemSize> entries;

        ItemSizeShard() {
            this(ITEM_SIZE_CACHE_SHARD_MAX, ITEM_SIZE_CACHE_SHARD_BYTES_MAX);
        }

        ItemSizeShard(int maxEntries, int maxBytes) {
            this.maxEntries = Math.max(1, maxEntries);
            this.maxBytes = Math.max(1024, maxBytes);
            this.entries = new LinkedHashMap<>(this.maxEntries + 16, 0.75f, true);
        }

        Integer get(Object key, long now) {
            CachedItemSize cached = entries.get(key);
            if (cached == null) {
                return null;
            }
            if (isBeforeDeadline(cached.expiresAtNanos(), now)) {
                return cached.bytes();
            }
            entries.remove(key);
            totalBytes = Math.max(0, totalBytes - cached.weightBytes());
            return null;
        }

        void put(Object key, int bytes, long expiresAtNanos, int weightBytes) {
            int boundedWeight = Math.max(1, weightBytes);
            CachedItemSize previous = entries.put(key, new CachedItemSize(bytes, expiresAtNanos, boundedWeight));
            if (previous != null) {
                totalBytes = Math.max(0, totalBytes - previous.weightBytes());
            }
            totalBytes += boundedWeight;
            evictToBudget();
        }

        int pruneExpired(long now) {
            int removed = 0;
            Iterator<Map.Entry<Object, CachedItemSize>> it = entries.entrySet().iterator();
            while (it.hasNext()) {
                CachedItemSize val = it.next().getValue();
                if (val == null || !isBeforeDeadline(val.expiresAtNanos(), now)) {
                    if (val != null) {
                        totalBytes = Math.max(0, totalBytes - val.weightBytes());
                    }
                    it.remove();
                    removed++;
                }
            }
            return removed;
        }

        void clear() {
            entries.clear();
            totalBytes = 0;
        }

        int size() {
            return entries.size();
        }

        int totalBytes() {
            return totalBytes;
        }

        private void evictToBudget() {
            Iterator<Map.Entry<Object, CachedItemSize>> it = entries.entrySet().iterator();
            while ((entries.size() > maxEntries || totalBytes > maxBytes) && it.hasNext()) {
                Map.Entry<Object, CachedItemSize> eldest = it.next();
                CachedItemSize value = eldest.getValue();
                if (value != null) {
                    totalBytes = Math.max(0, totalBytes - value.weightBytes());
                }
                it.remove();
            }
        }
    }

    private record CachedItemSize(int bytes, long expiresAtNanos, int weightBytes) {
    }

    private static final class ChunkDataTracker {
        final Map<BlockCoord, Long> containerBytes = new ConcurrentHashMap<>();
        final Map<BlockCoord, Boolean> containerTypes = new ConcurrentHashMap<>();
        final Set<BlockCoord> seededContainers = ConcurrentHashMap.newKeySet();
        final Object seedLock = new Object();
        int totalContainerCount;
        int shulkerContainerCount;
        volatile boolean countsSeeded;
        volatile boolean seedComplete;
        volatile long updatedAtNanos;

        ChunkDataTracker(long now) {
            this.updatedAtNanos = now;
        }

        synchronized void seedContainerTypes(UUID worldId, BlockState[] tiles) {
            containerTypes.clear();
            totalContainerCount = 0;
            shulkerContainerCount = 0;
            for (BlockState state : tiles) {
                Material stateType = state.getType();
                if (!isContainerMaterial(stateType)) continue;
                BlockCoord coord = new BlockCoord(worldId, state.getX(), state.getY(), state.getZ());
                boolean shulker = isShulkerBox(stateType);
                if (containerTypes.put(coord, shulker) == null) {
                    totalContainerCount++;
                    if (shulker) {
                        shulkerContainerCount++;
                    }
                }
            }
            countsSeeded = true;
        }

        synchronized int[] countsWithPendingPlacement(BlockCoord placedCoord, boolean placedIsShulker) {
            boolean alreadyTracked = containerTypes.containsKey(placedCoord);
            int total = totalContainerCount + (alreadyTracked ? 0 : 1);
            int shulkers = shulkerContainerCount + (!alreadyTracked && placedIsShulker ? 1 : 0);
            return new int[]{total, shulkers};
        }

        synchronized void recordPlacedContainer(BlockCoord coord, long bytes, boolean shulker, long now) {
            setContainerBytes(coord, bytes, now);
            if (countsSeeded) {
                Boolean previous = containerTypes.put(coord, shulker);
                if (previous == null) {
                    totalContainerCount++;
                    if (shulker) {
                        shulkerContainerCount++;
                    }
                } else if (previous != shulker) {
                    shulkerContainerCount += shulker ? 1 : -1;
                }
            }
        }

        synchronized void setContainerBytes(BlockCoord coord, long bytes, long now) {
            if (bytes <= 0L) {
                containerBytes.remove(coord);
            } else {
                containerBytes.put(coord, bytes);
            }
            if (!seedComplete) {
                seededContainers.add(coord);
            }
            this.updatedAtNanos = now;
        }

        synchronized boolean addContainerBytes(BlockCoord coord, long delta, long now) {
            Long existing = containerBytes.get(coord);
            if (existing == null) {
                return false;
            }
            long updated = existing + delta;
            if (updated <= 0L) {
                containerBytes.remove(coord);
            } else {
                containerBytes.put(coord, updated);
            }
            if (!seedComplete) {
                seededContainers.add(coord);
            }
            this.updatedAtNanos = now;
            return true;
        }

        synchronized void removeContainer(BlockCoord coord, long now) {
            containerBytes.remove(coord);
            if (countsSeeded) {
                Boolean removedType = containerTypes.remove(coord);
                if (removedType != null) {
                    totalContainerCount = Math.max(0, totalContainerCount - 1);
                    if (removedType) {
                        shulkerContainerCount = Math.max(0, shulkerContainerCount - 1);
                    }
                }
            }
            if (!seedComplete) {
                seededContainers.add(coord);
            }
            this.updatedAtNanos = now;
        }

        synchronized long sumAll() {
            long total = 0L;
            for (long value : containerBytes.values()) {
                total += value;
            }
            return total;
        }

        synchronized long sumExcluding(BlockCoord excluded) {
            long total = 0L;
            for (Map.Entry<BlockCoord, Long> entry : containerBytes.entrySet()) {
                if (!entry.getKey().equals(excluded)) {
                    total += entry.getValue();
                }
            }
            return total;
        }
    }
}