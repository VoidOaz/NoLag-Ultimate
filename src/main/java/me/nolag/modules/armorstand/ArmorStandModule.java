package me.nolag.modules.armorstand;

import me.nolag.NoLag;
import me.nolag.config.FeatureFlags;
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
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityPlaceEvent;
import org.bukkit.event.entity.EntitySpawnEvent;
import org.bukkit.event.entity.EntityTeleportEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.WorldUnloadEvent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

public final class ArmorStandModule implements Listener {

    private static final long BYPASS_TTL_NANOS = TimeUnit.SECONDS.toNanos(3L);
    private static final int BYPASS_CAPACITY = 2_048;
    private static final long MESSAGE_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(3L);
    private static final int MESSAGE_COOLDOWN_CAPACITY = 2_048;
    private static final int MAX_TRACKED_CHUNKS = 20_000;
    private static final int MAX_DIRTY_RESYNC = 1_024;
    private static final int BOOTSTRAP_CHUNK_BUDGET = 16;
    private static final int BOOTSTRAP_DISCOVER_PER_SLICE = 256;
    private static final int BOOTSTRAP_ENTITY_BUDGET = 512;
    private static final long BOOTSTRAP_BUDGET_NANOS = 300_000L;
    private static final long RESYNC_BUDGET_NANOS = 1_000_000L;
    private static final long BACKGROUND_RESYNC_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(30L);
    private static final int DIRTY_RESYNC_CHUNKS_PER_SLICE = 64;
    private static final int BACKGROUND_RESYNC_CHUNKS_PER_SLICE = 16;
    private static final int FOLIA_RESYNC_CHUNKS_PER_SLICE = 16;
    private static final long MAINTENANCE_PERIOD_TICKS = 20L;
    private static final long FOLIA_TELEPORT_SYNC_DELAY_TICKS = 1L;

    private final NoLag plugin;
    private final ArmorStandChunkIndex index = new ArmorStandChunkIndex();
    private final Object bypassLock = new Object();
    private final Map<UUID, Long> bypassedSpawns = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<UUID, Long> eldest) {
            return size() > BYPASS_CAPACITY;
        }
    };
    private final Object messageCooldownLock = new Object();
    private final Map<UUID, Long> lastMessageNanos = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<UUID, Long> eldest) {
            return size() > MESSAGE_COOLDOWN_CAPACITY;
        }
    };

    private final LongAdder blockedPlacements = new LongAdder();
    private final LongAdder blockedSpawns = new LongAdder();
    private final LongAdder blockedDispenserPlacements = new LongAdder();
    private final LongAdder bypassedPlacements = new LongAdder();
    private final LongAdder resyncedChunks = new LongAdder();

    private final Object taskLock = new Object();
    private final Object queueLock = new Object();
    private final Deque<ArmorStandChunkIndex.ChunkKey> bootstrapCoords = new ArrayDeque<>();
    private final Deque<ArmorStandChunkIndex.ChunkKey> resyncQueue = new ArrayDeque<>();
    private final Deque<ArmorStandChunkIndex.ChunkKey> dirtyResyncQueue = new ArrayDeque<>();
    private final Set<ArmorStandChunkIndex.ChunkKey> dirtyResyncSet = new HashSet<>();
    private final AtomicBoolean fallbackWarned = new AtomicBoolean();
    private final AtomicBoolean resyncRunning = new AtomicBoolean();

    private volatile Settings settings;
    private volatile boolean folia;
    private volatile boolean stopped = true;
    private long lastBackgroundResyncNanos;
    private final Deque<UUID> bootstrapWorldQueue = new ArrayDeque<>();
    private UUID bootstrapWorldId;
    private Chunk[] bootstrapWorldChunks;
    private int bootstrapWorldChunkCursor;
    private int bootstrapQueuedCount;
    private TaskHandle bootstrapTask;
    private TaskHandle maintenanceTask;

    public ArmorStandModule(NoLag plugin) {
        this.plugin = plugin;
        reload();
    }

    public Listener createPaperListenerIfSupported() {
        if (isClassPresent("com.destroystokyo.paper.event.entity.EntityAddToWorldEvent")
                && isClassPresent("com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent")
                && isClassPresent("org.bukkit.event.world.EntitiesLoadEvent")) {
            return new PaperArmorStandListener(this);
        }
        return null;
    }

    private boolean isClassPresent(String className) {
        try {
            Class.forName(className, false, plugin.getClass().getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError ignored) {
            return false;
        }
    }

    public void reload() {
        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        if (Bukkit.getServer() != null && scheduler != null) {
            boolean onGlobalThread = scheduler.isFolia()
                    ? scheduler.isGlobalThread()
                    : Bukkit.isPrimaryThread();
            if (!onGlobalThread) {
                scheduler.runGlobal(this::applyReloadedSettings);
                return;
            }
        }
        applyReloadedSettings();
    }

    private synchronized void applyReloadedSettings() {
        Settings next = Settings.load(plugin.getConfig());
        this.settings = next;
        this.folia = PlatformDetector.isFolia(plugin.getSchedulerAdapter());

        if (!next.effectiveEnabled()) {
            this.stopped = true;
            cancelTasks();
            clearState();
            return;
        }

        this.stopped = false;
        startTasks();
    }

    public synchronized void stop() {
        this.stopped = true;
        cancelTasks();
        clearState();
    }

    private void clearState() {
        synchronized (bypassLock) {
            bypassedSpawns.clear();
        }
        synchronized (messageCooldownLock) {
            lastMessageNanos.clear();
        }
        synchronized (queueLock) {
            clearBootstrapDiscoveryLocked();
            resyncQueue.clear();
            dirtyResyncQueue.clear();
            dirtyResyncSet.clear();
            lastBackgroundResyncNanos = 0L;
        }
        index.clear();
    }

    private void startTasks() {
        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        if (stopped || !isEnabled() || scheduler == null) {
            return;
        }
        startBootstrap(scheduler);
        synchronized (taskLock) {
            if (maintenanceTask == null || maintenanceTask.isCancelled()) {
                maintenanceTask = scheduler.runGlobalTimer(this::maintenanceTick,
                        MAINTENANCE_PERIOD_TICKS, MAINTENANCE_PERIOD_TICKS);
            }
        }
    }

    private void startBootstrap(SchedulerAdapter scheduler) {
        synchronized (taskLock) {
            if (bootstrapTask != null && !bootstrapTask.isCancelled()) {
                return;
            }
        }
        if (folia) {
            synchronized (queueLock) {
                clearBootstrapDiscoveryLocked();
                resyncQueue.clear();
                dirtyResyncQueue.clear();
                dirtyResyncSet.clear();
            }
            return;
        }
        List<UUID> worldIds = new ArrayList<>();
        for (World world : Bukkit.getWorlds()) {
            worldIds.add(world.getUID());
        }
        synchronized (queueLock) {
            clearBootstrapDiscoveryLocked();
            resyncQueue.clear();
            dirtyResyncQueue.clear();
            dirtyResyncSet.clear();
            bootstrapWorldQueue.addAll(worldIds);
        }
        if (worldIds.isEmpty()) {
            return;
        }
        synchronized (taskLock) {
            if (!stopped && isEnabled() && (bootstrapTask == null || bootstrapTask.isCancelled())) {
                bootstrapTask = scheduler.runGlobalTimer(this::bootstrapLoadedChunks, 1L, 1L);
            }
        }
    }

    private void bootstrapLoadedChunks() {
        if (stopped || !isEnabled() || folia) {
            cancelBootstrap();
            return;
        }
        try {
            long deadline = System.nanoTime() + BOOTSTRAP_BUDGET_NANOS;
            discoverBootstrapChunkSlice(deadline);
            int chunkBudget = BOOTSTRAP_CHUNK_BUDGET;
            int entityBudget = BOOTSTRAP_ENTITY_BUDGET;
            while (chunkBudget-- > 0 && entityBudget > 0 && System.nanoTime() < deadline
                    && !stopped && isEnabled()) {
                ArmorStandChunkIndex.ChunkKey key = pollBootstrapKey();
                if (key == null) {
                    break;
                }
                if (index.isInitialized(key)) {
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
                Entity[] entities = chunk.getEntities();
                entityBudget -= entities.length;
                index.initialize(key, () -> collectArmorStandIds(entities));
            }
            if (stopped || !isEnabled() || isBootstrapEmpty()) {
                cancelBootstrap();
            }
        } catch (RuntimeException failure) {
            plugin.getLogger().warning("Armor Stand bootstrap slice failed: " + failure.getMessage());
        }
    }

    private void discoverBootstrapChunkSlice(long deadline) {
        int maxSeed = MAX_TRACKED_CHUNKS / 2;
        int inspected = 0;
        while (inspected < BOOTSTRAP_DISCOVER_PER_SLICE && System.nanoTime() < deadline
                && !stopped && isEnabled()) {
            UUID currentWorldId;
            Chunk[] chunks;
            int cursor;
            synchronized (queueLock) {
                if (bootstrapQueuedCount >= maxSeed) {
                    bootstrapWorldQueue.clear();
                    bootstrapWorldId = null;
                    bootstrapWorldChunks = null;
                    bootstrapWorldChunkCursor = 0;
                    return;
                }
                if (bootstrapWorldChunks == null || bootstrapWorldChunkCursor >= bootstrapWorldChunks.length) {
                    bootstrapWorldChunks = null;
                    bootstrapWorldChunkCursor = 0;
                    bootstrapWorldId = bootstrapWorldQueue.pollFirst();
                    if (bootstrapWorldId == null) {
                        return;
                    }
                }
                currentWorldId = bootstrapWorldId;
                chunks = bootstrapWorldChunks;
                cursor = bootstrapWorldChunkCursor;
            }
            if (chunks == null) {
                World world = Bukkit.getWorld(currentWorldId);
                if (world == null) {
                    synchronized (queueLock) {
                        if (currentWorldId.equals(bootstrapWorldId)) {
                            bootstrapWorldId = null;
                        }
                    }
                    continue;
                }
                Chunk[] loadedChunks = world.getLoadedChunks();
                synchronized (queueLock) {
                    if (!currentWorldId.equals(bootstrapWorldId)) {
                        continue;
                    }
                    bootstrapWorldChunks = loadedChunks;
                    bootstrapWorldChunkCursor = 0;
                    chunks = loadedChunks;
                    cursor = 0;
                }
            }
            if (chunks.length == 0) {
                synchronized (queueLock) {
                    if (currentWorldId.equals(bootstrapWorldId) && bootstrapWorldChunks == chunks) {
                        bootstrapWorldId = null;
                        bootstrapWorldChunks = null;
                        bootstrapWorldChunkCursor = 0;
                    }
                }
                continue;
            }
            Chunk chunk = chunks[cursor];
            chunks[cursor] = null;
            cursor++;
            inspected++;
            boolean addKey = false;
            ArmorStandChunkIndex.ChunkKey key = null;
            if (chunk != null) {
                key = new ArmorStandChunkIndex.ChunkKey(currentWorldId, chunk.getX(), chunk.getZ());
                addKey = !index.isInitialized(key);
            }
            synchronized (queueLock) {
                if (!currentWorldId.equals(bootstrapWorldId) || bootstrapWorldChunks != chunks) {
                    continue;
                }
                bootstrapWorldChunkCursor = cursor;
                if (addKey && key != null && bootstrapQueuedCount < maxSeed) {
                    bootstrapCoords.addLast(key);
                    bootstrapQueuedCount++;
                }
                if (cursor >= chunks.length) {
                    bootstrapWorldId = null;
                    bootstrapWorldChunks = null;
                    bootstrapWorldChunkCursor = 0;
                }
            }
        }
    }

    private void clearBootstrapDiscoveryLocked() {
        bootstrapCoords.clear();
        bootstrapWorldQueue.clear();
        bootstrapWorldId = null;
        bootstrapWorldChunks = null;
        bootstrapWorldChunkCursor = 0;
        bootstrapQueuedCount = 0;
    }

    private ArmorStandChunkIndex.ChunkKey pollBootstrapKey() {
        synchronized (queueLock) {
            return bootstrapCoords.pollFirst();
        }
    }

    private boolean isBootstrapEmpty() {
        synchronized (queueLock) {
            return bootstrapCoords.isEmpty()
                    && bootstrapWorldQueue.isEmpty()
                    && bootstrapWorldChunks == null;
        }
    }

    private void maintenanceTick() {
        if (stopped) {
            return;
        }
        try {
            long now = System.nanoTime();
            pruneBypass(now);
            pruneMessageCooldowns(now);
            if (!isEnabled()) {
                return;
            }
            resyncTrackedChunks(RESYNC_BUDGET_NANOS);
            index.trimToSize(MAX_TRACKED_CHUNKS, folia ? null : this::isChunkLoadedSafe);
        } catch (RuntimeException failure) {
            plugin.getLogger().warning("Armor Stand maintenance slice failed: " + failure.getMessage());
        }
    }

    private void resyncTrackedChunks(long budgetNanos) {
        if (stopped || !isEnabled() || !resyncRunning.compareAndSet(false, true)) {
            return;
        }
        try {
            if (plugin.getWorldModule() != null && plugin.getWorldModule().shouldPauseBackgroundWork()) {
                return;
            }
            double tps = 20.0D;
            double mspt = 0.0D;
            var monitor = plugin.getTPSMonitor();
            if (monitor != null) {
                tps = monitor.getTPS();
                mspt = monitor.getMSPT();
            }
            boolean allowBackground = isBackgroundResyncHealthy(tps, mspt);
            long nowNanos = System.nanoTime();
            synchronized (queueLock) {
                if (shouldStartBackgroundResync(
                        dirtyResyncQueue.isEmpty(),
                        resyncQueue.isEmpty(),
                        nowNanos,
                        lastBackgroundResyncNanos,
                        BACKGROUND_RESYNC_COOLDOWN_NANOS,
                        tps,
                        mspt) && index.trackedEntityCount() > 0) {
                    resyncQueue.addAll(index.nonEmptyChunkKeys());
                    lastBackgroundResyncNanos = nowNanos;
                }
            }
            SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
            if (folia && scheduler != null) {
                int remaining = FOLIA_RESYNC_CHUNKS_PER_SLICE;
                while (remaining-- > 0 && !stopped && isEnabled()) {
                    ArmorStandChunkIndex.ChunkKey key = pollNextResyncKey(allowBackground);
                    if (key == null) {
                        break;
                    }
                    World world = Bukkit.getWorld(key.worldId());
                    if (world == null) {
                        index.unloadChunk(key);
                        continue;
                    }
                    Location center = chunkCenterLocation(world, key);
                    scheduler.runRegion(center, () -> resyncChunkIfLoaded(key));
                }
                return;
            }
            long deadline = System.nanoTime() + Math.max(100_000L, budgetNanos);
            int dirtyRemaining = DIRTY_RESYNC_CHUNKS_PER_SLICE;
            int backgroundRemaining = allowBackground ? BACKGROUND_RESYNC_CHUNKS_PER_SLICE : 0;
            while (System.nanoTime() < deadline && !stopped && isEnabled()) {
                ArmorStandChunkIndex.ChunkKey key = null;
                boolean isDirty = false;
                if (dirtyRemaining > 0) {
                    key = pollDirtyResyncKey();
                    if (key != null) {
                        isDirty = true;
                        dirtyRemaining--;
                    }
                }
                if (key == null && backgroundRemaining > 0) {
                    key = pollBackgroundResyncKey();
                    if (key != null) {
                        backgroundRemaining--;
                    }
                }
                if (key == null) {
                    break;
                }
                resyncChunkIfLoaded(key);
                if (!isDirty && backgroundRemaining <= 0 && dirtyRemaining <= 0) {
                    break;
                }
            }
        } finally {
            resyncRunning.set(false);
        }
    }

    static boolean isBackgroundResyncHealthy(double tps, double mspt) {
        return (!Double.isFinite(tps) || tps >= 17.5D)
                && (!Double.isFinite(mspt) || mspt < 45.0D);
    }

    static boolean shouldStartBackgroundResync(boolean dirtyEmpty, boolean resyncEmpty,
                                                 long nowNanos, long lastStartedNanos,
                                                 long cooldownNanos, double tps, double mspt) {
        if (!dirtyEmpty || !resyncEmpty || !isBackgroundResyncHealthy(tps, mspt)) {
            return false;
        }
        return lastStartedNanos == 0L
                || nowNanos < lastStartedNanos
                || nowNanos - lastStartedNanos >= cooldownNanos;
    }

    private ArmorStandChunkIndex.ChunkKey pollNextResyncKey(boolean allowBackground) {
        synchronized (queueLock) {
            ArmorStandChunkIndex.ChunkKey dirty = dirtyResyncQueue.pollFirst();
            if (dirty != null) {
                dirtyResyncSet.remove(dirty);
                return dirty;
            }
            return allowBackground ? resyncQueue.pollFirst() : null;
        }
    }

    private ArmorStandChunkIndex.ChunkKey pollDirtyResyncKey() {
        synchronized (queueLock) {
            ArmorStandChunkIndex.ChunkKey dirty = dirtyResyncQueue.pollFirst();
            if (dirty != null) {
                dirtyResyncSet.remove(dirty);
            }
            return dirty;
        }
    }

    private ArmorStandChunkIndex.ChunkKey pollBackgroundResyncKey() {
        synchronized (queueLock) {
            return resyncQueue.pollFirst();
        }
    }

    private void markChunkDirty(UUID worldId, int chunkX, int chunkZ) {
        if (worldId == null || stopped) {
            return;
        }
        ArmorStandChunkIndex.ChunkKey key = new ArmorStandChunkIndex.ChunkKey(worldId, chunkX, chunkZ);
        synchronized (queueLock) {
            if (dirtyResyncQueue.size() >= MAX_DIRTY_RESYNC || !dirtyResyncSet.add(key)) {
                return;
            }
            dirtyResyncQueue.addLast(key);
        }
    }

    private void resyncChunkIfLoaded(ArmorStandChunkIndex.ChunkKey key) {
        if (stopped || !isEnabled()) {
            return;
        }
        World world = Bukkit.getWorld(key.worldId());
        if (world == null || !world.isChunkLoaded(key.x(), key.z())) {
            index.unloadChunk(key);
            return;
        }
        Chunk chunk = world.getChunkAt(key.x(), key.z());
        if (!chunk.isEntitiesLoaded()) {
            return;
        }
        index.syncChunk(key, collectArmorStandIds(chunk));
        resyncedChunks.increment();
    }

    private void cancelBootstrap() {
        TaskHandle task;
        synchronized (taskLock) {
            task = bootstrapTask;
            bootstrapTask = null;
        }
        if (task != null && !task.isCancelled()) {
            task.cancel();
        }
        synchronized (queueLock) {
            clearBootstrapDiscoveryLocked();
        }
    }

    private void cancelTasks() {
        cancelBootstrap();
        TaskHandle task;
        synchronized (taskLock) {
            task = maintenanceTask;
            maintenanceTask = null;
        }
        if (task != null && !task.isCancelled()) {
            task.cancel();
        }
        synchronized (queueLock) {
            resyncQueue.clear();
            dirtyResyncQueue.clear();
            dirtyResyncSet.clear();
        }
    }

    private void seedChunk(Chunk chunk) {
        if (stopped || !isEnabled() || !chunk.isEntitiesLoaded()) {
            return;
        }
        ArmorStandChunkIndex.ChunkKey key = keyOf(chunk);
        index.initialize(key, () -> collectArmorStandIds(chunk));
    }

    public boolean isEnabled() {
        Settings current = settings;
        return !stopped && current != null && current.effectiveEnabled();
    }

    public int getLimitPerChunk() {
        Settings current = settings;
        return current == null ? 0 : current.limitPerChunk();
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

    public long getBlockedSpawnCount() {
        return blockedSpawns.sum();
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

    public void resetStatistics() {
        blockedPlacements.reset();
        blockedSpawns.reset();
        blockedDispenserPlacements.reset();
        bypassedPlacements.reset();
        resyncedChunks.reset();
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onArmorStandPlace(EntityPlaceEvent event) {
        if (stopped || !isEnabled() || !(event.getEntity() instanceof ArmorStand placedStand)) {
            return;
        }

        Player player = event.getPlayer();
        if (player != null && player.hasPermission("nolag.armorstand.bypass")) {
            rememberBypass(placedStand.getUniqueId());
            return;
        }

        Location location = placedStand.getLocation();
        World world = location.getWorld();
        int chunkX = location.getBlockX() >> 4;
        int chunkZ = location.getBlockZ() >> 4;
        if (isChunkAtLimit(world, chunkX, chunkZ)) {
            event.setCancelled(true);
            blockedPlacements.increment();
            if (world != null) {
                markChunkDirty(world.getUID(), chunkX, chunkZ);
            }
            if (player != null && canNotifyPlayer(player.getUniqueId(), System.nanoTime())) {
                Settings current = settings;
                if (current != null) {
                    player.sendMessage(current.formattedLimitMessage());
                }
            }
        }
    }

    private void rememberBypass(UUID entityId) {
        long now = System.nanoTime();
        synchronized (bypassLock) {
            recordExpiringTimestamp(bypassedSpawns, entityId, now);
        }
        bypassedPlacements.increment();
    }

    private void removeBypass(UUID entityId) {
        if (entityId == null) {
            return;
        }
        synchronized (bypassLock) {
            bypassedSpawns.remove(entityId);
        }
    }

    private boolean consumeBypass(UUID entityId, long nowNanos) {
        if (entityId == null) {
            return false;
        }
        Long recorded;
        synchronized (bypassLock) {
            recorded = bypassedSpawns.remove(entityId);
        }
        return recorded != null && nowNanos - recorded <= BYPASS_TTL_NANOS;
    }

    private void pruneBypass(long now) {
        synchronized (bypassLock) {
            pruneExpiredEntries(bypassedSpawns, now, BYPASS_TTL_NANOS);
        }
    }

    private boolean canNotifyPlayer(UUID playerId, long nowNanos) {
        if (playerId == null) {
            return false;
        }
        synchronized (messageCooldownLock) {
            Long lastSent = lastMessageNanos.get(playerId);
            if (lastSent != null && nowNanos - lastSent < MESSAGE_COOLDOWN_NANOS) {
                return false;
            }
            recordExpiringTimestamp(lastMessageNanos, playerId, nowNanos);
            return true;
        }
    }

    private void pruneMessageCooldowns(long now) {
        synchronized (messageCooldownLock) {
            pruneExpiredEntries(lastMessageNanos, now, MESSAGE_COOLDOWN_NANOS);
        }
    }

    static void recordExpiringTimestamp(Map<UUID, Long> map, UUID key, long nowNanos) {
        if (map == null || key == null) {
            return;
        }
        map.remove(key);
        map.put(key, nowNanos);
    }

    static void pruneExpiredEntries(Map<UUID, Long> map, long nowNanos, long ttlNanos) {
        if (map == null || map.isEmpty()) {
            return;
        }
        map.entrySet().removeIf(entry -> entry.getValue() == null || nowNanos - entry.getValue() > ttlNanos);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onArmorStandPlaceFinal(EntityPlaceEvent event) {
        if (event.isCancelled() && event.getEntity() instanceof ArmorStand stand) {
            removeBypass(stand.getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onArmorStandDispense(BlockDispenseEvent event) {
        if (stopped || !isEnabled() || event.getItem().getType() != Material.ARMOR_STAND) {
            return;
        }

        Block sourceBlock = event.getBlock();
        if (sourceBlock.getType() != Material.DISPENSER) {
            return;
        }
        Block targetBlock = sourceBlock.getBlockData() instanceof Directional directional
                ? sourceBlock.getRelative(directional.getFacing())
                : sourceBlock;
        World world = targetBlock.getWorld();
        int chunkX = targetBlock.getX() >> 4;
        int chunkZ = targetBlock.getZ() >> 4;
        if (isChunkAtLimit(world, chunkX, chunkZ)) {
            event.setCancelled(true);
            blockedDispenserPlacements.increment();
            if (world != null) {
                markChunkDirty(world.getUID(), chunkX, chunkZ);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onArmorStandSpawn(EntitySpawnEvent event) {
        if (stopped || !isEnabled() || !(event.getEntity() instanceof ArmorStand stand)) {
            return;
        }
        long now = System.nanoTime();
        if (consumeBypass(stand.getUniqueId(), now)) {
            return;
        }

        Location location = event.getLocation();
        World world = location.getWorld();
        int chunkX = location.getBlockX() >> 4;
        int chunkZ = location.getBlockZ() >> 4;
        if (isChunkAtLimit(world, chunkX, chunkZ)) {
            event.setCancelled(true);
            blockedSpawns.increment();
            if (world != null) {
                markChunkDirty(world.getUID(), chunkX, chunkZ);
            }
        }
    }

    private boolean isChunkAtLimit(World world, int chunkX, int chunkZ) {
        if (world == null) {
            return false;
        }
        Settings current = settings;
        int limit = current == null ? 0 : current.limitPerChunk();
        if (limit <= 0) {
            return false;
        }
        ArmorStandChunkIndex.ChunkKey key = new ArmorStandChunkIndex.ChunkKey(world.getUID(), chunkX, chunkZ);
        if (!index.isInitialized(key) && world.isChunkLoaded(chunkX, chunkZ)) {
            markChunkDirty(world.getUID(), chunkX, chunkZ);
        }
        return shouldCancelPlacement(index.count(key), limit);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(ChunkLoadEvent event) {
        if (!stopped && isEnabled() && event.getChunk().isEntitiesLoaded()) {
            seedChunk(event.getChunk());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityDeath(EntityDeathEvent event) {
        if (stopped) {
            return;
        }
        handleEntityRemoved(event.getEntity());
    }

    void handleEntitiesLoad(Chunk chunk) {
        if (!stopped && isEnabled() && chunk != null) {
            seedChunk(chunk);
        }
    }

    void handleEntityAdded(Entity entity, World world) {
        if (stopped || !isEnabled() || !(entity instanceof ArmorStand stand)
                || !stand.isValid() || stand.isDead()) {
            return;
        }
        removeBypass(stand.getUniqueId());
        registerAtLocation(stand, stand.getLocation(), world);
    }

    void handleEntityRemoved(Entity entity) {
        if (entity instanceof ArmorStand stand) {
            removeBypass(stand.getUniqueId());
            if (!index.unregister(stand.getUniqueId()) && isEnabled()) {
                Location loc = stand.getLocation();
                World world = loc.getWorld();
                if (world != null) {
                    int chunkX = loc.getBlockX() >> 4;
                    int chunkZ = loc.getBlockZ() >> 4;
                    if (world.isChunkLoaded(chunkX, chunkZ)) {
                        markChunkDirty(world.getUID(), chunkX, chunkZ);
                    }
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityTeleport(EntityTeleportEvent event) {
        if (stopped || !isEnabled() || !(event.getEntity() instanceof ArmorStand stand)) {
            return;
        }
        Location from = event.getFrom();
        Location to = event.getTo();
        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        if (scheduler == null || !scheduler.isFolia()) {
            registerAtLocation(stand, to, to == null ? null : to.getWorld());
            return;
        }
        if (shouldUnregisterBeforeDelayedTeleport(from, to)) {
            index.unregister(stand.getUniqueId());
        }
        if (!scheduler.isFoliaSchedulerReady()) {
            warnFallbackOnce();
            index.unregister(stand.getUniqueId());
            return;
        }
        TaskHandle handle = scheduler.runEntityLater(stand,
                () -> {
                    if (!stopped && isEnabled()) {
                        registerAtLocation(stand, stand.getLocation(), stand.getWorld());
                    }
                },
                () -> index.unregister(stand.getUniqueId()),
                FOLIA_TELEPORT_SYNC_DELAY_TICKS);
        if (handle == null || handle.isCancelled()) {
            warnFallbackOnce();
            handleFoliaTeleportFallback(stand, to, scheduler);
        }
    }

    private void handleFoliaTeleportFallback(ArmorStand stand, Location to, SchedulerAdapter scheduler) {
        if (to == null || to.getWorld() == null) {
            index.unregister(stand.getUniqueId());
            return;
        }
        UUID standId = stand.getUniqueId();
        UUID worldId = to.getWorld().getUID();
        int blockX = to.getBlockX();
        int blockZ = to.getBlockZ();
        TaskHandle regionHandle = scheduler.runRegionLater(to, () -> {
            if (stopped || !isEnabled()) {
                return;
            }
            World world = Bukkit.getWorld(worldId);
            if (world == null) {
                index.unregister(standId);
                return;
            }
            int chunkX = blockX >> 4;
            int chunkZ = blockZ >> 4;
            if (world.isChunkLoaded(chunkX, chunkZ)) {
                index.register(standId, new ArmorStandChunkIndex.ChunkKey(worldId, chunkX, chunkZ));
            } else {
                index.unregister(standId);
            }
        }, FOLIA_TELEPORT_SYNC_DELAY_TICKS);
        if (regionHandle == null || regionHandle.isCancelled()) {
            index.unregister(standId);
        }
    }

    private static boolean shouldUnregisterBeforeDelayedTeleport(Location from, Location to) {
        if (to == null || to.getWorld() == null) {
            return true;
        }
        if (from == null || from.getWorld() == null) {
            return false;
        }
        return isDifferentChunk(
                from.getWorld().getUID(), from.getBlockX(), from.getBlockZ(),
                to.getWorld().getUID(), to.getBlockX(), to.getBlockZ());
    }

    static boolean isDifferentChunk(UUID fromWorldId, int fromBlockX, int fromBlockZ,
                                    UUID toWorldId, int toBlockX, int toBlockZ) {
        if (fromWorldId == null || toWorldId == null || !fromWorldId.equals(toWorldId)) {
            return true;
        }
        return (fromBlockX >> 4) != (toBlockX >> 4) || (fromBlockZ >> 4) != (toBlockZ >> 4);
    }

    static long foliaTeleportSyncDelayTicks() {
        return FOLIA_TELEPORT_SYNC_DELAY_TICKS;
    }

    private void warnFallbackOnce() {
        if (fallbackWarned.compareAndSet(false, true)) {
            plugin.getLogger().warning("Folia entity scheduler is unavailable; Armor Stand teleport"
                    + " tracking falls back to delayed destination region scheduling.");
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChunkUnload(ChunkUnloadEvent event) {
        ArmorStandChunkIndex.ChunkKey key = keyOf(event.getChunk());
        index.unloadChunk(key);
        synchronized (queueLock) {
            if (dirtyResyncSet.remove(key)) {
                dirtyResyncQueue.remove(key);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        UUID worldId = event.getWorld().getUID();
        index.unloadWorld(worldId);
        synchronized (queueLock) {
            bootstrapCoords.removeIf(key -> worldId.equals(key.worldId()));
            bootstrapWorldQueue.removeIf(worldId::equals);
            if (worldId.equals(bootstrapWorldId)) {
                bootstrapWorldId = null;
                bootstrapWorldChunks = null;
                bootstrapWorldChunkCursor = 0;
            }
            resyncQueue.removeIf(key -> worldId.equals(key.worldId()));
            if (dirtyResyncQueue.removeIf(key -> worldId.equals(key.worldId()))) {
                dirtyResyncSet.removeIf(key -> worldId.equals(key.worldId()));
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        synchronized (messageCooldownLock) {
            lastMessageNanos.remove(playerId);
        }
    }

    private void registerAtLocation(ArmorStand stand, Location location, World world) {
        if (stopped || !isEnabled() || location == null || world == null
                || !stand.isValid() || stand.isDead()) {
            return;
        }
        int chunkX = location.getBlockX() >> 4;
        int chunkZ = location.getBlockZ() >> 4;
        if (!world.isChunkLoaded(chunkX, chunkZ)) {
            index.unregister(stand.getUniqueId());
            return;
        }
        index.register(stand.getUniqueId(), new ArmorStandChunkIndex.ChunkKey(world.getUID(), chunkX, chunkZ));
    }

    private Collection<UUID> collectArmorStandIds(Chunk chunk) {
        if (!chunk.isEntitiesLoaded()) {
            return List.of();
        }
        return collectArmorStandIds(chunk.getEntities());
    }

    private Collection<UUID> collectArmorStandIds(Entity[] entities) {
        List<UUID> ids = null;
        for (Entity entity : entities) {
            if (entity instanceof ArmorStand && entity.isValid() && !entity.isDead()) {
                if (ids == null) {
                    ids = new ArrayList<>(4);
                }
                ids.add(entity.getUniqueId());
            }
        }
        return ids == null ? List.of() : ids;
    }

    private static Location chunkCenterLocation(World world, ArmorStandChunkIndex.ChunkKey key) {
        return new Location(world, (key.x() << 4) + 8.0D, world.getMinHeight(), (key.z() << 4) + 8.0D);
    }

    private static ArmorStandChunkIndex.ChunkKey keyOf(Chunk chunk) {
        return new ArmorStandChunkIndex.ChunkKey(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ());
    }

    private boolean isChunkLoadedSafe(ArmorStandChunkIndex.ChunkKey key) {
        if (key == null) {
            return false;
        }
        World world = Bukkit.getWorld(key.worldId());
        if (world == null) {
            return false;
        }
        try {
            return world.isChunkLoaded(key.x(), key.z());
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private boolean canResyncOnCurrentThread() {
        return folia || Bukkit.isPrimaryThread();
    }

    public int trimCaches() {
        if (stopped) {
            return 0;
        }
        long now = System.nanoTime();
        pruneBypass(now);
        pruneMessageCooldowns(now);
        int removed = index.trimToSize(MAX_TRACKED_CHUNKS, folia ? null : this::isChunkLoadedSafe);
        if (!folia && isEnabled() && canResyncOnCurrentThread()) {
            resyncTrackedChunks(RESYNC_BUDGET_NANOS);
        }
        return removed;
    }

    static boolean shouldCancelPlacement(int existingCount, int limit) {
        return limit > 0 && existingCount >= limit;
    }

    private record Settings(boolean enabled, int limitPerChunk, Component formattedLimitMessage) {
        boolean effectiveEnabled() {
            return enabled && limitPerChunk > 0;
        }

        static Settings load(org.bukkit.configuration.file.FileConfiguration config) {
            boolean enabled = FeatureFlags.flagEnabled(config,
                    me.nolag.config.FeatureFlags.ARMOR_STAND_LIMITER);
            int limit = Math.max(0, Math.min(5_000,
                    config.getInt("settings.armor-stand-limit-per-chunk", 15)));
            String message = config.getString(
                    "messages.armor-limit-reached",
                    "&cThis chunk has reached the Armor Stand limit (%limit%)!");
            if (message == null || message.isBlank()) {
                message = "&cThis chunk has reached the Armor Stand limit (%limit%)!";
            }
            Component formatted = AdventureText.deserialize(
                    message.replace("%limit%", String.valueOf(limit)));
            return new Settings(enabled, limit, formatted);
        }
    }
}
