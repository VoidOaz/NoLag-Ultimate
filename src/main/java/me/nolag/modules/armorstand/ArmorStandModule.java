package me.nolag.modules.armorstand;

import com.destroystokyo.paper.event.entity.EntityAddToWorldEvent;
import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;
import me.nolag.NoLag;
import me.nolag.platform.PlatformDetector;
import me.nolag.platform.SchedulerAdapter;
import me.nolag.platform.SchedulerAdapter.TaskHandle;
import me.nolag.text.AdventureText;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.Directional;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockDispenseEvent;
import org.bukkit.event.entity.EntityPlaceEvent;
import org.bukkit.event.entity.EntitySpawnEvent;
import org.bukkit.event.entity.EntityTeleportEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.event.world.WorldUnloadEvent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

/**
 * Per-chunk Armor Stand limit.
 *
 * <p>Counts stay close to reality in three ways: world events keep the index current, a bounded
 * background re-sync repairs drift caused by missed events or entity removal by other plugins, and
 * {@link #trimCaches()} caps the index size so force-loaded chunks cannot grow it forever.</p>
 */
public final class ArmorStandModule implements Listener {

    private static final long BYPASS_TTL_NANOS = TimeUnit.SECONDS.toNanos(10L);
    private static final int BYPASS_CAPACITY = 2_048;
    private static final int MAX_TRACKED_CHUNKS = 20_000;
    private static final int RESYNC_BUDGET = 8;
    private static final long MAINTENANCE_PERIOD_TICKS = 200L;

    private final NoLag plugin;
    private final ArmorStandChunkIndex index = new ArmorStandChunkIndex();
    private final Map<UUID, Long> bypassedSpawns = new ConcurrentHashMap<>();
    private final LongAdder blockedPlacements = new LongAdder();
    private final LongAdder blockedDispenserPlacements = new LongAdder();
    private final LongAdder bypassedPlacements = new LongAdder();
    private final LongAdder resyncedChunks = new LongAdder();

    private volatile boolean enabled = true;
    private volatile boolean folia = false;
    private volatile int limitPerChunk = 15;
    private volatile Component formattedLimitMessage = Component.empty();

    private TaskHandle bootstrapTask;
    private TaskHandle maintenanceTask;
    private final Deque<ArmorStandChunkIndex.ChunkKey> bootstrapCoords = new ArrayDeque<>();
    private final Deque<ArmorStandChunkIndex.ChunkKey> resyncQueue = new ArrayDeque<>();
    private volatile boolean fallbackWarned;

    public ArmorStandModule(NoLag plugin) {
        this.plugin = plugin;
        reload();
    }

    public synchronized void reload() {
        enabled = me.nolag.config.FeatureFlags.flagEnabled(plugin.getConfig(),
                me.nolag.config.FeatureFlags.ARMOR_STAND_LIMITER);
        folia = PlatformDetector.isFolia(plugin.getSchedulerAdapter());
        limitPerChunk = Math.max(1, Math.min(5_000,
                plugin.getConfig().getInt("settings.armor-stand-limit-per-chunk", 15)));
        String message = plugin.getConfig().getString(
                "messages.armor-limit-reached",
                "&cThis chunk has reached the Armor Stand limit (%limit%)!");
        if (message == null || message.isBlank()) {
            message = "&cThis chunk has reached the Armor Stand limit (%limit%)!";
        }
        formattedLimitMessage = AdventureText.deserialize(
                message.replace("%limit%", String.valueOf(limitPerChunk)));
        if (!enabled) {
            cancelTasks();
            bypassedSpawns.clear();
            index.clear();
        } else {
            startTasks();
        }
    }

    public synchronized void stop() {
        cancelTasks();
        bypassedSpawns.clear();
        index.clear();
    }

    private synchronized void startTasks() {
        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        if (!enabled || scheduler == null || scheduler.isFolia()) {
            return;
        }
        startBootstrap(scheduler);
        if (maintenanceTask == null || maintenanceTask.isCancelled()) {
            maintenanceTask = scheduler.runGlobalTimer(this::maintenanceTick,
                    MAINTENANCE_PERIOD_TICKS, MAINTENANCE_PERIOD_TICKS);
        }
    }

    private void startBootstrap(SchedulerAdapter scheduler) {
        if (bootstrapTask != null && !bootstrapTask.isCancelled()) {
            return;
        }
        bootstrapCoords.clear();
        Set<ArmorStandChunkIndex.ChunkKey> seen = new HashSet<>();
        for (World world : Bukkit.getWorlds()) {
            if (world == null) {
                continue;
            }
            UUID worldId = world.getUID();
            Location spawn = world.getSpawnLocation();
            int scx = spawn.getBlockX() >> 4;
            int scz = spawn.getBlockZ() >> 4;
            int spawnRadius = Math.max(4, Math.min(12, world.getViewDistance()));
            for (int dx = -spawnRadius; dx <= spawnRadius; dx++) {
                for (int dz = -spawnRadius; dz <= spawnRadius; dz++) {
                    ArmorStandChunkIndex.ChunkKey key =
                            new ArmorStandChunkIndex.ChunkKey(worldId, scx + dx, scz + dz);
                    if (seen.add(key)) {
                        bootstrapCoords.addLast(key);
                    }
                }
            }
        }
        if (bootstrapCoords.isEmpty()) {
            return;
        }
        bootstrapTask = scheduler.runGlobalTimer(this::bootstrapLoadedChunks, 1L, 1L);
    }

    private synchronized void bootstrapLoadedChunks() {
        try {
            int budget = 16;
            while (budget-- > 0 && enabled && !bootstrapCoords.isEmpty()) {
                ArmorStandChunkIndex.ChunkKey key = bootstrapCoords.pollFirst();
                if (key == null || index.isInitialized(key)) {
                    continue;
                }
                World world = Bukkit.getWorld(key.worldId());
                if (world != null && world.isChunkLoaded(key.x(), key.z())) {
                    seedChunk(world.getChunkAt(key.x(), key.z()));
                }
            }
            if (!enabled || bootstrapCoords.isEmpty()) {
                cancelBootstrap();
            }
        } catch (RuntimeException failure) {
            plugin.getLogger().warning("Armor Stand bootstrap slice failed: " + failure.getMessage());
        }
    }

    /**
     * Bounded repair pass: re-reads a few tracked chunks so a missed event, another plugin
     * removing entities, or a failed placement check cannot leave a wrong count until unload.
     */
    private synchronized void maintenanceTick() {
        try {
            pruneBypass(System.nanoTime());
            if (!enabled) {
                return;
            }
            resyncTrackedChunks(RESYNC_BUDGET);
            index.trimToSize(MAX_TRACKED_CHUNKS);
        } catch (RuntimeException failure) {
            plugin.getLogger().warning("Armor Stand maintenance slice failed: " + failure.getMessage());
        }
    }

    private void resyncTrackedChunks(int budget) {
        if (resyncQueue.isEmpty()) {
            resyncQueue.addAll(index.chunkKeys());
        }
        int remaining = Math.max(1, budget);
        while (remaining-- > 0 && !resyncQueue.isEmpty()) {
            ArmorStandChunkIndex.ChunkKey key = resyncQueue.pollFirst();
            if (key == null) {
                continue;
            }
            World world = Bukkit.getWorld(key.worldId());
            if (world == null || !world.isChunkLoaded(key.x(), key.z())) {
                continue;
            }
            Chunk chunk = world.getChunkAt(key.x(), key.z());
            if (!chunk.isEntitiesLoaded()) {
                continue;
            }
            index.syncChunk(key, collectArmorStandIds(chunk));
            resyncedChunks.increment();
        }
    }

    private synchronized void cancelBootstrap() {
        TaskHandle task = bootstrapTask;
        bootstrapTask = null;
        if (task != null && !task.isCancelled()) {
            task.cancel();
        }
        bootstrapCoords.clear();
    }

    private synchronized void cancelTasks() {
        cancelBootstrap();
        TaskHandle task = maintenanceTask;
        maintenanceTask = null;
        if (task != null && !task.isCancelled()) {
            task.cancel();
        }
        resyncQueue.clear();
    }

    private void seedChunk(Chunk chunk) {
        if (chunk == null || !chunk.isEntitiesLoaded()) {
            return;
        }
        ArmorStandChunkIndex.ChunkKey key = keyOf(chunk);
        index.initialize(key, () -> collectArmorStandIds(chunk));
    }

    public boolean isEnabled() {
        return enabled;
    }

    public int getLimitPerChunk() {
        return limitPerChunk;
    }

    public int getTrackedChunkCount() {
        return index.trackedChunkCount();
    }

    public int getTrackedEntityCount() {
        return index.trackedEntityCount();
    }

    public long getBlockedPlacementCount() {
        return blockedPlacements.sum();
    }

    public long getBlockedDispenserCount() {
        return blockedDispenserPlacements.sum();
    }

    public long getBypassedPlacementCount() {
        return bypassedPlacements.sum();
    }

    public long getResyncedChunkCount() {
        return resyncedChunks.sum();
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onArmorStandPlace(EntityPlaceEvent event) {
        if (!enabled || !(event.getEntity() instanceof ArmorStand placedStand)) {
            return;
        }

        Player player = event.getPlayer();
        if (player != null && player.hasPermission("nolag.armorstand.bypass")) {
            rememberBypass(placedStand.getUniqueId());
            return;
        }

        Location location = placedStand.getLocation();
        World world = location.getWorld();
        if (isChunkAtLimit(world, location.getBlockX() >> 4, location.getBlockZ() >> 4)) {
            event.setCancelled(true);
            blockedPlacements.increment();
            if (player != null) {
                player.sendMessage(formattedLimitMessage);
            }
        }
    }

    private void rememberBypass(UUID entityId) {
        if (entityId == null) {
            return;
        }
        long now = System.nanoTime();
        if (bypassedSpawns.size() >= BYPASS_CAPACITY) {
            // Evict the oldest record instead of dropping the new one. Dropping the new record made
            // the bypass fail for a player whose stand then hit the limit.
            UUID oldest = null;
            long oldestStamp = Long.MAX_VALUE;
            for (Map.Entry<UUID, Long> entry : bypassedSpawns.entrySet()) {
                long stamp = entry.getValue();
                if (stamp < oldestStamp) {
                    oldestStamp = stamp;
                    oldest = entry.getKey();
                }
            }
            if (oldest != null) {
                bypassedSpawns.remove(oldest);
            }
        }
        bypassedSpawns.put(entityId, now);
        bypassedPlacements.increment();
    }

    private void pruneBypass(long now) {
        if (bypassedSpawns.isEmpty()) {
            return;
        }
        bypassedSpawns.entrySet().removeIf(entry -> now - entry.getValue() > BYPASS_TTL_NANOS);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onArmorStandPlaceFinal(EntityPlaceEvent event) {
        if (event.isCancelled() && event.getEntity() instanceof ArmorStand stand) {
            bypassedSpawns.remove(stand.getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onArmorStandDispense(BlockDispenseEvent event) {
        if (!enabled || event.getItem().getType() != Material.ARMOR_STAND) {
            return;
        }

        Block sourceBlock = event.getBlock();
        Block targetBlock = sourceBlock.getBlockData() instanceof Directional directional
                ? sourceBlock.getRelative(directional.getFacing())
                : sourceBlock;
        World world = targetBlock.getWorld();
        if (isChunkAtLimit(world, targetBlock.getX() >> 4, targetBlock.getZ() >> 4)) {
            event.setCancelled(true);
            blockedDispenserPlacements.increment();
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onArmorStandSpawn(EntitySpawnEvent event) {
        if (!enabled || event.isCancelled() || !(event.getEntity() instanceof ArmorStand stand)) {
            return;
        }
        Long bypassRecordedAt = bypassedSpawns.remove(stand.getUniqueId());
        if (bypassRecordedAt != null && System.nanoTime() - bypassRecordedAt <= BYPASS_TTL_NANOS) {
            return;
        }

        Location location = event.getLocation();
        World world = location.getWorld();
        if (isChunkAtLimit(world, location.getBlockX() >> 4, location.getBlockZ() >> 4)) {
            event.setCancelled(true);
            blockedPlacements.increment();
        }
    }

    /**
     * @return true when the target chunk already holds the configured number of stands
     */
    private boolean isChunkAtLimit(World world, int chunkX, int chunkZ) {
        if (world == null) {
            return false;
        }
        ArmorStandChunkIndex.ChunkKey key = new ArmorStandChunkIndex.ChunkKey(world.getUID(), chunkX, chunkZ);
        int count;
        if (folia) {
            // On Folia the target chunk may belong to another region; reading it here would trip
            // the thread check. The event-driven index is authoritative.
            count = index.count(key);
        } else if (world.isChunkLoaded(chunkX, chunkZ) && !index.isInitialized(key)) {
            Chunk chunk = world.getChunkAt(chunkX, chunkZ);
            count = index.syncChunk(key, collectArmorStandIds(chunk));
        } else {
            count = index.count(key);
        }
        return shouldCancelPlacement(count, limitPerChunk);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(ChunkLoadEvent event) {
        if (enabled && event.getChunk().isEntitiesLoaded()) {
            seedChunk(event.getChunk());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntitiesLoad(EntitiesLoadEvent event) {
        if (enabled) {
            seedChunk(event.getChunk());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityAdded(EntityAddToWorldEvent event) {
        if (!enabled || !(event.getEntity() instanceof ArmorStand stand)
                || !stand.isValid() || stand.isDead()) {
            return;
        }
        bypassedSpawns.remove(stand.getUniqueId());
        registerAtLocation(stand, stand.getLocation(), event.getWorld());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityRemoved(EntityRemoveFromWorldEvent event) {
        if (event.getEntity() instanceof ArmorStand stand) {
            bypassedSpawns.remove(stand.getUniqueId());
            index.unregister(stand.getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityTeleport(EntityTeleportEvent event) {
        if (!enabled || !(event.getEntity() instanceof ArmorStand stand)) {
            return;
        }
        Location to = event.getTo();
        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        if (scheduler == null || !scheduler.isFolia()) {
            registerAtLocation(stand, to, to == null ? null : to.getWorld());
            return;
        }
        if (!scheduler.isFoliaSchedulerReady()) {
            warnFallbackOnce();
            registerAtLocation(stand, to, to == null ? null : to.getWorld());
            return;
        }
        TaskHandle handle = scheduler.runEntity(stand,
                () -> registerAtLocation(stand, stand.getLocation(), stand.getWorld()));
        if (handle == null || handle.isCancelled()) {
            warnFallbackOnce();
            registerAtLocation(stand, to, to == null ? null : to.getWorld());
        }
    }

    private void warnFallbackOnce() {
        if (fallbackWarned) {
            return;
        }
        fallbackWarned = true;
        plugin.getLogger().warning("Folia entity scheduler is unavailable; Armor Stand teleport"
                + " tracking falls back to the event location.");
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent event) {
        index.unloadChunk(keyOf(event.getChunk()));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldUnload(WorldUnloadEvent event) {
        index.unloadWorld(event.getWorld().getUID());
    }

    private void registerAtLocation(ArmorStand stand, Location location, World world) {
        if (!enabled || stand == null || location == null || world == null
                || !stand.isValid() || stand.isDead()) {
            return;
        }
        int chunkX = location.getBlockX() >> 4;
        int chunkZ = location.getBlockZ() >> 4;
        if (!world.isChunkLoaded(chunkX, chunkZ)) {
            // The new chunk is not available: drop the old record so the previous chunk does not
            // keep counting a stand that left it.
            index.unregister(stand.getUniqueId());
            return;
        }
        index.register(stand.getUniqueId(), new ArmorStandChunkIndex.ChunkKey(world.getUID(), chunkX, chunkZ));
    }

    private Collection<UUID> collectArmorStandIds(Chunk chunk) {
        if (chunk == null || !chunk.isEntitiesLoaded()) {
            return List.of();
        }
        List<UUID> ids = null;
        for (Entity entity : chunk.getEntities()) {
            if (entity instanceof ArmorStand && entity.isValid() && !entity.isDead()) {
                if (ids == null) {
                    ids = new ArrayList<>(4);
                }
                ids.add(entity.getUniqueId());
            }
        }
        return ids == null ? List.of() : ids;
    }

    private static ArmorStandChunkIndex.ChunkKey keyOf(Chunk chunk) {
        return new ArmorStandChunkIndex.ChunkKey(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ());
    }

    /**
     * Drops stale bypass records, compacts empty chunk counters, and (on the primary thread only)
     * re-syncs a few loaded chunks. RamFixer can call this from an async task, so chunk access is
     * guarded.
     */
    public int trimCaches() {
        pruneBypass(System.nanoTime());
        int removed = index.trimToSize(MAX_TRACKED_CHUNKS);
        if (enabled && !Bukkit.isPrimaryThread()) {
            return removed;
        }
        if (enabled && !folia) {
            resyncTrackedChunks(RESYNC_BUDGET);
        }
        return removed;
    }

    static boolean shouldCancelPlacement(int existingCount, int limit) {
        return limit > 0 && existingCount >= limit;
    }
}
