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
import org.bukkit.event.vehicle.VehicleEnterEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.EntitiesUnloadEvent;
import org.bukkit.inventory.BlockInventoryHolder;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.BookMeta;
import org.bukkit.inventory.meta.BundleMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

public final class DupeProtectionModule implements Listener {

    private static final long CONTAINER_LOCK_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long CONTAINER_BREAK_RACE_NANOS = TimeUnit.MILLISECONDS.toNanos(300);
    private static final long ENTITY_LOCK_NANOS = TimeUnit.SECONDS.toNanos(3);
    private static final long ENTITY_MUTATION_WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
    private static final long DISCONNECT_CYCLE_TTL_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final long PORTAL_DEDUP_TTL_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long TRIPWIRE_DROP_COOLDOWN_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
    private static final long ITEM_SIZE_CACHE_TTL_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final int ITEM_SIZE_CACHE_MAX = 4096;
    private static final int ITEM_SIZE_CACHE_SHARDS = 16;
    private static final int ITEM_SIZE_CACHE_SHARD_MAX = ITEM_SIZE_CACHE_MAX / ITEM_SIZE_CACHE_SHARDS;
    private static final int CHUNK_BYTES_CACHE_MAX = 2048;
    private static final long CHUNK_SEED_BUDGET_NANOS = 1_500_000L;
    private static final int DEFAULT_CHUNK_SEED_MAX_CONTAINERS = 32;
    private static final int MAX_CACHED_META_SERIALIZED_CHARS = 256;
    private static final long CHUNK_BYTES_TTL_NANOS = TimeUnit.MINUTES.toNanos(2);
    private static final double MAX_ENTITY_INTERACT_DISTANCE_SQ = 64.0D;
    private static final int MAX_ITEM_META_DEPTH = 4;
    private static final BlockFace[] ALL_FACES = {
            BlockFace.UP, BlockFace.DOWN, BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST
    };
    private static final BlockFace[] HORIZONTAL_FACES = {
            BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST
    };

    private final NoLag plugin;

    private final Map<BlockCoord, Set<UUID>> openContainerViewers = new ConcurrentHashMap<>();
    private final Map<UUID, Set<BlockCoord>> viewerToContainerBlocks = new ConcurrentHashMap<>();
    private final Map<BlockCoord, Long> lockedContainersUntilNanos = new ConcurrentHashMap<>();
    private final Map<BlockCoord, Long> lastContainerMutationNanos = new ConcurrentHashMap<>();

    private final Map<UUID, UUID> openEntityViewers = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> viewerToEntity = new ConcurrentHashMap<>();
    private final Map<UUID, Long> deadOrRemovedEntities = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastEntityMutationNanos = new ConcurrentHashMap<>();

    private final ItemSizeShard[] itemSizeShards = createItemSizeShards();
    private final Map<ChunkCoord, ChunkDataTracker> chunkDataEstimates = new ConcurrentHashMap<>();

    private final Map<UUID, Long> neutralizedPortalEntities = new ConcurrentHashMap<>();

    private final Set<UUID> deadPlayers = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Long> disconnectingPlayersUntilNanos = new ConcurrentHashMap<>();

    private final Map<BlockCoord, Long> recentTripwireDropNanos = new ConcurrentHashMap<>();

    private final Map<InventoryClickEvent, Integer> clickDeltaCache =
            Collections.synchronizedMap(new WeakHashMap<>());
    private final AtomicBoolean chunkSeedTruncationWarned = new AtomicBoolean();
    private final AtomicBoolean inventoryCloseFallbackWarned = new AtomicBoolean();

    private final Map<UUID, Long> lastPlayerWarnNanos = new ConcurrentHashMap<>();
    private final EnumMap<DupeCategory, AtomicLong> categoryLogNanos = new EnumMap<>(DupeCategory.class);
    private final LongAdder totalBlockedAttempts = new LongAdder();
    private final LongAdder pistonContainerBlocks = new LongAdder();
    private final LongAdder mountInventoryBlocks = new LongAdder();
    private final LongAdder chunkOverloadBlocks = new LongAdder();
    private final LongAdder portalGravityBlocks = new LongAdder();
    private final LongAdder deathDisconnectBlocks = new LongAdder();
    private final LongAdder stringTripwireBlocks = new LongAdder();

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
    private volatile String messagePrefix = "&8[&6NoLag&8] &r";

    public DupeProtectionModule(NoLag plugin) {
        this.plugin = plugin;
        for (DupeCategory category : DupeCategory.values()) {
            categoryLogNanos.put(category, new AtomicLong(Long.MIN_VALUE));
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
        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        boolean folia = scheduler != null && scheduler.isFolia();
        this.mountProtectionSuppressedOnFolia = configuredMountProtection && folia;
        this.protectMountInventoryDupe = configuredMountProtection && !folia;
        if (mountProtectionSuppressedOnFolia) {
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

        String prefix = cfg.getString("messages.prefix", "&8[&6NoLag&8] &r");
        this.messagePrefix = prefix == null ? "&8[&6NoLag&8] &r" : prefix;

        if (!enabled) {
            clearState();
        } else {
            clearItemSizeCache();
        }
    }

    public synchronized void stop() {
        enabled = false;
        clearState();
    }

    private void clearState() {
        openContainerViewers.clear();
        viewerToContainerBlocks.clear();
        lockedContainersUntilNanos.clear();
        lastContainerMutationNanos.clear();
        openEntityViewers.clear();
        viewerToEntity.clear();
        deadOrRemovedEntities.clear();
        lastEntityMutationNanos.clear();
        clearItemSizeCache();
        chunkDataEstimates.clear();
        neutralizedPortalEntities.clear();
        deadPlayers.clear();
        disconnectingPlayersUntilNanos.clear();
        recentTripwireDropNanos.clear();
        lastPlayerWarnNanos.clear();
        clickDeltaCache.clear();
    }

    public int trimCaches() {
        long now = System.nanoTime();
        int removed = 0;

        removed += removeExpiredLongMap(lockedContainersUntilNanos, now);
        removed += removeOlderThanLongMap(lastContainerMutationNanos, now - TimeUnit.SECONDS.toNanos(10));
        removed += removeExpiredLongMap(deadOrRemovedEntities, now);
        removed += removeOlderThanLongMap(lastEntityMutationNanos, now - TimeUnit.SECONDS.toNanos(10));
        removed += removeExpiredLongMap(neutralizedPortalEntities, now);
        removed += removeExpiredLongMap(disconnectingPlayersUntilNanos, now);
        removed += removeOlderThanLongMap(recentTripwireDropNanos, now - TRIPWIRE_DROP_COOLDOWN_NANOS * 4L);
        removed += removeOlderThanLongMap(lastPlayerWarnNanos, now - TimeUnit.SECONDS.toNanos(30));

        for (ItemSizeShard shard : itemSizeShards) {
            synchronized (shard) {
                Iterator<Map.Entry<MetaCacheKey, CachedItemSize>> it = shard.entries.entrySet().iterator();
                while (it.hasNext()) {
                    CachedItemSize val = it.next().getValue();
                    if (val == null || now >= val.expiresAtNanos()) {
                        it.remove();
                        removed++;
                    }
                }
            }
        }
        for (Map.Entry<ChunkCoord, ChunkDataTracker> entry : chunkDataEstimates.entrySet()) {
            ChunkDataTracker val = entry.getValue();
            if (val == null || (now - val.updatedAtNanos) >= CHUNK_BYTES_TTL_NANOS) {
                if (chunkDataEstimates.remove(entry.getKey(), val)) {
                    removed++;
                }
            }
        }

        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        boolean folia = scheduler != null && scheduler.isFolia();
        if (!folia) {
            for (UUID viewerId : new ArrayList<>(viewerToContainerBlocks.keySet())) {
                Player online = Bukkit.getPlayer(viewerId);
                if (online == null || !online.isOnline()) {
                    unregisterContainerViewer(viewerId);
                    removed++;
                }
            }
            for (UUID viewerId : new ArrayList<>(viewerToEntity.keySet())) {
                Player online = Bukkit.getPlayer(viewerId);
                if (online == null || !online.isOnline()) {
                    unregisterEntityViewer(viewerId);
                    removed++;
                }
            }
            for (UUID deadId : new ArrayList<>(deadPlayers)) {
                Player online = Bukkit.getPlayer(deadId);
                if (online == null || !online.isOnline()) {
                    if (deadPlayers.remove(deadId)) {
                        removed++;
                    }
                }
            }
        }
        return removed;
    }

    private static <K> int removeExpiredLongMap(Map<K, Long> map, long now) {
        int removed = 0;
        for (Map.Entry<K, Long> entry : map.entrySet()) {
            Long until = entry.getValue();
            if (until == null || now >= until) {
                if (map.remove(entry.getKey(), until)) {
                    removed++;
                }
            }
        }
        return removed;
    }

    private static <K> int removeOlderThanLongMap(Map<K, Long> map, long threshold) {
        int removed = 0;
        for (Map.Entry<K, Long> entry : map.entrySet()) {
            Long ts = entry.getValue();
            if (ts == null || ts < threshold) {
                if (map.remove(entry.getKey(), ts)) {
                    removed++;
                }
            }
        }
        return removed;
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
        return pistonContainerBlocks.sum();
    }

    public long getMountInventoryBlocks() {
        return mountInventoryBlocks.sum();
    }

    public long getChunkOverloadBlocks() {
        return chunkOverloadBlocks.sum();
    }

    public long getPortalGravityBlocks() {
        return portalGravityBlocks.sum();
    }

    public long getDeathDisconnectBlocks() {
        return deathDisconnectBlocks.sum();
    }

    public long getStringTripwireBlocks() {
        return stringTripwireBlocks.sum();
    }

    public synchronized void resetStatistics() {
        totalBlockedAttempts.reset();
        pistonContainerBlocks.reset();
        mountInventoryBlocks.reset();
        chunkOverloadBlocks.reset();
        portalGravityBlocks.reset();
        deathDisconnectBlocks.reset();
        stringTripwireBlocks.reset();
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

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerDeath(PlayerDeathEvent event) {
        if (!enabled || !protectDeathDisconnectDupe) return;

        Player player = event.getEntity();
        UUID uuid = player.getUniqueId();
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
        if (player == null) return;
        UUID uuid = player.getUniqueId();
        if (protectDeathDisconnectDupe) {
            disconnectingPlayersUntilNanos.put(uuid, System.nanoTime() + DISCONNECT_CYCLE_TTL_NANOS);
        }
        unregisterContainerViewer(uuid);
        unregisterEntityViewer(uuid);
        deadPlayers.remove(uuid);
        lastPlayerWarnNanos.remove(uuid);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerDropItem(PlayerDropItemEvent event) {
        if (!enabled || !protectDeathDisconnectDupe) return;
        Player player = event.getPlayer();
        if (isBypassed(player)) return;

        if (isPlayerActionBlocked(player)) {
            event.setCancelled(true);
            recordBlock(DupeCategory.DEATH_DISCONNECT, player,
                    "Blocked item drop while dead or disconnecting", null);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerSwapHands(PlayerSwapHandItemsEvent event) {
        if (!enabled) return;
        Player player = event.getPlayer();
        if (isBypassed(player)) return;

        if (protectDeathDisconnectDupe && isPlayerActionBlocked(player)) {
            event.setCancelled(true);
            recordBlock(DupeCategory.DEATH_DISCONNECT, player,
                    "Blocked hand swap while dead or disconnecting", null);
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
        if (!enabled || !protectDeathDisconnectDupe) return;
        if (!(event.getEntity() instanceof Player player)) return;
        if (isBypassed(player)) return;

        if (isPlayerActionBlocked(player)) {
            event.setCancelled(true);
            recordBlock(DupeCategory.DEATH_DISCONNECT, player,
                    "Blocked item pickup while dead or disconnecting", null);
        }
    }

    private boolean isPlayerActionBlocked(Player player) {
        if (player == null) return true;
        UUID uuid = player.getUniqueId();
        if (!player.isOnline() || player.isDead() || deadPlayers.contains(uuid)) {
            return true;
        }
        try {
            if (player.getHealth() <= 0.0D) {
                return true;
            }
        } catch (RuntimeException ignored) {
        }
        Long until = disconnectingPlayersUntilNanos.get(uuid);
        if (until != null) {
            if (System.nanoTime() < until) {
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
        if (protectDeathDisconnectDupe && !bypassed && isPlayerActionBlocked(player)) {
            event.setCancelled(true);
            recordBlock(DupeCategory.DEATH_DISCONNECT, player,
                    "Blocked container open while dead or disconnecting", null);
            return;
        }

        Inventory topInventory = event.getView().getTopInventory();
        InventoryHolder holder = topInventory.getHolder();
        UUID playerId = player.getUniqueId();
        if (holder == null) {
            unregisterContainerViewer(playerId);
            unregisterEntityViewer(playerId);
            return;
        }

        List<BlockCoord> coords = protectPistonContainerDupe ? extractContainerCoords(holder) : List.of();
        if (!coords.isEmpty()) {
            if (!bypassed && anyContainerLocked(coords)) {
                event.setCancelled(true);
                recordBlock(DupeCategory.PISTON_CONTAINER, player,
                        "Blocked opening container during active piston/break lock",
                        "&cYou cannot open this container while it is being moved or broken.");
                return;
            }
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
            UUID existing = openEntityViewers.putIfAbsent(entityId, playerId);
            if (existing != null && !existing.equals(playerId) && !bypassed) {
                event.setCancelled(true);
                recordBlock(DupeCategory.MOUNT_INVENTORY, player,
                        "Blocked concurrent viewer opening mount inventory",
                        "&cAnother player is already viewing this mount's inventory.");
                return;
            }
            if (existing != null && !existing.equals(playerId) && bypassed) {
                openEntityViewers.put(entityId, playerId);
            }
        }

        unregisterContainerViewer(playerId);
        if (!coords.isEmpty()) {
            registerContainerViewer(playerId, coords);
        }
        UUID previousEntityId = viewerToEntity.get(playerId);
        if (entity == null) {
            if (previousEntityId != null) {
                unregisterEntityViewer(playerId);
            }
        } else {
            UUID entityId = entity.getUniqueId();
            if (previousEntityId != null && !previousEntityId.equals(entityId)) {
                unregisterEntityViewer(playerId);
            }
            viewerToEntity.put(playerId, entityId);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        if (!enabled || !(event.getWhoClicked() instanceof Player player)) return;

        try (PerformanceImpactAnalyzer.Timing ignored = startTiming(PerformanceImpactAnalyzer.OTHER)) {
            boolean bypassed = isBypassed(player);
            if (protectDeathDisconnectDupe && !bypassed && isPlayerActionBlocked(player)) {
                event.setCancelled(true);
                scheduleCloseInventory(player);
                recordBlock(DupeCategory.DEATH_DISCONNECT, player,
                        "Blocked inventory click while dead or disconnecting", null);
                return;
            }

            Inventory topInventory = event.getView().getTopInventory();
            InventoryHolder holder = topInventory.getHolder();

            if (protectPistonContainerDupe && holder != null) {
                List<BlockCoord> coords = extractContainerCoords(holder);
                if (!coords.isEmpty()) {
                    if (!bypassed && (anyContainerLocked(coords) || !allContainersPhysicallyIntact(coords))) {
                        event.setCancelled(true);
                        unregisterContainerViewer(player.getUniqueId());
                        scheduleCloseInventory(player);
                        recordBlock(DupeCategory.PISTON_CONTAINER, player,
                                "Blocked inventory click on displaced or broken container",
                                "&cContainer changed state; interaction cancelled for safety.");
                        return;
                    }
                }
            }

            if (protectMountInventoryDupe && holder != null) {
                Entity entity = extractProtectedEntity(holder);
                if (entity != null) {
                    if (!bypassed && !validateMountViewerSession(player, entity)) {
                        event.setCancelled(true);
                        unregisterEntityViewer(player.getUniqueId());
                        scheduleCloseInventory(player);
                        recordBlock(DupeCategory.MOUNT_INVENTORY, player,
                                "Blocked invalid/desynced mount inventory click",
                                "&cMount inventory session closed for safety.");
                        return;
                    }
                    lastEntityMutationNanos.put(entity.getUniqueId(), System.nanoTime());
                }
            }

            if (protectChunkOverloadDupe && !bypassed) {
                boolean containerTop = isContainerTopInventory(topInventory, holder);
                if (checkOversizedItemsInClick(event, player, topInventory, holder, containerTop)) {
                    event.setCancelled(true);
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
        InventoryHolder holder = topInventory.getHolder();
        if (holder == null) return;

        boolean affectsTop = affectsTopContainer(event, topInventory.getSize());
        if (!affectsTop) return;

        if (protectPistonContainerDupe) {
            List<BlockCoord> coords = extractContainerCoords(holder);
            if (!coords.isEmpty()) {
                long now = System.nanoTime();
                for (BlockCoord coord : coords) {
                    lastContainerMutationNanos.put(coord, now);
                }
            }
        }

        if (protectChunkOverloadDupe && isContainerTopInventory(topInventory, holder)) {
            int netDelta = cachedClickNetDelta(event, player, topInventory);
            boolean shiftIntoTop = event.isShiftClick() && event.getRawSlot() >= topInventory.getSize();
            commitContainerDelta(topInventory, holder, event.getRawSlot(), shiftIntoTop,
                    shiftIntoTop ? event.getCurrentItem() : null, netDelta);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (!enabled || !(event.getWhoClicked() instanceof Player player)) return;

        boolean bypassed = isBypassed(player);
        if (protectDeathDisconnectDupe && !bypassed && isPlayerActionBlocked(player)) {
            event.setCancelled(true);
            scheduleCloseInventory(player);
            recordBlock(DupeCategory.DEATH_DISCONNECT, player,
                    "Blocked inventory drag while dead or disconnecting", null);
            return;
        }

        Inventory topInventory = event.getView().getTopInventory();
        InventoryHolder holder = topInventory.getHolder();

        if (protectPistonContainerDupe && holder != null) {
            List<BlockCoord> coords = extractContainerCoords(holder);
            if (!coords.isEmpty()) {
                if (!bypassed && (anyContainerLocked(coords) || !allContainersPhysicallyIntact(coords))) {
                    event.setCancelled(true);
                    unregisterContainerViewer(player.getUniqueId());
                    scheduleCloseInventory(player);
                    recordBlock(DupeCategory.PISTON_CONTAINER, player,
                            "Blocked inventory drag on displaced or broken container",
                            "&cContainer changed state; interaction cancelled for safety.");
                    return;
                }
            }
        }

        if (protectMountInventoryDupe && holder != null) {
            Entity entity = extractProtectedEntity(holder);
            if (entity != null) {
                if (!bypassed && !validateMountViewerSession(player, entity)) {
                    event.setCancelled(true);
                    unregisterEntityViewer(player.getUniqueId());
                    scheduleCloseInventory(player);
                    recordBlock(DupeCategory.MOUNT_INVENTORY, player,
                            "Blocked invalid/desynced mount inventory drag",
                            "&cMount inventory session closed for safety.");
                    return;
                }
                lastEntityMutationNanos.put(entity.getUniqueId(), System.nanoTime());
            }
        }

        if (protectChunkOverloadDupe && !bypassed) {
            ItemStack oldCursor = event.getOldCursor();
            int cursorBytes = estimateItemDataBytes(oldCursor, 0);
            if (cursorBytes > maxItemDataBytes) {
                event.setCancelled(true);
                recordBlock(DupeCategory.CHUNK_OVERLOAD, player,
                        "Blocked dragging oversized item in inventory",
                        "&cThis item exceeds safe chunk data size limits.");
                return;
            }
            if (isContainerTopInventory(topInventory, holder) && dragTargetsTop(event, topInventory.getSize())) {
                if (wouldDragOverflowContainerOrChunk(event, topInventory, holder, cursorBytes)) {
                    event.setCancelled(true);
                    recordBlock(DupeCategory.CHUNK_OVERLOAD, player,
                            "Blocked dragging oversized item into container/chunk",
                            "&cThis item exceeds safe chunk data size limits.");
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryDragMonitor(InventoryDragEvent event) {
        if (!enabled || !(event.getWhoClicked() instanceof Player)) return;

        Inventory topInventory = event.getView().getTopInventory();
        InventoryHolder holder = topInventory.getHolder();
        if (holder == null || !dragTargetsTop(event, topInventory.getSize())) return;

        if (protectPistonContainerDupe) {
            List<BlockCoord> coords = extractContainerCoords(holder);
            if (!coords.isEmpty()) {
                long now = System.nanoTime();
                for (BlockCoord coord : coords) {
                    lastContainerMutationNanos.put(coord, now);
                }
            }
        }

        if (protectChunkOverloadDupe && isContainerTopInventory(topInventory, holder)) {
            commitDragDelta(event, topInventory, holder);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryClose(InventoryCloseEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        unregisterContainerViewer(playerId);
        unregisterEntityViewer(playerId);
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
        Block pistonBlock = event.getBlock();
        BlockFace moveDirection = event.getDirection();
        handlePistonEvent(pistonBlock, event.getBlocks(), null, moveDirection, false, event);
    }

    private static BlockFace resolvePistonFacing(Block pistonBlock, BlockFace fallback) {
        if (pistonBlock != null && pistonBlock.getBlockData() instanceof Directional directional) {
            return directional.getFacing();
        }
        return fallback;
    }

    private void handlePistonEvent(Block pistonBlock, List<Block> movedBlocks,
                                   BlockFace headFacing, BlockFace moveDirection,
                                   boolean extending, Cancellable event) {
        if (pistonBlock == null || moveDirection == null) return;

        try (PerformanceImpactAnalyzer.Timing ignored = startTiming(PerformanceImpactAnalyzer.PHYSICS)) {
            if (protectPortalGravityDupe && movedBlocks != null) {
                for (Block moved : movedBlocks) {
                    if (moved == null) continue;
                    if (isGravityBlock(moved.getType())) {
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
            }

            if (!protectPistonContainerDupe) return;

            long lockUntil = System.nanoTime() + CONTAINER_LOCK_NANOS;
            boolean shouldCancel = false;

            if (extending) {
                BlockFace effectiveHeadFacing = headFacing != null ? headFacing : moveDirection;
                Block headTarget = pistonBlock.getRelative(effectiveHeadFacing);
                if (isContainerMaterial(headTarget.getType())) {
                    BlockCoord headCoord = BlockCoord.of(headTarget);
                    if (headCoord != null) {
                        lockedContainersUntilNanos.put(headCoord, lockUntil);
                        boolean hadViewers = hasContainerViewers(headCoord);
                        closeContainerViewers(headCoord);
                        if (hadViewers || !isShulkerBox(headTarget.getType())) {
                            shouldCancel = true;
                        }
                    }
                }
                if (lockAndCheckAdjacentContainerViewers(headTarget, lockUntil)) {
                    shouldCancel = true;
                }
            }

            if (movedBlocks != null) {
                for (Block moved : movedBlocks) {
                    if (moved == null) continue;
                    Block destination = moved.getRelative(moveDirection);
                    if (isContainerMaterial(moved.getType()) || isContainerMaterial(destination.getType())) {
                        BlockCoord srcCoord = BlockCoord.of(moved);
                        BlockCoord dstCoord = BlockCoord.of(destination);
                        if (srcCoord != null) {
                            lockedContainersUntilNanos.put(srcCoord, lockUntil);
                            if (hasContainerViewers(srcCoord)) shouldCancel = true;
                            closeContainerViewers(srcCoord);
                        }
                        if (dstCoord != null) {
                            lockedContainersUntilNanos.put(dstCoord, lockUntil);
                            if (hasContainerViewers(dstCoord)) shouldCancel = true;
                            closeContainerViewers(dstCoord);
                        }
                        if (blockContainerPistonMovement
                                && (isImmovableContainer(moved.getType())
                                || isImmovableContainer(destination.getType()))) {
                            shouldCancel = true;
                        }
                    }
                    if (lockAndCheckAdjacentContainerViewers(moved, lockUntil)
                            || lockAndCheckAdjacentContainerViewers(destination, lockUntil)) {
                        shouldCancel = true;
                    }
                }
            }

            if (shouldCancel) {
                event.setCancelled(true);
                recordBlock(DupeCategory.PISTON_CONTAINER, null,
                        "Blocked piston movement affecting active/protected container at " + formatBlock(pistonBlock),
                        null);
            }
        }
    }

    private boolean lockAndCheckAdjacentContainerViewers(Block center, long lockUntil) {
        if (center == null || openContainerViewers.isEmpty()) return false;
        boolean foundViewer = false;
        for (BlockFace face : ALL_FACES) {
            Block adj = center.getRelative(face);
            if (!isContainerMaterial(adj.getType())) continue;
            BlockCoord coord = BlockCoord.of(adj);
            if (coord != null && hasContainerViewers(coord)) {
                lockedContainersUntilNanos.put(coord, lockUntil);
                closeContainerViewers(coord);
                foundViewer = true;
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

        if (protectPistonContainerDupe && isContainerMaterial(block.getType())) {
            BlockCoord coord = BlockCoord.of(block);
            if (coord != null) {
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
                closeContainerViewers(coord);
            }
        }

        if (protectStringTripwireDupe && !bypassed && isTripwireOrHook(block.getType())) {
            BlockCoord coord = BlockCoord.of(block);
            boolean hasFluid = hasAdjacentFluid(block);
            BlockData data = block.getBlockData();
            boolean invalidFluidTripwireState = data instanceof Tripwire tw
                    && tw.isDisarmed()
                    && tw.isAttached()
                    && hasFluid;
            long now = System.nanoTime();
            if (invalidFluidTripwireState) {
                event.setDropItems(false);
                if (coord != null) {
                    recentTripwireDropNanos.put(coord, now);
                }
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
        if (blocks == null || blocks.isEmpty()) return;
        long now = System.nanoTime();
        long lockUntil = now + CONTAINER_LOCK_NANOS;
        List<Block> protectedBlocks = null;

        for (Block block : blocks) {
            if (block == null || !isContainerMaterial(block.getType())) continue;
            BlockCoord coord = BlockCoord.of(block);
            if (coord == null) continue;
            boolean hadViewers = hasContainerViewers(coord);
            Long lastMutation = lastContainerMutationNanos.get(coord);
            boolean recentClickRace = lastMutation != null && (now - lastMutation) < CONTAINER_BREAK_RACE_NANOS;
            if (hadViewers || recentClickRace) {
                if (protectedBlocks == null) protectedBlocks = new ArrayList<>();
                protectedBlocks.add(block);
            } else {
                lockedContainersUntilNanos.put(coord, lockUntil);
            }
        }
        if (protectedBlocks != null) {
            blocks.removeAll(protectedBlocks);
            recordBlock(DupeCategory.PISTON_CONTAINER, null,
                    "Protected " + protectedBlocks.size() + " actively viewed container(s) from explosion race",
                    null);
        }
    }

    private void removeExplodedContainersFromChunkEstimates(List<Block> blocks) {
        if (blocks == null || blocks.isEmpty()) return;
        for (Block block : blocks) {
            if (block != null && isContainerMaterial(block.getType())) {
                removeContainerFromChunkEstimate(block);
            }
        }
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
                recordBlock(DupeCategory.MOUNT_INVENTORY, null,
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
            recordBlock(DupeCategory.MOUNT_INVENTORY, null,
                    "Closed mount inventory on entity death (" + entity.getType() + ")",
                    null);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onVehicleEnter(VehicleEnterEvent event) {
        if (!enabled || !protectMountInventoryDupe) return;

        Entity entered = event.getEntered();
        if (isProtectedInventoryEntity(entered)) {
            UUID enteredId = entered.getUniqueId();
            if (openEntityViewers.containsKey(enteredId) || hasRecentEntityMutation(enteredId)) {
                event.setCancelled(true);
                closeViewerForEntity(entered);
                recordBlock(DupeCategory.MOUNT_INVENTORY, null,
                        "Blocked chested entity entering vehicle while inventory open/mutated",
                        null);
                return;
            }
        }

        Entity vehicle = event.getVehicle();
        if (isProtectedInventoryEntity(vehicle)) {
            UUID activeViewer = openEntityViewers.get(vehicle.getUniqueId());
            if (activeViewer != null && (entered == null || !activeViewer.equals(entered.getUniqueId()))) {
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
                && (openEntityViewers.containsKey(rider.getUniqueId()) || hasRecentEntityMutation(rider.getUniqueId()))) {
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
        if (openEntityViewers.containsKey(entityId) || hasRecentEntityMutation(entityId)) {
            event.setCancelled(true);
            closeViewerForEntity(entity);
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
            if (entity == null || !isProtectedInventoryEntity(entity)) continue;
            UUID entityId = entity.getUniqueId();
            if (openEntityViewers.containsKey(entityId)) {
                deadOrRemovedEntities.put(entityId, lockUntil);
                closeViewerForEntity(entity);
                recordBlock(DupeCategory.MOUNT_INVENTORY, null,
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
        String serializedMeta = meta != null ? readSerializedMetaString(meta) : null;
        int serializedBytes = serializedMeta != null ? serializedMeta.getBytes(StandardCharsets.UTF_8).length : 0;
        if (isBookMetaOversized(meta) || serializedBytes > maxItemDataBytes) {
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

        ItemStack handItem = event.getItemInHand();
        int handBytes = estimateItemDataBytes(handItem, 0);
        if (handBytes > maxItemDataBytes) {
            event.setCancelled(true);
            recordBlock(DupeCategory.CHUNK_OVERLOAD, player,
                    "Blocked placing container/item exceeding safe data budget (" + handBytes + "B)",
                    "&cThis block contains too much data to place safely.");
            return;
        }

        Block block = event.getBlock();
        Material placedType = block.getType();
        if (isContainerMaterial(placedType)) {
            Chunk chunk = block.getChunk();
            if (handBytes > 0 && wouldExceedChunkDataBudget(chunk, handBytes)) {
                event.setCancelled(true);
                recordBlock(DupeCategory.CHUNK_OVERLOAD, player,
                        "Blocked container placement exceeding chunk data byte budget",
                        "&cThis chunk has reached the safe container data limit.");
                return;
            }
            BlockState[] tileEntities = readTileEntitiesNoSnapshot(chunk);
            if (tileEntities != null) {
                BlockCoord placedCoord = BlockCoord.of(block);
                int containers = 0;
                int shulkers = 0;
                boolean placedBlockCounted = false;
                for (BlockState state : tileEntities) {
                    if (state == null) continue;
                    Material stateType = state.getType();
                    if (!isContainerMaterial(stateType)) continue;
                    containers++;
                    if (isShulkerBox(stateType)) {
                        shulkers++;
                    }
                    if (!placedBlockCounted && placedCoord != null
                            && state.getX() == placedCoord.x()
                            && state.getY() == placedCoord.y()
                            && state.getZ() == placedCoord.z()) {
                        placedBlockCounted = true;
                    }
                }
                if (!placedBlockCounted) {
                    containers++;
                    if (isShulkerBox(placedType)) {
                        shulkers++;
                    }
                }
                boolean shulkerPlaced = isShulkerBox(placedType);
                if (DupeBudgetPolicy.containerCapExceeded(containers, shulkers, shulkerPlaced,
                        maxContainersPerChunk, maxShulkersPerChunk)) {
                    event.setCancelled(true);
                    recordBlock(DupeCategory.CHUNK_OVERLOAD, player,
                            "Blocked container placement at chunk cap (containers=" + containers
                                    + ", max=" + maxContainersPerChunk
                                    + ", shulkers=" + shulkers + ")",
                            "&cThis chunk has reached the safe container/shulker density limit.");
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerInteractEntity(PlayerInteractEntityEvent event) {
        if (!enabled) return;
        Player player = event.getPlayer();
        boolean bypassed = isBypassed(player);

        if (protectDeathDisconnectDupe && !bypassed && isPlayerActionBlocked(player)) {
            event.setCancelled(true);
            return;
        }

        if (protectChunkOverloadDupe && !bypassed && event.getRightClicked() instanceof ItemFrame) {
            ItemStack main = player.getInventory() != null ? player.getInventory().getItemInMainHand() : null;
            ItemStack off = player.getInventory() != null ? player.getInventory().getItemInOffHand() : null;
            if (isItemDataOversized(main) || isItemDataOversized(off)) {
                event.setCancelled(true);
                recordBlock(DupeCategory.CHUNK_OVERLOAD, player,
                        "Blocked inserting oversized item into ItemFrame",
                        "&cThis item exceeds safe chunk data size limits.");
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent event) {
        ChunkCoord coord = ChunkCoord.of(event.getChunk());
        if (coord != null) {
            chunkDataEstimates.remove(coord);
        }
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
            if (openEntityViewers.containsKey(entityId) || hasRecentEntityMutation(entityId)) {
                event.setCancelled(true);
                closeViewerForEntity(entity);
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
            if (openEntityViewers.containsKey(entityId) || hasRecentEntityMutation(entityId)) {
                event.setCancelled(true);
                closeViewerForEntity(entity);
                recordBlock(DupeCategory.MOUNT_INVENTORY, null,
                        "Blocked mount entering portal while inventory open/mutated",
                        null);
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
        if (existingUntil != null && now < existingUntil) {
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
    public void onPlayerBucketEmpty(PlayerBucketEmptyEvent event) {
        if (!enabled || !protectStringTripwireDupe) return;
        Player player = event.getPlayer();
        if (isBypassed(player)) return;

        Block target = event.getBlock();
        Block fallbackTarget = event.getBlockClicked() != null && event.getBlockFace() != null
                ? event.getBlockClicked().getRelative(event.getBlockFace()) : null;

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
        if (dispensed == null || !isLiquidBucket(dispensed.getType())) return;

        Block source = event.getBlock();
        if (source != null && source.getBlockData() instanceof Directional directional) {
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

        if (protectDeathDisconnectDupe && !bypassed && isPlayerActionBlocked(player)) {
            event.setCancelled(true);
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
            BlockCoord coord = BlockCoord.of(block);
            if (coord != null) {
                recentTripwireDropNanos.remove(coord);
            }
        }
        if (protectChunkOverloadDupe && isContainerMaterial(type)) {
            int handBytes = estimateItemDataBytes(event.getItemInHand(), 0);
            if (handBytes > 0) {
                setContainerBytesInChunk(block.getChunk(), BlockCoord.of(block), handBytes);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockDropItem(BlockDropItemEvent event) {
        if (!enabled || !protectStringTripwireDupe) return;
        Player player = event.getPlayer();
        if (isBypassed(player)) return;

        BlockState state = event.getBlockState();
        Material blockType = state != null ? state.getType() : event.getBlock().getType();
        if (!isTripwireOrHook(blockType)) return;
        List<Item> drops = event.getItems();

        BlockCoord coord = BlockCoord.of(event.getBlock());
        if (coord == null) return;
        long now = System.nanoTime();
        Long previousDrop = recentTripwireDropNanos.put(coord, now);
        boolean duplicateBurst = previousDrop != null
                && (now - previousDrop) < TRIPWIRE_DROP_COOLDOWN_NANOS;
        boolean keepOne = !duplicateBurst;

        if (drops != null) {
            boolean keptPrimary = false;
            boolean clamped = false;
            Iterator<Item> it = drops.iterator();
            while (it.hasNext()) {
                Item drop = it.next();
                if (drop == null || drop.getItemStack() == null) continue;
                Material dropType = drop.getItemStack().getType();
                if (dropType == Material.STRING || dropType == Material.TRIPWIRE_HOOK) {
                    boolean keep = keepOne && !keptPrimary;
                    if (keep) {
                        keptPrimary = true;
                        ItemStack stack = drop.getItemStack();
                        if (stack.getAmount() > 1) {
                            ItemStack single = stack.clone();
                            single.setAmount(1);
                            drop.setItemStack(single);
                            clamped = true;
                        }
                    } else {
                        it.remove();
                        clamped = true;
                    }
                }
            }
            if (clamped) {
                recordBlock(DupeCategory.STRING_TRIPWIRE, player,
                        "Clamped excess tripwire drop to single item at " + formatBlock(event.getBlock()),
                        null);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(ChunkLoadEvent event) {
        if (!enabled || !protectChunkOverloadDupe || event == null) return;
        Chunk chunk = event.getChunk();
        if (chunk == null) return;
        var scheduler = plugin.getSchedulerAdapter();
        if (scheduler == null) {
            return;
        }
        // Serialising every container inside ChunkLoadEvent froze the main thread during portal
        // or teleport bursts. The estimate is not urgent, so it runs one tick later instead.
        if (scheduler.runGlobalLater(() -> {
            if (enabled && chunk.isLoaded()) {
                seedChunkContainerBytes(chunk);
            }
        }, 1L) == null) {
            plugin.getLogger().fine("[DupeProtection] Chunk data estimate skipped: no scheduler task available.");
        }
    }

    private void seedChunkContainerBytes(Chunk chunk) {
        if (chunk == null) return;
        ChunkCoord chunkCoord = ChunkCoord.of(chunk);
        if (chunkCoord == null || chunkDataEstimates.containsKey(chunkCoord)) return;
        BlockState[] tiles;
        try {
            tiles = chunk.getTileEntities(false);
        } catch (RuntimeException ignored) {
            return;
        }
        if (tiles == null || tiles.length == 0) return;

        long deadline = System.nanoTime() + CHUNK_SEED_BUDGET_NANOS;
        int inspected = 0;
        int containerLimit = Math.max(16, chunkSeedMaxContainers);
        boolean truncated = false;
        for (BlockState state : tiles) {
            if (state == null || !isContainerMaterial(state.getType())) continue;
            if (inspected >= containerLimit || System.nanoTime() > deadline) {
                truncated = true;
                break;
            }
            inspected++;
            int containerBytes = estimateContainerStateBytes(state);
            if (containerBytes > 0) {
                BlockCoord blockCoord = new BlockCoord(chunk.getWorld().getUID(),
                        state.getX(), state.getY(), state.getZ());
                setContainerBytesInChunk(chunk, blockCoord, containerBytes);
            }
        }
        if (truncated) {
            warnChunkSeedTruncation(chunk, inspected, containerLimit);
        }
    }

    private void warnChunkSeedTruncation(Chunk chunk, int inspected, int containerLimit) {
        if (!chunkSeedTruncationWarned.compareAndSet(false, true)) return;
        ChunkCoord coord = ChunkCoord.of(chunk);
        plugin.getLogger().warning("[DupeProtection] Chunk data estimate for chunk "
                + (coord != null ? coord.x() + "," + coord.z() : "unknown")
                + " stopped after " + inspected + " of at most " + containerLimit
                + " container(s); this chunk's stored data is underestimated. Raise"
                + " features.dupe-protection.chunk-seed-max-containers if it holds more containers.");
    }

    private int estimateContainerStateBytes(BlockState state) {
        if (!(state instanceof InventoryHolder holder)) return 0;
        long bytes = 0L;
        try {
            Inventory inventory = holder.getInventory();
            if (inventory == null) return 0;
            for (ItemStack stack : inventory.getContents()) {
                if (stack == null || stack.getType().isAir()) continue;
                bytes += Math.max(64L, estimateItemDataBytes(stack, 0));
                if (bytes >= maxContainerDataBytes) {
                    return maxContainerDataBytes;
                }
            }
        } catch (RuntimeException ignored) {
            return 0;
        }
        return (int) Math.min(maxContainerDataBytes, bytes);
    }

    private PerformanceImpactAnalyzer.Timing startTiming(String category) {
        PerformanceImpactAnalyzer analyzer = plugin.getPerformanceAnalyzer();
        return analyzer != null ? analyzer.startTiming(category) : null;
    }

    private void registerContainerViewer(UUID playerId, List<BlockCoord> coords) {
        Set<BlockCoord> tracked = viewerToContainerBlocks.computeIfAbsent(
                playerId, ignored -> ConcurrentHashMap.newKeySet());
        for (BlockCoord coord : coords) {
            tracked.add(coord);
            openContainerViewers.computeIfAbsent(coord, ignored -> ConcurrentHashMap.newKeySet()).add(playerId);
        }
    }

    private void unregisterContainerViewer(UUID playerId) {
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

    private boolean hasContainerViewers(BlockCoord coord) {
        Set<UUID> viewers = openContainerViewers.get(coord);
        return viewers != null && !viewers.isEmpty();
    }

    private void closeContainerViewers(BlockCoord coord) {
        Set<UUID> viewers = openContainerViewers.remove(coord);
        if (viewers == null || viewers.isEmpty()) return;
        for (UUID viewerId : new ArrayList<>(viewers)) {
            Set<BlockCoord> viewerBlocks = viewerToContainerBlocks.get(viewerId);
            if (viewerBlocks != null) {
                viewerBlocks.remove(coord);
                if (viewerBlocks.isEmpty()) {
                    viewerToContainerBlocks.remove(viewerId, viewerBlocks);
                }
            }
            scheduleCloseInventory(viewerId);
        }
    }

    private boolean anyContainerLocked(List<BlockCoord> coords) {
        long now = System.nanoTime();
        for (BlockCoord coord : coords) {
            Long until = lockedContainersUntilNanos.get(coord);
            if (until != null) {
                if (now < until) {
                    return true;
                }
                lockedContainersUntilNanos.remove(coord, until);
            }
        }
        return false;
    }

    private static boolean allContainersPhysicallyIntact(List<BlockCoord> coords) {
        for (BlockCoord coord : coords) {
            World world = Bukkit.getWorld(coord.worldId());
            if (world == null) return false;
            if (!world.isChunkLoaded(coord.x() >> 4, coord.z() >> 4)) return false;
            Block block = world.getBlockAt(coord.x(), coord.y(), coord.z());
            if (!isContainerMaterial(block.getType())) {
                return false;
            }
        }
        return true;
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
            Block block = blockHolder.getBlock();
            BlockCoord coord = BlockCoord.of(block);
            return coord == null ? List.of() : List.of(coord);
        }
        return List.of();
    }

    private static void addHolderCoord(List<BlockCoord> target, InventoryHolder side) {
        if (side instanceof BlockInventoryHolder blockHolder) {
            BlockCoord coord = BlockCoord.of(blockHolder.getBlock());
            if (coord != null) target.add(coord);
        }
    }

    private static Chunk extractChunk(InventoryHolder holder) {
        if (holder instanceof DoubleChest doubleChest) {
            Location loc = doubleChest.getLocation();
            if (loc != null && loc.getWorld() != null) {
                return loc.getWorld().getChunkAt(loc.getBlockX() >> 4, loc.getBlockZ() >> 4);
            }
        } else if (holder instanceof BlockInventoryHolder blockHolder) {
            Block block = blockHolder.getBlock();
            if (block != null) {
                return block.getChunk();
            }
        }
        return null;
    }

    private static Entity extractProtectedEntity(InventoryHolder holder) {
        if (holder instanceof Entity entity && isProtectedInventoryEntity(entity)) {
            return entity;
        }
        return null;
    }

    private static boolean isProtectedInventoryEntity(Entity entity) {
        if (entity == null) return false;
        return entity instanceof ChestedHorse
                || entity instanceof ChestBoat
                || entity instanceof StorageMinecart
                || entity instanceof HopperMinecart
                || entity.getType().name().endsWith("_CHEST_RAFT");
    }

    private void unregisterEntityViewer(UUID playerId) {
        UUID entityId = viewerToEntity.remove(playerId);
        if (entityId != null) {
            openEntityViewers.remove(entityId, playerId);
        }
    }

    private boolean isEntityLockedDead(UUID entityId) {
        Long until = deadOrRemovedEntities.get(entityId);
        if (until == null) return false;
        if (System.nanoTime() < until) return true;
        deadOrRemovedEntities.remove(entityId, until);
        return false;
    }

    private boolean hasRecentEntityMutation(UUID entityId) {
        Long ts = lastEntityMutationNanos.get(entityId);
        return ts != null && (System.nanoTime() - ts) < ENTITY_MUTATION_WINDOW_NANOS;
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
        World entityWorld = entity.getWorld();
        if (playerWorld == null || !playerWorld.equals(entityWorld)) {
            return false;
        }
        Location pLoc = player.getLocation();
        Location eLoc = entity.getLocation();
        if (pLoc == null || eLoc == null || pLoc.distanceSquared(eLoc) > MAX_ENTITY_INTERACT_DISTANCE_SQ) {
            return false;
        }
        UUID owner = openEntityViewers.get(entityId);
        return owner == null || owner.equals(playerId);
    }

    private void closeViewerForEntity(Entity entity) {
        if (entity == null) return;
        UUID entityId = entity.getUniqueId();
        UUID viewerId = openEntityViewers.remove(entityId);
        if (viewerId == null) return;
        viewerToEntity.remove(viewerId, entityId);
        scheduleCloseInventory(viewerId);
    }

    private void closeInventoryImmediately(Player player) {
        if (player == null) return;
        try {
            if (player.getOpenInventory() != null) {
                player.closeInventory();
            }
        } catch (RuntimeException ignored) {
        }
    }

    private void scheduleCloseInventory(Player player) {
        if (player != null) {
            scheduleCloseInventory(player.getUniqueId());
        }
    }

    private void scheduleCloseInventory(UUID playerId) {
        if (playerId == null) return;
        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        if (scheduler != null && scheduler.isFolia()) {
            scheduler.runGlobal(() -> {
                Player player = Bukkit.getPlayer(playerId);
                if (player == null) return;
                scheduler.runEntity(player, () -> {
                    if (player.isOnline()) {
                        closeInventoryImmediately(player);
                    }
                });
            });
            return;
        }

        Player player = Bukkit.getPlayer(playerId);
        if (player == null || !player.isOnline()) return;
        if (Bukkit.isPrimaryThread()) {
            closeInventoryImmediately(player);
            return;
        }
        if (scheduler != null) {
            scheduler.runEntity(player, () -> {
                if (player.isOnline()) {
                    closeInventoryImmediately(player);
                }
            });
            return;
        }
        try {
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (player.isOnline()) {
                    closeInventoryImmediately(player);
                }
            });
        } catch (RuntimeException ignored) {
            if (inventoryCloseFallbackWarned.compareAndSet(false, true)) {
                plugin.getLogger().warning("[DupeProtection] Could not schedule an inventory close for "
                        + player.getName() + ": no scheduler adapter and no global scheduler are available.");
            }
        }
    }

    private static boolean isContainerTopInventory(Inventory topInventory, InventoryHolder holder) {
        if (topInventory == null || holder == null) return false;
        if (holder instanceof Player) return false;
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
        int topSize = topInventory != null ? topInventory.getSize() : 0;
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

        var playerInv = player.getInventory();
        ClickType clickType = event.getClick();

        if (clickType == ClickType.NUMBER_KEY && playerInv != null) {
            int hotbar = event.getHotbarButton();
            if (hotbar >= 0 && hotbar < 9) {
                ItemStack hotbarItem = playerInv.getItem(hotbar);
                int hotbarBytes = estimateItemDataBytes(hotbarItem, 0);
                if (hotbarBytes > maxItemDataBytes) {
                    return true;
                }
            }
        }

        if (clickType == ClickType.SWAP_OFFHAND && playerInv != null) {
            ItemStack offhandItem = playerInv.getItemInOffHand();
            int offhandBytes = estimateItemDataBytes(offhandItem, 0);
            if (offhandBytes > maxItemDataBytes) {
                return true;
            }
        }

        if (containerTop && (clickedTop || shiftIntoTop)) {
            int netDelta = cachedClickNetDelta(event, player, topInventory);
            if (netDelta > 0 && wouldOverflowContainerOrChunk(
                    topInventory, holder, rawSlot, shiftIntoTop, shiftIntoTop ? current : null, netDelta)) {
                return true;
            }
        }

        return false;
    }

    private int cachedClickNetDelta(InventoryClickEvent event, Player player, Inventory topInventory) {
        Integer cached = clickDeltaCache.get(event);
        if (cached != null) {
            return cached;
        }
        int delta = computeClickNetDelta(event, player, topInventory);
        clickDeltaCache.put(event, delta);
        return delta;
    }

    private int computeClickNetDelta(InventoryClickEvent event, Player player, Inventory topInventory) {
        int topSize = topInventory != null ? topInventory.getSize() : 0;
        int rawSlot = event.getRawSlot();
        boolean clickedTop = rawSlot >= 0 && rawSlot < topSize;
        boolean shiftIntoTop = event.isShiftClick() && rawSlot >= topSize;

        ItemStack current = event.getCurrentItem();
        int currentBytes = estimateItemDataBytes(current, 0);

        if (shiftIntoTop) {
            if (currentBytes <= 0) {
                return 0;
            }
            return currentBytes;
        }

        ClickType clickType = event.getClick();
        if (clickType == ClickType.DOUBLE_CLICK || event.getAction() == InventoryAction.COLLECT_TO_CURSOR) {
            return computeDoubleClickDelta(topInventory, event.getCursor(), current, topSize, rawSlot);
        }

        if (!clickedTop) {
            return 0;
        }

        var playerInv = player != null ? player.getInventory() : null;

        if (clickType == ClickType.NUMBER_KEY && playerInv != null) {
            int hotbar = event.getHotbarButton();
            if (hotbar >= 0 && hotbar < 9) {
                int hotbarBytes = estimateItemDataBytes(playerInv.getItem(hotbar), 0);
                return hotbarBytes - currentBytes;
            }
            return 0;
        }

        if (clickType == ClickType.SWAP_OFFHAND && playerInv != null) {
            int offhandBytes = estimateItemDataBytes(playerInv.getItemInOffHand(), 0);
            return offhandBytes - currentBytes;
        }

        if (clickType == ClickType.SHIFT_LEFT || clickType == ClickType.SHIFT_RIGHT) {
            if (currentBytes <= 0 || (playerInv != null && !hasSpaceInPlayerStorage(playerInv, current))) {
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
        int cursorBytes = estimateItemDataBytes(cursor, 0);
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

    private static boolean hasSpaceInPlayerStorage(org.bukkit.inventory.PlayerInventory playerInv, ItemStack incoming) {
        if (playerInv == null || incoming == null || incoming.getType().isAir()) {
            return false;
        }
        ItemStack[] contents = playerInv.getStorageContents();
        if (contents == null) {
            contents = playerInv.getContents();
        }
        if (contents == null) {
            return true;
        }
        int maxStack = Math.max(1, incoming.getMaxStackSize());
        int limit = Math.min(36, contents.length);
        for (int i = 0; i < limit; i++) {
            ItemStack existing = contents[i];
            if (existing == null || existing.getType().isAir()) {
                return true;
            }
            if (existing.getAmount() < maxStack && incoming.isSimilar(existing)) {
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
        if (topInventory == null || topSize <= 0) {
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
        return (int) -Math.min(Integer.MAX_VALUE / 4, removedBytes);
    }

    private boolean wouldDragOverflowContainerOrChunk(InventoryDragEvent event,
                                                      Inventory topInventory,
                                                      InventoryHolder holder,
                                                      int cursorBytes) {
        int topSize = topInventory.getSize();
        List<ContainerSlice> slices = extractContainerSlices(topInventory, holder);
        DragDelta dragDelta = computeDragSliceDeltas(event, topInventory, slices, cursorBytes);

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
            long sliceCurrent = sumInventoryBytes(topInventory, slice.startSlot(), slice.endSlotExclusive());
            if (wouldSliceExceedChunkBudget(slice, sliceCurrent + sliceDelta)) {
                return true;
            }
        }
        return false;
    }

    private void commitDragDelta(InventoryDragEvent event, Inventory topInventory, InventoryHolder holder) {
        List<ContainerSlice> slices = extractContainerSlices(topInventory, holder);
        if (slices.isEmpty()) return;

        int cursorBytes = estimateItemDataBytes(event.getOldCursor(), 0);
        DragDelta dragDelta = computeDragSliceDeltas(event, topInventory, slices, cursorBytes);
        for (Map.Entry<ContainerSlice, Long> entry : dragDelta.sliceDeltas().entrySet()) {
            ContainerSlice slice = entry.getKey();
            long delta = entry.getValue();
            if (addContainerBytesIfTracked(slice.chunk(), slice.coord(), delta)) {
                continue;
            }
            long sliceCurrent = sumInventoryBytes(topInventory, slice.startSlot(), slice.endSlotExclusive());
            long updated = Math.max(0L, sliceCurrent + delta);
            setContainerBytesInChunk(slice.chunk(), slice.coord(), updated);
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
        if (newItems != null && !newItems.isEmpty()) {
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
        int size = container.getSize();
        long containerTotal = sumInventoryBytes(container, 0, size);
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
        long sliceCurrent = (slices.size() == 1)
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
        if (addContainerBytesIfTracked(targetSlice.chunk(), targetSlice.coord(), netDelta)) {
            return;
        }
        long sliceCurrent = sumInventoryBytes(container, targetSlice.startSlot(), targetSlice.endSlotExclusive());
        long updated = Math.max(0L, sliceCurrent + netDelta);
        setContainerBytesInChunk(targetSlice.chunk(), targetSlice.coord(), updated);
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
        ChunkCoord chunkCoord = ChunkCoord.of(slice.chunk());
        if (chunkCoord == null) return false;
        ChunkDataTracker tracker = chunkDataEstimates.get(chunkCoord);
        long otherBytes = tracker != null ? tracker.sumExcluding(slice.coord()) : 0L;
        return DupeBudgetPolicy.exceedsTotal(otherBytes, updatedSliceBytes, maxChunkDataBytes);
    }

    private boolean wouldExceedChunkDataBudget(Chunk chunk, int incomingBytes) {
        ChunkCoord coord = ChunkCoord.of(chunk);
        if (coord == null) return false;
        ChunkDataTracker tracker = chunkDataEstimates.get(coord);
        long establishedBytes = tracker != null ? tracker.sumAll() : 0L;
        return DupeBudgetPolicy.exceedsByDelta(establishedBytes, incomingBytes, maxChunkDataBytes);
    }

    private boolean addContainerBytesIfTracked(Chunk chunk, BlockCoord containerCoord, long delta) {
        ChunkCoord chunkCoord = ChunkCoord.of(chunk);
        if (chunkCoord == null || containerCoord == null) return false;
        ChunkDataTracker tracker = chunkDataEstimates.get(chunkCoord);
        if (tracker == null) return false;
        return tracker.addContainerBytes(containerCoord, delta, System.nanoTime());
    }

    private void setContainerBytesInChunk(Chunk chunk, BlockCoord containerCoord, long bytes) {
        ChunkCoord chunkCoord = ChunkCoord.of(chunk);
        if (chunkCoord == null || containerCoord == null) return;
        long now = System.nanoTime();
        if (!chunkDataEstimates.containsKey(chunkCoord) && chunkDataEstimates.size() >= CHUNK_BYTES_CACHE_MAX) {
            evictOldestChunkEstimate(now);
        }
        ChunkDataTracker tracker = chunkDataEstimates.computeIfAbsent(chunkCoord, ignored -> new ChunkDataTracker(now));
        tracker.setContainerBytes(containerCoord, bytes, now);
    }

    private void removeContainerFromChunkEstimate(Block block) {
        if (block == null) return;
        BlockCoord blockCoord = BlockCoord.of(block);
        ChunkCoord chunkCoord = ChunkCoord.of(block.getChunk());
        if (blockCoord == null || chunkCoord == null) return;
        ChunkDataTracker tracker = chunkDataEstimates.get(chunkCoord);
        if (tracker != null) {
            tracker.removeContainer(blockCoord, System.nanoTime());
        }
    }

    private void evictOldestChunkEstimate(long now) {
        ChunkCoord oldestKey = null;
        ChunkDataTracker oldestVal = null;
        long oldestTs = Long.MAX_VALUE;
        for (Map.Entry<ChunkCoord, ChunkDataTracker> entry : chunkDataEstimates.entrySet()) {
            ChunkDataTracker tracker = entry.getValue();
            if (tracker == null) {
                chunkDataEstimates.remove(entry.getKey());
                return;
            }
            if ((now - tracker.updatedAtNanos) >= CHUNK_BYTES_TTL_NANOS) {
                chunkDataEstimates.remove(entry.getKey(), tracker);
                return;
            }
            if (tracker.updatedAtNanos < oldestTs) {
                oldestTs = tracker.updatedAtNanos;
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
            int size = container != null ? container.getSize() : 54;
            int half = size / 2;
            List<ContainerSlice> slices = new ArrayList<>(2);
            if (doubleChest.getLeftSide(false) instanceof BlockInventoryHolder left) {
                Block leftBlock = left.getBlock();
                BlockCoord leftCoord = BlockCoord.of(leftBlock);
                if (leftCoord != null) {
                    slices.add(new ContainerSlice(leftCoord, leftBlock.getChunk(), 0, half));
                }
            }
            if (doubleChest.getRightSide(false) instanceof BlockInventoryHolder right) {
                Block rightBlock = right.getBlock();
                BlockCoord rightCoord = BlockCoord.of(rightBlock);
                if (rightCoord != null) {
                    slices.add(new ContainerSlice(rightCoord, rightBlock.getChunk(), half, size));
                }
            }
            if (!slices.isEmpty()) {
                return slices;
            }
            Location loc = doubleChest.getLocation();
            if (loc != null && loc.getWorld() != null) {
                BlockCoord coord = new BlockCoord(loc.getWorld().getUID(), loc.getBlockX(), loc.getBlockY(), loc.getBlockZ());
                return List.of(new ContainerSlice(coord, loc.getWorld().getChunkAt(loc.getBlockX() >> 4, loc.getBlockZ() >> 4), 0, size));
            }
            return List.of();
        }
        if (holder instanceof BlockInventoryHolder blockHolder) {
            Block block = blockHolder.getBlock();
            BlockCoord coord = BlockCoord.of(block);
            if (coord != null) {
                int size = container != null ? container.getSize() : 27;
                return List.of(new ContainerSlice(coord, block.getChunk(), 0, size));
            }
        }
        return List.of();
    }

    private static ContainerSlice resolveTargetSlice(List<ContainerSlice> slices,
                                                     Inventory container,
                                                     int rawSlot,
                                                     boolean shiftIntoTop,
                                                     ItemStack incomingItem) {
        if (slices.isEmpty()) return null;
        if (slices.size() == 1) return slices.get(0);
        if (!shiftIntoTop && rawSlot >= 0) {
            ContainerSlice bySlot = findSliceForSlot(slices, rawSlot);
            if (bySlot != null) return bySlot;
        }
        if (container != null) {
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

    private int estimateItemDataBytes(ItemStack stack, int depth) {
        if (stack == null || stack.getType().isAir()) return 0;
        if (depth > MAX_ITEM_META_DEPTH) return Integer.MAX_VALUE / 4;
        if (!stack.hasItemMeta()) return 0;

        ItemMeta meta = stack.getItemMeta();
        if (meta == null) return 0;

        if (meta instanceof BookMeta bookMeta && isBookMetaOversized(bookMeta)) {
            return Integer.MAX_VALUE / 4;
        }

        // Fast path: plain gear meta has no payload worth serialising. The SNBT export used to
        // run before every cache lookup, so it dominated the cost of ordinary inventory events.
        if (!meta.hasDisplayName() && !meta.hasLore() && !meta.hasEnchants()
                && !meta.hasCustomModelData()
                && !(meta instanceof BookMeta) && !(meta instanceof BlockStateMeta)
                && !(meta instanceof BundleMeta)) {
            try {
                if (meta.getPersistentDataContainer().isEmpty()) {
                    return 64;
                }
            } catch (RuntimeException ignored) {
            }
        }

        long now = System.nanoTime();
        String serializedSnbt = readSerializedMetaString(meta);
        MetaCacheKey cacheKey = null;
        ItemSizeShard shard = null;
        if (depth == 0 && serializedSnbt != null
                && serializedSnbt.length() <= MAX_CACHED_META_SERIALIZED_CHARS) {
            try {
                cacheKey = new MetaCacheKey(stack.getType(), serializedSnbt);
                shard = shardFor(cacheKey);
                synchronized (shard) {
                    CachedItemSize cached = shard.entries.get(cacheKey);
                    if (cached != null) {
                        if (now < cached.expiresAtNanos()) {
                            return cached.bytes();
                        }
                        shard.entries.remove(cacheKey);
                    }
                }
            } catch (RuntimeException ignored) {
                cacheKey = null;
                shard = null;
            }
        }

        long bytes = 0L;

        if (serializedSnbt != null && serializedSnbt.length() > 2) {
            if (hasOversizedNestedMeta(meta, depth)) {
                return Integer.MAX_VALUE / 4;
            }
            bytes = serializedSnbt.getBytes(StandardCharsets.UTF_8).length;
        } else {
            if (meta instanceof BookMeta bookMeta) {
                String title = bookMeta.getTitle();
                String author = bookMeta.getAuthor();
                if (title != null) bytes += title.getBytes(StandardCharsets.UTF_8).length;
                if (author != null) bytes += author.getBytes(StandardCharsets.UTF_8).length;
                List<String> pages = bookMeta.getPages();
                if (pages != null) {
                    for (String page : pages) {
                        if (page != null) {
                            bytes += page.getBytes(StandardCharsets.UTF_8).length;
                        }
                    }
                }
            }

            if (meta instanceof BlockStateMeta stateMeta) {
                try {
                    if (stateMeta.hasBlockState()) {
                        BlockState bs = stateMeta.getBlockState();
                        if (bs instanceof InventoryHolder ih && ih.getInventory() != null) {
                            for (ItemStack inner : ih.getInventory().getContents()) {
                                if (inner != null && !inner.getType().isAir()) {
                                    bytes += 64L + estimateItemDataBytes(inner, depth + 1);
                                    if (bytes > maxItemDataBytes) {
                                        break;
                                    }
                                }
                            }
                        }
                    }
                } catch (RuntimeException ignored) {
                }
            }

            if (meta instanceof BundleMeta bundleMeta) {
                try {
                    Collection<ItemStack> items = bundleMeta.getItems();
                    if (items != null) {
                        for (ItemStack inner : items) {
                            if (inner != null && !inner.getType().isAir()) {
                                bytes += 64L + estimateItemDataBytes(inner, depth + 1);
                                if (bytes > maxItemDataBytes) {
                                    break;
                                }
                            }
                        }
                    }
                } catch (RuntimeException ignored) {
                }
            }

            try {
                PersistentDataContainer pdc = meta.getPersistentDataContainer();
                if (pdc != null) {
                    bytes += estimatePdcBytes(pdc, 0);
                }
            } catch (RuntimeException ignored) {
            }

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
        }

        int result = (int) Math.min(Integer.MAX_VALUE / 4, bytes);
        if (cacheKey != null && shard != null) {
            synchronized (shard) {
                shard.entries.put(cacheKey, new CachedItemSize(result, now + ITEM_SIZE_CACHE_TTL_NANOS));
            }
        }
        return result;
    }

    private boolean hasOversizedNestedMeta(ItemMeta meta, int depth) {
        if (meta instanceof BlockStateMeta stateMeta) {
            try {
                if (stateMeta.hasBlockState()) {
                    BlockState bs = stateMeta.getBlockState();
                    if (bs instanceof InventoryHolder ih && ih.getInventory() != null) {
                        for (ItemStack inner : ih.getInventory().getContents()) {
                            if (inner != null && !inner.getType().isAir()
                                    && estimateItemDataBytes(inner, depth + 1) > maxItemDataBytes) {
                                return true;
                            }
                        }
                    }
                }
            } catch (RuntimeException ignored) {
            }
        }
        if (meta instanceof BundleMeta bundleMeta) {
            try {
                Collection<ItemStack> items = bundleMeta.getItems();
                if (items != null) {
                    for (ItemStack inner : items) {
                        if (inner != null && !inner.getType().isAir()
                                && estimateItemDataBytes(inner, depth + 1) > maxItemDataBytes) {
                            return true;
                        }
                    }
                }
            } catch (RuntimeException ignored) {
            }
        }
        return false;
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
                shard.entries.clear();
            }
        }
    }

    private static String readSerializedMetaString(ItemMeta meta) {
        if (meta == null) return null;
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
        String plain = AdventureText.plain(component);
        if (plain == null || plain.isEmpty()) return fallbackBytes;
        return Math.max(16L, plain.getBytes(StandardCharsets.UTF_8).length);
    }

    private static long estimatePdcBytes(PersistentDataContainer pdc, int depth) {
        if (pdc == null || depth > MAX_ITEM_META_DEPTH) return 0L;
        long bytes = 0L;
        for (NamespacedKey key : pdc.getKeys()) {
            if (key == null) continue;
            bytes += key.toString().length() + 16L;
            try {
                if (pdc.has(key, PersistentDataType.STRING)) {
                    String s = pdc.get(key, PersistentDataType.STRING);
                    if (s != null) bytes += s.getBytes(StandardCharsets.UTF_8).length;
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
                    PersistentDataContainer nested = pdc.get(key, PersistentDataType.TAG_CONTAINER);
                    bytes += estimatePdcBytes(nested, depth + 1);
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

    private boolean isBookMetaOversized(BookMeta bookMeta) {
        if (bookMeta == null) return false;
        if (bookMeta.getPageCount() > maxBookPages) {
            return true;
        }
        long totalBytes = 0L;
        String title = bookMeta.getTitle();
        String author = bookMeta.getAuthor();
        if (title != null) totalBytes += title.getBytes(StandardCharsets.UTF_8).length;
        if (author != null) totalBytes += author.getBytes(StandardCharsets.UTF_8).length;

        List<String> pages = bookMeta.getPages();
        if (pages != null) {
            if (pages.size() > maxBookPages) {
                return true;
            }
            for (String page : pages) {
                if (page == null) continue;
                int pageBytes = page.getBytes(StandardCharsets.UTF_8).length;
                if (pageBytes > maxBookPageBytes) {
                    return true;
                }
                totalBytes += pageBytes;
                if (totalBytes > maxBookTotalBytes) {
                    return true;
                }
            }
        }
        return totalBytes > maxBookTotalBytes;
    }

    private static BlockState[] readTileEntitiesNoSnapshot(Chunk chunk) {
        if (chunk == null) return null;
        try {
            BlockState[] states = chunk.getTileEntities(false);
            if (states != null) return states;
        } catch (RuntimeException ignored) {
        }
        return chunk.getTileEntities();
    }

    private static boolean isContainerMaterial(Material type) {
        if (type == null || type.isAir()) return false;
        return switch (type) {
            case CHEST,
                 TRAPPED_CHEST,
                 BARREL,
                 HOPPER,
                 DISPENSER,
                 DROPPER,
                 FURNACE,
                 BLAST_FURNACE,
                 SMOKER,
                 BREWING_STAND,
                 LECTERN,
                 SHULKER_BOX -> true;
            default -> {
                String name = type.name();
                yield name.endsWith("_SHULKER_BOX")
                        || "COPPER_CHEST".equals(name)
                        || name.endsWith("_COPPER_CHEST")
                        || name.endsWith("_SHELF")
                        || "CRAFTER".equals(name)
                        || "CHISELED_BOOKSHELF".equals(name)
                        || "DECORATED_POT".equals(name);
            }
        };
    }

    private static boolean isImmovableContainer(Material type) {
        if (type == null || type.isAir()) return false;
        return isContainerMaterial(type) && !isShulkerBox(type);
    }

    private static boolean isShulkerBox(Material type) {
        if (type == null) return false;
        return type == Material.SHULKER_BOX || type.name().endsWith("_SHULKER_BOX");
    }

    private static boolean isGravityBlock(Material type) {
        if (type == null || type.isAir()) return false;
        return switch (type) {
            case SAND,
                 RED_SAND,
                 GRAVEL,
                 DRAGON_EGG,
                 ANVIL,
                 CHIPPED_ANVIL,
                 DAMAGED_ANVIL -> true;
            default -> {
                String name = type.name();
                yield name.endsWith("_CONCRETE_POWDER")
                        || "SUSPICIOUS_SAND".equals(name)
                        || "SUSPICIOUS_GRAVEL".equals(name)
                        || type.hasGravity();
            }
        };
    }

    private static boolean isPortalBlock(Material type) {
        return type == Material.END_PORTAL
                || type == Material.END_GATEWAY
                || type == Material.NETHER_PORTAL;
    }

    private static boolean isPortalBlockOrAdjacent(Block block) {
        if (block == null) return false;
        if (isPortalBlock(block.getType())) return true;
        for (BlockFace face : ALL_FACES) {
            Block adj = block.getRelative(face);
            if (adj != null && isPortalBlock(adj.getType())) {
                return true;
            }
        }
        return false;
    }

    static boolean isTripwireOrHook(Material type) {
        return type == Material.TRIPWIRE || type == Material.TRIPWIRE_HOOK;
    }

    private static boolean isTripwireOrAdjacent(Block block) {
        if (block == null) return false;
        if (isTripwireOrHook(block.getType())) return true;
        for (BlockFace face : HORIZONTAL_FACES) {
            Block adj = block.getRelative(face);
            if (adj != null && isTripwireOrHook(adj.getType())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasAdjacentFluid(Block block) {
        if (block == null) return false;
        if (isFluid(block.getType())) return true;
        for (BlockFace face : ALL_FACES) {
            Block adj = block.getRelative(face);
            if (adj != null && isFluid(adj.getType())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isFluid(Material type) {
        return type == Material.WATER || type == Material.LAVA;
    }

    private static boolean isLiquidBucket(Material type) {
        if (type == null) return false;
        return type == Material.WATER_BUCKET
                || type == Material.LAVA_BUCKET
                || type == Material.POWDER_SNOW_BUCKET
                || (type.name().endsWith("_BUCKET") && type != Material.BUCKET && type != Material.MILK_BUCKET);
    }

    private void recordBlock(DupeCategory category, Player player, String logMessage, String playerNotice) {
        totalBlockedAttempts.increment();
        switch (category) {
            case PISTON_CONTAINER -> pistonContainerBlocks.increment();
            case MOUNT_INVENTORY -> mountInventoryBlocks.increment();
            case CHUNK_OVERLOAD -> chunkOverloadBlocks.increment();
            case PORTAL_GRAVITY -> portalGravityBlocks.increment();
            case DEATH_DISCONNECT -> deathDisconnectBlocks.increment();
            case STRING_TRIPWIRE -> stringTripwireBlocks.increment();
        }

        if (player != null && playerNotice != null && player.isOnline()) {
            long now = System.nanoTime();
            Long lastWarn = lastPlayerWarnNanos.get(player.getUniqueId());
            if (lastWarn == null || (now - lastWarn) >= TimeUnit.SECONDS.toNanos(2)) {
                lastPlayerWarnNanos.put(player.getUniqueId(), now);
                player.sendMessage(AdventureText.prefixed(messagePrefix, playerNotice));
            }
        }

        if (logBlockedAttempts) {
            AtomicLong categoryLimiter = categoryLogNanos.get(category);
            if (categoryLimiter != null) {
                long now = System.nanoTime();
                long lastLog = categoryLimiter.get();
                if (lastLog == Long.MIN_VALUE || (now - lastLog) >= TimeUnit.SECONDS.toNanos(2)) {
                    if (categoryLimiter.compareAndSet(lastLog, now)) {
                        String who = player != null ? " [" + player.getName() + "]" : "";
                        plugin.getLogger().warning("[DupeProtection] " + category.label + who + ": " + logMessage);
                    }
                }
            }
        }

        if (notifyAdmins && player != null) {
            Component component = AdventureText.deserialize("&8[&cDupeGuard&8] &e")
                    .append(Component.text(player.getName()))
                    .append(AdventureText.deserialize(" &7triggered &c" + category.label));
            SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
            if (scheduler != null && scheduler.isFolia()) {
                scheduler.runGlobal(() -> {
                    for (Player online : Bukkit.getOnlinePlayers()) {
                        if (online == null) continue;
                        scheduler.runEntity(online, () -> {
                            if (online.isOnline() && online.hasPermission("nolag.alerts")) {
                                online.sendMessage(component);
                            }
                        });
                    }
                });
            } else {
                for (Player online : Bukkit.getOnlinePlayers()) {
                    if (online != null && online.isOnline() && online.hasPermission("nolag.alerts")) {
                        online.sendMessage(component);
                    }
                }
            }
        }
    }

    private static String formatBlock(Block block) {
        if (block == null || block.getWorld() == null) return "unknown";
        return block.getWorld().getName() + "(" + block.getX() + "," + block.getY() + "," + block.getZ() + ")";
    }

    private int clampSetting(String path, int configured, int minimum, int maximum) {
        int clamped = clampInt(configured, minimum, maximum);
        if (clamped != configured) {
            plugin.getLogger().warning("[DupeProtection] " + path + "=" + configured
                    + " is outside " + minimum + ".." + maximum + "; using " + clamped + ".");
        }
        return clamped;
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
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
            if (block == null || block.getWorld() == null) return null;
            return new BlockCoord(block.getWorld().getUID(), block.getX(), block.getY(), block.getZ());
        }
    }

    private record ChunkCoord(UUID worldId, int x, int z) {
        static ChunkCoord of(Chunk chunk) {
            if (chunk == null || chunk.getWorld() == null) return null;
            return new ChunkCoord(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ());
        }
    }

    private record ContainerSlice(BlockCoord coord, Chunk chunk, int startSlot, int endSlotExclusive) {
    }

    private record DragDelta(long totalNetDelta, Map<ContainerSlice, Long> sliceDeltas) {
    }

    private record MetaCacheKey(Material material, String serializedMeta) {
    }

    private static final class ItemSizeShard {
        final Map<MetaCacheKey, CachedItemSize> entries = new LinkedHashMap<>(ITEM_SIZE_CACHE_SHARD_MAX + 16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<MetaCacheKey, CachedItemSize> eldest) {
                return size() > ITEM_SIZE_CACHE_SHARD_MAX;
            }
        };
    }

    private record CachedItemSize(int bytes, long expiresAtNanos) {
    }

    private static final class ChunkDataTracker {
        final Map<BlockCoord, Long> containerBytes = new ConcurrentHashMap<>();
        volatile long updatedAtNanos;

        ChunkDataTracker(long now) {
            this.updatedAtNanos = now;
        }

        synchronized void setContainerBytes(BlockCoord coord, long bytes, long now) {
            if (coord == null) return;
            if (bytes <= 0L) {
                containerBytes.remove(coord);
            } else {
                containerBytes.put(coord, bytes);
            }
            this.updatedAtNanos = now;
        }

        synchronized boolean addContainerBytes(BlockCoord coord, long delta, long now) {
            if (coord == null) return false;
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
            this.updatedAtNanos = now;
            return true;
        }

        synchronized void removeContainer(BlockCoord coord, long now) {
            if (coord == null) return;
            containerBytes.remove(coord);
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
