package me.nolag.modules.ramfixer;

import com.sun.management.GarbageCollectionNotificationInfo;
import com.sun.management.OperatingSystemMXBean;
import me.nolag.NoLag;
import me.nolag.platform.SchedulerAdapter;
import me.nolag.platform.SchedulerAdapter.TaskHandle;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.SpawnChangeEvent;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.event.world.WorldUnloadEvent;

import javax.management.Notification;
import javax.management.NotificationEmitter;
import javax.management.NotificationFilter;
import javax.management.NotificationListener;
import javax.management.openmbean.CompositeData;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class RamFixerModule implements Listener {

    private static final long MIB = 1024L * 1024L;
    private static final MemoryMXBean MEMORY_BEAN = ManagementFactory.getMemoryMXBean();
    private static final List<GarbageCollectorMXBean> GC_BEANS = ManagementFactory.getGarbageCollectorMXBeans();
    private static final List<MemoryPoolMXBean> HEAP_POOLS = findHeapPools();
    private static final Set<String> OLD_GEN_POOL_NAMES = findOldGenPoolNames(HEAP_POOLS);
    private static final List<BufferPoolMXBean> BUFFER_POOLS = ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class);
    private static final OperatingSystemMXBean OS_BEAN = ManagementFactory.getOperatingSystemMXBean()
            instanceof OperatingSystemMXBean extended ? extended : null;

    private static final int CHUNK_CHECKS_PER_TICK_SLICE = 24;
    private static final int CHUNK_SCAN_PER_TICK_SLICE = 128;
    private static final int PAPER_PREPARE_CHUNKS_PER_SLICE = 256;
    private static final long PAPER_PREPARE_BUDGET_NANOS = 1_000_000L;
    private static final long SWEEP_WATCHDOG_TICKS = 30L * 20L;
    private static final long CRITICAL_CACHE_INTERVAL_NANOS = 5_000_000_000L;
    private static final AtomicLong NEXT_SWEEP_ID = new AtomicLong();

    private final NoLag plugin;
    private final SchedulerAdapter scheduler;
    private final Object scanCursorLock = new Object();
    private final Object seedTaskLock = new Object();

    private final Map<ChunkKey, TrackedChunk> trackedChunks = new ConcurrentHashMap<>();
    private final Map<ChunkKey, Long> idleObservedAtNanos = new ConcurrentHashMap<>();
    private final Map<UUID, SpawnChunk> worldSpawnChunks = new ConcurrentHashMap<>();
    private final Deque<ChunkKey> paperSweepQueue = new ConcurrentLinkedDeque<>();
    private final Deque<ChunkKey> pendingSeedChunks = new ConcurrentLinkedDeque<>();
    private final Set<ChunkKey> queuedSeedKeys = ConcurrentHashMap.newKeySet();
    private final Map<ChunkKey, PendingUnload> pendingUnloadSweeps = new ConcurrentHashMap<>();
    private final List<GcListenerRegistration> gcListeners = new CopyOnWriteArrayList<>();

    private Iterator<TrackedChunk> chunkScanCursor = Collections.emptyIterator();
    private long activeFoliaCursorSweepId = -1L;
    private List<World> paperPrepareWorlds = Collections.emptyList();
    private int paperPrepareWorldIndex;
    private Chunk[] paperPrepareChunks;
    private int paperPrepareChunkIndex;
    private boolean paperPrepareActive;

    private final AtomicBoolean sweepRunning = new AtomicBoolean();
    private final AtomicLong totalCacheEntriesRemoved = new AtomicLong();
    private final AtomicLong totalChunkUnloadRequests = new AtomicLong();
    private final AtomicLong totalChunksUnloaded = new AtomicLong();
    private final AtomicLong totalMaintenancePasses = new AtomicLong();
    private final AtomicLong totalChunkInspectionPasses = new AtomicLong();

    private volatile boolean enabled;
    private volatile long monitorIntervalTicks = 20L * 10L;
    private volatile long cacheCleanupIntervalNanos = 30_000_000_000L;
    private volatile double mediumThresholdPercent = 70.0D;
    private volatile double highThresholdPercent = 82.0D;
    private volatile double criticalThresholdPercent = 90.0D;
    private volatile long chunkCleanupCooldownNanos = 120_000_000_000L;
    private volatile long minChunkIdleNanos = 180_000_000_000L;
    private volatile int maxChunkChecksPerSweep = 256;
    private volatile int maxTrackedChunks = 20_000;
    private volatile int spawnProtectionRadiusChunks = 8;

    private volatile long postGcObservedUsedBytes = -1L;
    private volatile TaskHandle monitorTask;
    private volatile TaskHandle seedTask;
    private volatile long lastCacheMaintenanceAtNanos = Long.MIN_VALUE;
    private volatile long lastChunkInspectionAtNanos = Long.MIN_VALUE;
    private volatile PressureTier pressureTier = PressureTier.LOW;
    private volatile MemorySnapshot lastSnapshot;
    private volatile Sweep activeSweep;
    private volatile Sweep lastCompletedSweep;
    private volatile RamFixResult lastResult;
    private volatile boolean debugMode;
    private volatile boolean shutdown;
    private volatile boolean listenerRegistered;

    public RamFixerModule(NoLag plugin) {
        this.plugin = plugin;
        this.scheduler = plugin.getSchedulerAdapter();
        loadConfiguration();
    }

    public synchronized void reload() {
        boolean wasRunning = (monitorTask != null && !monitorTask.isCancelled())
                || (seedTask != null && !seedTask.isCancelled());
        long previousInterval = monitorIntervalTicks;
        loadConfiguration();

        if (!enabled || scheduler == null) {
            unregisterListener();
            cancelMonitorTask();
            unregisterGcListeners();
            clearRuntimeState();
        } else if ((!wasRunning || previousInterval != monitorIntervalTicks) && !shutdown) {
            start();
        } else if (!listenerRegistered && !shutdown) {
            ensureListenerRegistered();
        }
    }

    private void loadConfiguration() {
        var config = plugin.getConfig();
        enabled = config.getBoolean("features.ram-fixer.enabled", true);
        debugMode = config.getBoolean("settings.debug", false);

        String root = "features.ram-fixer.";
        monitorIntervalTicks = Math.max(20L, Math.min(1200L, config.getLong(root + "monitor-interval-ticks", 200L)));
        cacheCleanupIntervalNanos = java.util.concurrent.TimeUnit.SECONDS.toNanos(
                Math.max(5L, Math.min(600L, config.getLong(root + "cache-cleanup-interval-seconds", 30L))));

        mediumThresholdPercent = finiteClamp(config.getDouble(root + "pressure.medium-percent", 70.0D), 30.0D, 95.0D, 70.0D);
        highThresholdPercent = finiteClamp(config.getDouble(root + "pressure.high-percent", 82.0D), mediumThresholdPercent + 1.0D, 98.0D, 82.0D);
        criticalThresholdPercent = finiteClamp(config.getDouble(root + "pressure.critical-percent", 90.0D), highThresholdPercent + 1.0D, 99.5D, 90.0D);

        chunkCleanupCooldownNanos = java.util.concurrent.TimeUnit.SECONDS.toNanos(
                Math.max(10L, Math.min(1800L, config.getLong(root + "chunk-cleanup-cooldown-seconds", 120L))));
        minChunkIdleNanos = java.util.concurrent.TimeUnit.SECONDS.toNanos(
                Math.max(10L, Math.min(3600L, config.getLong(root + "minimum-chunk-idle-seconds", 180L))));
        maxChunkChecksPerSweep = Math.max(16, Math.min(4096, config.getInt(root + "max-chunk-checks-per-sweep", 256)));
        maxTrackedChunks = Math.max(1000, Math.min(200000, config.getInt(root + "max-tracked-chunks", 20000)));
        spawnProtectionRadiusChunks = Math.max(0, Math.min(32, config.getInt(root + "spawn-protection-radius-chunks", 8)));
    }

    private static double finiteClamp(double value, double minimum, double maximum, double fallback) {
        return Double.isFinite(value) ? Math.max(minimum, Math.min(maximum, value)) : fallback;
    }

    public synchronized void start() {
        cancelMonitorTask();
        unregisterGcListeners();
        clearRuntimeState();
        shutdown = false;
        if (!enabled || scheduler == null) {
            unregisterListener();
            lastSnapshot = getSnapshot();
            pressureTier = lastSnapshot.pressure();
            if (!enabled) {
                plugin.getLogger().info("[RamFixer] Disabled by configuration.");
            }
            return;
        }

        ensureListenerRegistered();
        registerGcListeners();

        Runnable bootstrapWorldState = () -> {
            if (shutdown || !enabled) {
                return;
            }
            captureLoadedWorldSpawns();
            if (isFolia()) {
                startIncrementalSeed();
            }
        };

        if (isFolia() || !Bukkit.isPrimaryThread()) {
            TaskHandle spawnTask = scheduler.runGlobal(bootstrapWorldState);
            if (spawnTask == null || spawnTask.isCancelled()) {
                plugin.getLogger().warning("[RamFixer] Could not snapshot world spawn metadata; chunk unloads will remain protected until it is available.");
            }
        } else {
            bootstrapWorldState.run();
        }

        lastCacheMaintenanceAtNanos = Long.MIN_VALUE;
        lastChunkInspectionAtNanos = Long.MIN_VALUE;
        lastSnapshot = getSnapshot();
        pressureTier = lastSnapshot.pressure();
        monitorTask = scheduler.runAsyncTimer(this::heartbeatAsync, monitorIntervalTicks, monitorIntervalTicks);
        if (monitorTask == null || monitorTask.isCancelled()) {
            plugin.getLogger().severe("[RamFixer] Could not start the background monitor; automatic maintenance is unavailable.");
            return;
        }

        plugin.getLogger().info("[RamFixer] Background monitor active; platform="
                + (isFolia() ? "Folia region-safe" : "Paper synchronous")
                + ", monitorInterval=" + (monitorIntervalTicks / 20L) + "s"
                + ", cacheInterval=" + (cacheCleanupIntervalNanos / 1_000_000_000L) + "s"
                + ", chunkTracking=" + (isFolia() ? "event-indexed" : "on-demand Paper scan") + ".");
    }

    public synchronized void stop() {
        shutdown = true;
        unregisterListener();
        cancelMonitorTask();
        unregisterGcListeners();
        clearRuntimeState();
    }

    private boolean isFolia() {
        return scheduler != null && scheduler.isFolia();
    }

    private void unregisterListener() {
        HandlerList.unregisterAll((Listener) this);
        listenerRegistered = false;
    }

    private void ensureListenerRegistered() {
        if (Bukkit.getServer() == null || !plugin.isEnabled()) {
            return;
        }
        HandlerList.unregisterAll((Listener) this);
        Bukkit.getPluginManager().registerEvents(this, plugin);
        listenerRegistered = true;
    }

    private void registerGcListeners() {
        for (GarbageCollectorMXBean gcBean : GC_BEANS) {
            if (!(gcBean instanceof NotificationEmitter emitter)) {
                continue;
            }
            NotificationListener listener = this::handleGcNotification;
            NotificationFilter filter = notification ->
                    GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION.equals(notification.getType());
            try {
                emitter.addNotificationListener(listener, filter, null);
                gcListeners.add(new GcListenerRegistration(emitter, listener));
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void unregisterGcListeners() {
        for (GcListenerRegistration reg : gcListeners) {
            try {
                reg.emitter.removeNotificationListener(reg.listener);
            } catch (javax.management.ListenerNotFoundException | RuntimeException ignored) {
            }
        }
        gcListeners.clear();
        postGcObservedUsedBytes = -1L;
    }

    private void handleGcNotification(Notification notification, Object handback) {
        if (shutdown || !enabled || !(notification.getUserData() instanceof CompositeData compositeData)) {
            return;
        }
        try {
            GarbageCollectionNotificationInfo info = GarbageCollectionNotificationInfo.from(compositeData);
            String action = info.getGcAction();
            String lowerAction = action == null ? "" : action.toLowerCase(Locale.ROOT);
            boolean minorOnly = lowerAction.contains("minor");
            Map<String, MemoryUsage> afterGc = info.getGcInfo().getMemoryUsageAfterGc();
            if (afterGc == null || afterGc.isEmpty()) {
                return;
            }

            long oldOrTotalAfter = 0L;
            boolean countedOldGen = false;
            if (!OLD_GEN_POOL_NAMES.isEmpty()) {
                for (Map.Entry<String, MemoryUsage> entry : afterGc.entrySet()) {
                    String poolName = entry.getKey();
                    MemoryUsage usage = entry.getValue();
                    if (usage == null) {
                        continue;
                    }
                    if (OLD_GEN_POOL_NAMES.contains(poolName)) {
                        oldOrTotalAfter += Math.max(0L, usage.getUsed());
                        countedOldGen = true;
                    } else if (!minorOnly && isSurvivorPoolName(poolName)) {
                        oldOrTotalAfter += Math.max(0L, usage.getUsed());
                    }
                }
            }
            if (!countedOldGen && !minorOnly) {
                long sumHeap = 0L;
                for (MemoryPoolMXBean pool : HEAP_POOLS) {
                    MemoryUsage usage = afterGc.get(pool.getName());
                    if (usage != null) {
                        sumHeap += Math.max(0L, usage.getUsed());
                    }
                }
                oldOrTotalAfter = sumHeap;
                countedOldGen = sumHeap > 0L;
            }
            if (countedOldGen) {
                postGcObservedUsedBytes = oldOrTotalAfter;
            }
        } catch (RuntimeException ignored) {
        }
    }

    private void clearRuntimeState() {
        Sweep sweep = activeSweep;
        if (sweep != null) {
            sweep.finished.set(true);
            TaskHandle sliceTask = sweep.chunkSliceTask;
            sweep.chunkSliceTask = null;
            if (sliceTask != null && !sliceTask.isCancelled()) {
                sliceTask.cancel();
            }
            TaskHandle watchdog = sweep.watchdogTask;
            sweep.watchdogTask = null;
            if (watchdog != null && !watchdog.isCancelled()) {
                watchdog.cancel();
            }
        }
        activeSweep = null;
        lastCompletedSweep = null;
        sweepRunning.set(false);
        pendingUnloadSweeps.clear();
        paperSweepQueue.clear();
        resetPaperPrepareState();
        pendingSeedChunks.clear();
        queuedSeedKeys.clear();
        trackedChunks.clear();
        idleObservedAtNanos.clear();
        worldSpawnChunks.clear();
        synchronized (scanCursorLock) {
            chunkScanCursor = Collections.emptyIterator();
            activeFoliaCursorSweepId = -1L;
        }
    }

    private void cancelMonitorTask() {
        TaskHandle task = monitorTask;
        monitorTask = null;
        if (task != null && !task.isCancelled()) {
            task.cancel();
        }
        synchronized (seedTaskLock) {
            TaskHandle seed = seedTask;
            seedTask = null;
            if (seed != null && !seed.isCancelled()) {
                seed.cancel();
            }
        }
    }

    private void captureLoadedWorldSpawns() {
        for (World world : Bukkit.getWorlds()) {
            captureWorldSpawn(world);
        }
    }

    private void captureWorldSpawn(World world) {
        Location spawn = world.getSpawnLocation();
        worldSpawnChunks.put(world.getUID(), new SpawnChunk(spawn.getBlockX() >> 4, spawn.getBlockZ() >> 4));
    }

    private void startIncrementalSeed() {
        if (scheduler == null || shutdown || !enabled) {
            return;
        }
        pendingSeedChunks.clear();
        queuedSeedKeys.clear();
        for (World world : Bukkit.getWorlds()) {
            if (queuedSeedKeys.size() >= maxTrackedChunks) {
                break;
            }
            enqueueWorldSeedCoords(world);
        }
        ensureSeedTaskRunning();
        if (shouldReadWorldPlayersDuringGlobalSeed(isFolia())) {
            for (World world : Bukkit.getWorlds()) {
                if (queuedSeedKeys.size() >= maxTrackedChunks) {
                    break;
                }
                int viewRadius = clampSeedViewRadius(world.getViewDistance());
                for (Player player : world.getPlayers()) {
                    Location loc = player.getLocation();
                    enqueuePlayerRadiusSeedChunks(world.getUID(), loc.getBlockX() >> 4, loc.getBlockZ() >> 4,
                            viewRadius);
                }
            }
            ensureSeedTaskRunning();
        } else {
            schedulePlayerChunkSeeding();
        }
    }

    private void schedulePlayerChunkSeeding() {
        if (scheduler == null || shutdown || !enabled) {
            return;
        }
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (queuedSeedKeys.size() >= maxTrackedChunks) {
                break;
            }
            scheduler.runEntity(player, () -> seedChunksAroundPlayer(player));
        }
    }

    private void seedChunksAroundPlayer(Player player) {
        if (shutdown || !enabled || player == null || !player.isValid()) {
            return;
        }
        Location loc = player.getLocation();
        World world = loc.getWorld();
        if (world == null) {
            return;
        }
        int viewRadius = clampSeedViewRadius(world.getViewDistance());
        enqueuePlayerRadiusSeedChunks(world.getUID(), loc.getBlockX() >> 4, loc.getBlockZ() >> 4, viewRadius);
        ensureSeedTaskRunning();
    }

    private void enqueuePlayerRadiusSeedChunks(UUID worldId, int pcx, int pcz, int viewRadius) {
        for (int dx = -viewRadius; dx <= viewRadius; dx++) {
            for (int dz = -viewRadius; dz <= viewRadius; dz++) {
                if (queuedSeedKeys.size() >= maxTrackedChunks) {
                    return;
                }
                enqueueSeedChunk(new ChunkKey(worldId, pcx + dx, pcz + dz));
            }
        }
    }

    private void enqueueWorldSeedCoords(World world) {
        UUID worldId = world.getUID();
        SpawnChunk spawn = worldSpawnChunks.get(worldId);
        int spawnRadius = Math.max(4, Math.min(16, spawnProtectionRadiusChunks + 2));
        if (spawn != null) {
            for (int dx = -spawnRadius; dx <= spawnRadius; dx++) {
                for (int dz = -spawnRadius; dz <= spawnRadius; dz++) {
                    if (queuedSeedKeys.size() >= maxTrackedChunks) {
                        return;
                    }
                    enqueueSeedChunk(new ChunkKey(worldId, spawn.x + dx, spawn.z + dz));
                }
            }
        }
    }

    private void enqueueSeedChunk(ChunkKey key) {
        if (queuedSeedKeys.size() < maxTrackedChunks && queuedSeedKeys.add(key)) {
            pendingSeedChunks.addLast(key);
        }
    }

    private void ensureSeedTaskRunning() {
        if (scheduler == null || shutdown || !enabled || pendingSeedChunks.isEmpty()
                || trackedChunks.size() >= maxTrackedChunks) {
            return;
        }
        synchronized (seedTaskLock) {
            if (shutdown || !enabled || pendingSeedChunks.isEmpty()
                    || trackedChunks.size() >= maxTrackedChunks) {
                return;
            }
            if (seedTask != null && !seedTask.isCancelled()) {
                return;
            }
            TaskHandle handle = scheduler.runGlobalTimer(this::stepIncrementalSeed, 1L, 1L);
            if (handle == null || handle.isCancelled()) {
                seedTask = null;
                pendingSeedChunks.clear();
                queuedSeedKeys.clear();
            } else {
                seedTask = handle;
            }
        }
    }

    static boolean shouldReadWorldPlayersDuringGlobalSeed(boolean folia) {
        return !folia;
    }

    static int clampSeedViewRadius(int worldViewDistance) {
        return Math.max(2, Math.min(16, worldViewDistance));
    }

    private void stepIncrementalSeed() {
        if (shutdown || !enabled || pendingSeedChunks.isEmpty() || trackedChunks.size() >= maxTrackedChunks) {
            stopIncrementalSeedIfExhausted();
            return;
        }
        int budget = 64;
        long now = System.nanoTime();
        while (budget-- > 0 && !pendingSeedChunks.isEmpty() && trackedChunks.size() < maxTrackedChunks) {
            ChunkKey key = pendingSeedChunks.pollFirst();
            if (key == null) {
                break;
            }
            World world = Bukkit.getWorld(key.worldId);
            if (world == null) {
                continue;
            }
            if (isFolia()) {
                Location anchor = new Location(world, (key.x << 4) + 8.0D, 0.0D, (key.z << 4) + 8.0D);
                scheduler.runRegion(anchor, () -> {
                    if (!shutdown && enabled && world.isChunkLoaded(key.x, key.z)) {
                        putTrackedIfAbsent(key, new TrackedChunk(key.worldId, world.getName(), key.x, key.z, now));
                    }
                });
            } else if (world.isChunkLoaded(key.x, key.z)) {
                putTrackedIfAbsent(key, new TrackedChunk(key.worldId, world.getName(), key.x, key.z, now));
            }
        }
        if (pendingSeedChunks.isEmpty() || trackedChunks.size() >= maxTrackedChunks) {
            stopIncrementalSeedIfExhausted();
        }
    }

    private void stopIncrementalSeedIfExhausted() {
        synchronized (seedTaskLock) {
            if (!shutdown && enabled && !pendingSeedChunks.isEmpty() && trackedChunks.size() < maxTrackedChunks) {
                return;
            }
            pendingSeedChunks.clear();
            queuedSeedKeys.clear();
            TaskHandle task = seedTask;
            seedTask = null;
            if (task != null && !task.isCancelled()) {
                task.cancel();
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(ChunkLoadEvent event) {
        if (shutdown || !enabled) return;
        boolean folia = isFolia();
        if (!folia && pendingUnloadSweeps.isEmpty() && idleObservedAtNanos.isEmpty()) {
            return;
        }
        Chunk chunk = event.getChunk();
        World world = chunk.getWorld();
        ChunkKey key = new ChunkKey(world.getUID(), chunk.getX(), chunk.getZ());
        if (!pendingUnloadSweeps.isEmpty()) {
            pendingUnloadSweeps.remove(key);
        }
        if (!idleObservedAtNanos.isEmpty()) {
            idleObservedAtNanos.remove(key);
        }

        if (folia) {
            TrackedChunk entry = new TrackedChunk(world.getUID(), world.getName(), chunk.getX(), chunk.getZ(),
                    System.nanoTime());
            upsertTrackedChunk(key, entry);
        }
    }

    private void upsertTrackedChunk(ChunkKey key, TrackedChunk entry) {
        if (trackedChunks.containsKey(key) || trackedChunks.size() < maxTrackedChunks) {
            trackedChunks.put(key, entry);
        }
    }

    private boolean putTrackedIfAbsent(ChunkKey key, TrackedChunk entry) {
        if (trackedChunks.size() >= maxTrackedChunks) {
            return false;
        }
        return trackedChunks.putIfAbsent(key, entry) == null;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent event) {
        if (trackedChunks.isEmpty() && idleObservedAtNanos.isEmpty() && pendingUnloadSweeps.isEmpty()) {
            return;
        }
        Chunk chunk = event.getChunk();
        ChunkKey key = new ChunkKey(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ());
        trackedChunks.remove(key);
        idleObservedAtNanos.remove(key);
        PendingUnload pending = pendingUnloadSweeps.remove(key);
        if (pending != null) {
            totalChunksUnloaded.incrementAndGet();
            pending.sweep.chunksActuallyUnloaded.incrementAndGet();
            synchronized (pending.sweep) {
                if (pending.sweep.finished.get() && lastCompletedSweep == pending.sweep) {
                    RamFixResult previous = lastResult;
                    if (previous != null) {
                        int updatedCount = Math.max(
                                previous.chunksActuallyUnloaded(),
                                pending.sweep.chunksActuallyUnloaded.get());
                        lastResult = new RamFixResult(
                                previous.heapBeforeMb(),
                                previous.heapAfterMb(),
                                previous.heapMaxMb(),
                                previous.percentBefore(),
                                previous.percentAfter(),
                                previous.heapDeltaMb(),
                                previous.cacheEntriesRemoved(),
                                previous.chunkUnloadRequests(),
                                updatedCount,
                                previous.durationMs()
                        );
                    }
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldLoad(WorldLoadEvent event) {
        if (shutdown || !enabled) {
            return;
        }
        World world = event.getWorld();
        if (isFolia() || !Bukkit.isPrimaryThread()) {
            if (scheduler != null) {
                scheduler.runGlobal(() -> captureWorldSpawn(world));
            }
        } else {
            captureWorldSpawn(world);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onSpawnChange(SpawnChangeEvent event) {
        if (shutdown || !enabled) {
            return;
        }
        World world = event.getWorld();
        if (isFolia() || !Bukkit.isPrimaryThread()) {
            if (scheduler != null) {
                scheduler.runGlobal(() -> captureWorldSpawn(world));
            }
        } else {
            captureWorldSpawn(world);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        if (shutdown || !enabled) {
            return;
        }
        UUID worldId = event.getWorld().getUID();
        trackedChunks.keySet().removeIf(key -> key.worldId.equals(worldId));
        idleObservedAtNanos.keySet().removeIf(key -> key.worldId.equals(worldId));
        pendingUnloadSweeps.keySet().removeIf(key -> key.worldId.equals(worldId));
        paperSweepQueue.removeIf(key -> key.worldId.equals(worldId));
        pendingSeedChunks.removeIf(key -> key.worldId.equals(worldId));
        queuedSeedKeys.removeIf(key -> key.worldId.equals(worldId));
        worldSpawnChunks.remove(worldId);
    }

    private void expireOldPendingUnloadMarkers() {
        long now = System.nanoTime();
        pendingUnloadSweeps.entrySet().removeIf(entry -> now - entry.getValue().requestedAtNanos >= 120_000_000_000L);
    }

    private void heartbeatAsync() {
        if (!enabled || shutdown || scheduler == null
                || (plugin.getWorldModule() != null && plugin.getWorldModule().shouldPauseBackgroundWork())) {
            return;
        }

        expireOldPendingUnloadMarkers();
        MemorySnapshot snapshot = getSnapshot();
        lastSnapshot = snapshot;
        PressureTier tier = snapshot.pressure();
        pressureTier = tier;

        if (sweepRunning.get()) return;

        long now = System.nanoTime();
        boolean cacheMaintenanceDue = false;
        if (tier.ordinal() >= PressureTier.MEDIUM.ordinal()) {
            long effectiveInterval = tier == PressureTier.CRITICAL
                    ? Math.min(cacheCleanupIntervalNanos, Math.max(CRITICAL_CACHE_INTERVAL_NANOS, monitorIntervalTicks * 50_000_000L))
                    : cacheCleanupIntervalNanos;
            cacheMaintenanceDue = lastCacheMaintenanceAtNanos == Long.MIN_VALUE
                    || now - lastCacheMaintenanceAtNanos >= effectiveInterval;
        }
        boolean chunkInspectionDue = tier.ordinal() >= PressureTier.HIGH.ordinal()
                && (lastChunkInspectionAtNanos == Long.MIN_VALUE
                || now - lastChunkInspectionAtNanos >= chunkCleanupCooldownNanos);

        if (!cacheMaintenanceDue && !chunkInspectionDue) return;

        startBackgroundMaintenance(cacheMaintenanceDue, tier == PressureTier.CRITICAL, chunkInspectionDue, snapshot);
    }

    private void startBackgroundMaintenance(boolean trimCaches,
                                            boolean aggressiveTrim,
                                            boolean inspectChunks,
                                            MemorySnapshot before) {
        if (!enabled || shutdown || scheduler == null || !sweepRunning.compareAndSet(false, true)) return;

        Sweep sweep = new Sweep(trimCaches, aggressiveTrim, inspectChunks, before);
        activeSweep = sweep;
        sweep.watchdogTask = scheduler.runAsyncLater(() -> timeoutSweep(sweep), SWEEP_WATCHDOG_TICKS);
        TaskHandle dispatch = scheduler.runGlobal(() -> executeSweep(sweep));
        if (dispatch == null || dispatch.isCancelled()) {
            TaskHandle watchdog = sweep.watchdogTask;
            sweep.watchdogTask = null;
            if (watchdog != null && !watchdog.isCancelled()) {
                watchdog.cancel();
            }
            activeSweep = null;
            sweepRunning.set(false);
        }
    }

    private void timeoutSweep(Sweep sweep) {
        if (activeSweep != sweep || sweep.finished.get()) {
            return;
        }
        sweep.timedOut.set(true);
        int dropped = sweep.pendingRegionTasks.getAndSet(0);
        sweep.dispatchComplete.set(true);
        if (debugMode || dropped > 0) {
            plugin.getLogger().warning("[RamFixer] Sweep watchdog expired with " + dropped
                    + " unfinished region task(s); resetting sweep state.");
        }
        finishSweep(sweep);
    }

    private void executeSweep(Sweep sweep) {
        if (shutdown || !enabled || sweep.finished.get() || activeSweep != sweep
                || (plugin.getWorldModule() != null && plugin.getWorldModule().shouldPauseBackgroundWork())) {
            finishSweep(sweep);
            return;
        }

        long now = System.nanoTime();
        if (sweep.trimCaches) {
            lastCacheMaintenanceAtNanos = now;
        }
        if (sweep.inspectChunks) {
            lastChunkInspectionAtNanos = now;
        }

        try {
            if (sweep.trimCaches) {
                int removed = trimSafeCaches(sweep.aggressiveTrim);
                sweep.cacheEntriesRemoved.set(removed);
                totalCacheEntriesRemoved.addAndGet(removed);
                totalMaintenancePasses.incrementAndGet();
            }

            if (sweep.inspectChunks) {
                totalChunkInspectionPasses.incrementAndGet();
                if (!isFolia()) {
                    beginPaperChunkSweepPreparation();
                }
                if (sweep.trimCaches) {
                    scheduleNextChunkSlice(sweep);
                } else {
                    runChunkCheckSlice(sweep);
                }
                return;
            }

            sweep.dispatchComplete.set(true);
            maybeScheduleFinish(sweep);
        } catch (Throwable throwable) {
            plugin.getLogger().warning("[RamFixer] Background maintenance failed: "
                    + throwable.getClass().getSimpleName()
                    + (throwable.getMessage() == null ? "" : " - " + throwable.getMessage()));
            sweep.dispatchComplete.set(true);
            maybeScheduleFinish(sweep);
            if (throwable instanceof Error error) {
                throw error;
            }
        }
    }

    private int trimSafeCaches(boolean aggressive) {
        int removed = plugin.trimModuleCaches();
        if (aggressive && !isFolia()) {
            removed += trimIdleMarkers();
        }
        return removed;
    }

    private int trimIdleMarkers() {
        int before = idleObservedAtNanos.size();
        if (before <= maxTrackedChunks) {
            return 0;
        }
        int toRemove = before - maxTrackedChunks;
        int removed = 0;
        var it = idleObservedAtNanos.keySet().iterator();
        while (it.hasNext() && removed < toRemove) {
            it.next();
            it.remove();
            removed++;
        }
        return removed;
    }

    private void beginPaperChunkSweepPreparation() {
        if (!paperSweepQueue.isEmpty() || paperPrepareActive) {
            return;
        }
        paperPrepareWorlds = new ArrayList<>(Bukkit.getWorlds());
        paperPrepareWorldIndex = 0;
        paperPrepareChunks = null;
        paperPrepareChunkIndex = 0;
        paperPrepareActive = !paperPrepareWorlds.isEmpty();
    }

    private void populatePaperChunkSweepSlice() {
        if (!paperPrepareActive) {
            return;
        }
        final long startNanos = System.nanoTime();
        int processed = 0;
        while (paperPrepareActive && paperSweepQueue.size() < maxTrackedChunks) {
            if (processed > 0 && shouldYieldPrepareSlice(
                    processed, PAPER_PREPARE_CHUNKS_PER_SLICE,
                    System.nanoTime() - startNanos, PAPER_PREPARE_BUDGET_NANOS)) {
                return;
            }
            if (paperPrepareChunks == null || paperPrepareChunkIndex >= paperPrepareChunks.length) {
                paperPrepareChunks = null;
                paperPrepareChunkIndex = 0;
                if (paperPrepareWorldIndex >= paperPrepareWorlds.size()) {
                    resetPaperPrepareState();
                    return;
                }
                World world = paperPrepareWorlds.get(paperPrepareWorldIndex++);
                if (world == null || Bukkit.getWorld(world.getUID()) != world) {
                    continue;
                }
                paperPrepareChunks = world.getLoadedChunks();
                if (paperPrepareChunks.length == 0) {
                    paperPrepareChunks = null;
                    continue;
                }
            }
            World activeWorld = paperPrepareWorldIndex > 0
                    ? paperPrepareWorlds.get(paperPrepareWorldIndex - 1)
                    : null;
            if (activeWorld == null || Bukkit.getWorld(activeWorld.getUID()) != activeWorld) {
                paperPrepareChunks = null;
                paperPrepareChunkIndex = 0;
                continue;
            }
            Chunk chunk = paperPrepareChunks[paperPrepareChunkIndex];
            paperPrepareChunks[paperPrepareChunkIndex] = null;
            paperPrepareChunkIndex++;
            processed++;
            if (chunk == null) {
                continue;
            }
            UUID worldId = activeWorld.getUID();
            if (!isBorderOrInaccessible(chunk)) {
                idleObservedAtNanos.remove(new ChunkKey(worldId, chunk.getX(), chunk.getZ()));
                continue;
            }
            paperSweepQueue.addLast(new ChunkKey(worldId, chunk.getX(), chunk.getZ()));
        }
        if (paperSweepQueue.size() >= maxTrackedChunks || paperPrepareWorldIndex >= paperPrepareWorlds.size()) {
            resetPaperPrepareState();
        }
    }

    private void resetPaperPrepareState() {
        paperPrepareWorlds = Collections.emptyList();
        paperPrepareWorldIndex = 0;
        paperPrepareChunks = null;
        paperPrepareChunkIndex = 0;
        paperPrepareActive = false;
    }

    static boolean shouldYieldPrepareSlice(int processed, int maxPerSlice, long elapsedNanos, long budgetNanos) {
        return processed >= maxPerSlice || elapsedNanos >= budgetNanos;
    }

    private void scheduleNextChunkSlice(Sweep sweep) {
        if (shutdown || !enabled || scheduler == null || sweep.finished.get() || activeSweep != sweep) {
            sweep.dispatchComplete.set(true);
            maybeScheduleFinish(sweep);
            return;
        }
        TaskHandle next = scheduler.runGlobalLater(() -> runChunkCheckSlice(sweep), 1L);
        sweep.chunkSliceTask = next;
        if (next == null || next.isCancelled()) {
            sweep.chunkSliceTask = null;
            sweep.dispatchComplete.set(true);
            maybeScheduleFinish(sweep);
        }
    }

    private void runChunkCheckSlice(Sweep sweep) {
        sweep.chunkSliceTask = null;
        if (shutdown || !enabled || sweep.finished.get() || activeSweep != sweep
                || (plugin.getWorldModule() != null && plugin.getWorldModule().shouldPauseBackgroundWork())) {
            sweep.dispatchComplete.set(true);
            maybeScheduleFinish(sweep);
            return;
        }

        if (!isFolia()) {
            runPaperChunkSlice(sweep);
            return;
        }

        int trackedCount = trackedChunks.size();
        if (trackedCount == 0) {
            sweep.dispatchComplete.set(true);
            maybeScheduleFinish(sweep);
            return;
        }

        int maxChecks = maxChunkChecksPerSweep;
        int scanBudget = Math.min(trackedCount, Math.min(8_192, Math.max(256, maxChecks * 4)));
        int sliceCheckLimit = nextSliceBudget(maxChecks - sweep.totalDispatched.get(), CHUNK_CHECKS_PER_TICK_SLICE);
        int sliceScanLimit = nextSliceBudget(scanBudget - sweep.totalScanned.get(), CHUNK_SCAN_PER_TICK_SLICE);

        int dispatchedThisSlice = 0;
        int scannedThisSlice = 0;
        boolean exhaustedCursor = false;
        long now = System.nanoTime();

        while (scannedThisSlice < sliceScanLimit && dispatchedThisSlice < sliceCheckLimit) {
            TrackedChunk tracked = nextTrackedChunk(sweep.id);
            if (tracked == null) {
                exhaustedCursor = true;
                break;
            }
            scannedThisSlice++;
            sweep.totalScanned.incrementAndGet();

            ChunkKey key = new ChunkKey(tracked.worldId, tracked.x, tracked.z);
            if (trackedChunks.get(key) != tracked) continue;

            World world = Bukkit.getWorld(tracked.worldId);
            if (world == null) {
                trackedChunks.remove(key, tracked);
                continue;
            }
            if (now - tracked.lastActiveNanos < minChunkIdleNanos) continue;

            dispatchedThisSlice++;
            sweep.totalDispatched.incrementAndGet();
            sweep.pendingRegionTasks.incrementAndGet();
            Location regionAnchor = new Location(world, (tracked.x << 4) + 8.0D, 0.0D,
                    (tracked.z << 4) + 8.0D);
            TaskHandle task = scheduler.runRegion(regionAnchor, () -> {
                try {
                    inspectFoliaChunkCandidate(sweep, world, tracked, now);
                } finally {
                    if (!sweep.timedOut.get()) {
                        int remaining = sweep.pendingRegionTasks.updateAndGet(v -> v > 0 ? v - 1 : 0);
                        if (remaining == 0) {
                            maybeScheduleFinish(sweep);
                        }
                    }
                }
            });
            if (task == null || task.isCancelled()) {
                if (!sweep.timedOut.get()) {
                    int remaining = sweep.pendingRegionTasks.updateAndGet(v -> v > 0 ? v - 1 : 0);
                    if (remaining == 0) {
                        maybeScheduleFinish(sweep);
                    }
                }
            }
        }

        if (!exhaustedCursor
                && sweep.totalDispatched.get() < maxChecks
                && sweep.totalScanned.get() < scanBudget) {
            scheduleNextChunkSlice(sweep);
            return;
        }

        sweep.dispatchComplete.set(true);
        maybeScheduleFinish(sweep);
    }

    private void runPaperChunkSlice(Sweep sweep) {
        if (paperPrepareActive) {
            populatePaperChunkSweepSlice();
        }
        if (paperSweepQueue.isEmpty() && !paperPrepareActive) {
            sweep.dispatchComplete.set(true);
            maybeScheduleFinish(sweep);
            return;
        }

        int maxChecks = maxChunkChecksPerSweep;
        int sliceCheckLimit = nextSliceBudget(maxChecks - sweep.totalDispatched.get(), CHUNK_CHECKS_PER_TICK_SLICE);
        int checkedThisSlice = 0;
        long now = System.nanoTime();

        while (checkedThisSlice < sliceCheckLimit && !paperSweepQueue.isEmpty()) {
            ChunkKey key = paperSweepQueue.pollFirst();
            if (key == null) {
                break;
            }
            checkedThisSlice++;
            sweep.totalScanned.incrementAndGet();
            sweep.totalDispatched.incrementAndGet();
            inspectPaperChunkCandidate(sweep, key, now);
        }

        if ((!paperSweepQueue.isEmpty() || paperPrepareActive) && sweep.totalDispatched.get() < maxChecks) {
            scheduleNextChunkSlice(sweep);
            return;
        }

        sweep.dispatchComplete.set(true);
        maybeScheduleFinish(sweep);
    }

    static int nextSliceBudget(int remainingBudget, int perTickLimit) {
        if (remainingBudget <= 0 || perTickLimit <= 0) {
            return 0;
        }
        return Math.min(remainingBudget, perTickLimit);
    }

    private TrackedChunk nextTrackedChunk(long sweepId) {
        synchronized (scanCursorLock) {
            if (activeFoliaCursorSweepId != sweepId) {
                activeFoliaCursorSweepId = sweepId;
                chunkScanCursor = trackedChunks.values().iterator();
            }
            if (!chunkScanCursor.hasNext()) {
                chunkScanCursor = Collections.emptyIterator();
                return null;
            }
            return chunkScanCursor.next();
        }
    }

    private void clearFoliaCursorForSweep(long sweepId) {
        synchronized (scanCursorLock) {
            if (activeFoliaCursorSweepId == sweepId) {
                chunkScanCursor = Collections.emptyIterator();
                activeFoliaCursorSweepId = -1L;
            }
        }
    }

    private void inspectPaperChunkCandidate(Sweep sweep, ChunkKey key, long now) {
        if (sweep.finished.get() || shutdown
                || (plugin.getWorldModule() != null && plugin.getWorldModule().shouldPauseBackgroundWork())) return;

        World world = Bukkit.getWorld(key.worldId);
        if (world == null) {
            idleObservedAtNanos.remove(key);
            return;
        }
        try {
            if (!world.isChunkLoaded(key.x, key.z)) {
                idleObservedAtNanos.remove(key);
                return;
            }
            Chunk chunk = world.getChunkAt(key.x, key.z);
            if (!isBorderOrInaccessible(chunk)
                    || world.isChunkForceLoaded(key.x, key.z)
                    || isChunkInUse(world, key.x, key.z)
                    || !world.getPluginChunkTickets(key.x, key.z).isEmpty()
                    || isNearWorldSpawn(key.worldId, key.x, key.z)) {
                idleObservedAtNanos.remove(key);
                return;
            }
            Long firstIdle = idleObservedAtNanos.get(key);
            if (firstIdle == null) {
                if (idleObservedAtNanos.size() < maxTrackedChunks) {
                    idleObservedAtNanos.putIfAbsent(key, now);
                }
                return;
            }
            if (now - firstIdle < minChunkIdleNanos) {
                return;
            }
            requestChunkUnload(sweep, world, key, world.getName(), now);
        } catch (RuntimeException throwable) {
            cleanupFailedUnloadRequest(sweep, key, world.getName(), throwable);
        }
    }

    private void inspectFoliaChunkCandidate(Sweep sweep, World world, TrackedChunk tracked, long now) {
        if (sweep.finished.get() || shutdown
                || (plugin.getWorldModule() != null && plugin.getWorldModule().shouldPauseBackgroundWork())) return;

        ChunkKey key = new ChunkKey(tracked.worldId, tracked.x, tracked.z);
        if (trackedChunks.get(key) != tracked) return;

        try {
            if (!world.isChunkLoaded(tracked.x, tracked.z)) {
                trackedChunks.remove(key, tracked);
                return;
            }
            Chunk chunk = world.getChunkAt(tracked.x, tracked.z);
            if (!isBorderOrInaccessible(chunk)
                    || world.isChunkForceLoaded(tracked.x, tracked.z)
                    || isChunkInUse(world, tracked.x, tracked.z)
                    || !world.getPluginChunkTickets(tracked.x, tracked.z).isEmpty()
                    || isNearWorldSpawn(tracked.worldId, tracked.x, tracked.z)) {
                tracked.lastActiveNanos = now;
                return;
            }
            requestChunkUnload(sweep, world, key, tracked.worldName, now);
        } catch (RuntimeException throwable) {
            cleanupFailedUnloadRequest(sweep, key, tracked.worldName, throwable);
        }
    }

    private void requestChunkUnload(Sweep sweep, World world, ChunkKey key, String worldName, long now) {
        PendingUnload pending = new PendingUnload(sweep, now);
        if (pendingUnloadSweeps.putIfAbsent(key, pending) != null) return;
        if (world.unloadChunkRequest(key.x, key.z)) {
            sweep.chunkUnloadRequests.incrementAndGet();
            totalChunkUnloadRequests.incrementAndGet();
        } else {
            pendingUnloadSweeps.remove(key, pending);
        }
    }

    private void cleanupFailedUnloadRequest(Sweep sweep, ChunkKey key, String worldName, RuntimeException throwable) {
        PendingUnload pending = pendingUnloadSweeps.get(key);
        if (pending != null && pending.sweep == sweep) {
            pendingUnloadSweeps.remove(key, pending);
        }
        if (debugMode) {
            plugin.getLogger().warning("[RamFixer] Skipped chunk " + key.x + "," + key.z + " in "
                    + worldName + ": " + throwable.getClass().getSimpleName());
        }
    }

    private static boolean isBorderOrInaccessible(Chunk chunk) {
        try {
            Chunk.LoadLevel level = chunk.getLoadLevel();
            return level == Chunk.LoadLevel.BORDER || level == Chunk.LoadLevel.INACCESSIBLE;
        } catch (RuntimeException | LinkageError ignored) {
            return true;
        }
    }

    @SuppressWarnings("deprecation")
    private static boolean isChunkInUse(World world, int chunkX, int chunkZ) {
        return world.isChunkInUse(chunkX, chunkZ);
    }

    private boolean isNearWorldSpawn(UUID worldId, int chunkX, int chunkZ) {
        if (spawnProtectionRadiusChunks <= 0) return false;
        SpawnChunk spawn = worldSpawnChunks.get(worldId);

        if (spawn == null) return true;
        return Math.abs(chunkX - spawn.x) <= spawnProtectionRadiusChunks
                && Math.abs(chunkZ - spawn.z) <= spawnProtectionRadiusChunks;
    }

    private void maybeScheduleFinish(Sweep sweep) {
        if (!sweep.dispatchComplete.get() || sweep.pendingRegionTasks.get() > 0
                || !sweep.finishScheduled.compareAndSet(false, true)) {
            return;
        }

        if (scheduler == null) {
            finishSweep(sweep);
            return;
        }
        TaskHandle reportTask = scheduler.runGlobalLater(() -> finishSweep(sweep), 40L);
        if (reportTask == null || reportTask.isCancelled()) {
            finishSweep(sweep);
        }
    }

    private void finishSweep(Sweep sweep) {
        if (!sweep.finished.compareAndSet(false, true)) return;
        TaskHandle sliceTask = sweep.chunkSliceTask;
        sweep.chunkSliceTask = null;
        if (sliceTask != null && !sliceTask.isCancelled()) {
            sliceTask.cancel();
        }
        clearFoliaCursorForSweep(sweep.id);
        TaskHandle watchdog = sweep.watchdogTask;
        sweep.watchdogTask = null;
        if (watchdog != null && !watchdog.isCancelled()) {
            watchdog.cancel();
        }

        Runnable finalizeAsync = () -> recordSweepResult(sweep, getSnapshot());
        TaskHandle asyncHandle = scheduler == null ? null : scheduler.runAsync(finalizeAsync);
        if (asyncHandle == null || asyncHandle.isCancelled()) {
            finalizeAsync.run();
        }
    }

    private void recordSweepResult(Sweep sweep, MemorySnapshot after) {
        double heapDelta = (after.heapUsedBytes() - sweep.before.heapUsedBytes()) / (double) MIB;
        long durationMs = Math.max(0L, (System.nanoTime() - sweep.startedAtNanos) / 1_000_000L);
        synchronized (sweep) {
            RamFixResult result = new RamFixResult(
                    sweep.before.heapUsedMb(),
                    after.heapUsedMb(),
                    after.heapMaxMb(),
                    sweep.before.heapUsagePercent(),
                    after.heapUsagePercent(),
                    heapDelta,
                    sweep.cacheEntriesRemoved.get(),
                    sweep.chunkUnloadRequests.get(),
                    sweep.chunksActuallyUnloaded.get(),
                    durationMs
            );
            lastCompletedSweep = sweep;
            lastResult = result;
        }
        lastSnapshot = after;
        pressureTier = after.pressure();
        if (activeSweep == sweep) {
            activeSweep = null;
            sweepRunning.set(false);
        }
    }

    public MemorySnapshot getSnapshot() {
        MemoryUsage heap = MEMORY_BEAN.getHeapMemoryUsage();
        MemoryUsage nonHeap = MEMORY_BEAN.getNonHeapMemoryUsage();

        long maxBytes = heap.getMax() > 0L ? heap.getMax() : Runtime.getRuntime().maxMemory();
        long usedBytes = Math.max(0L, heap.getUsed());
        long committedBytes = Math.max(0L, heap.getCommitted());
        long maxMb = Math.max(1L, maxBytes / MIB);
        long usedMb = usedBytes / MIB;
        double livePercent = maxBytes > 0L ? Math.min(100.0D, usedBytes * 100.0D / maxBytes) : 0.0D;

        long postGcBytes = resolvePostGcUsedBytes();
        double pressurePercent = maxBytes > 0L
                ? Math.min(100.0D, (postGcBytes >= 0L ? postGcBytes : usedBytes) * 100.0D / maxBytes)
                : livePercent;

        long directBytes = 0L;
        for (BufferPoolMXBean pool : BUFFER_POOLS) {
            if ("direct".equalsIgnoreCase(pool.getName())) {
                long memory = pool.getMemoryUsed();
                if (memory > 0L) directBytes += memory;
            }
        }

        long gcCount = 0L;
        long gcTimeMs = 0L;
        for (GarbageCollectorMXBean collector : GC_BEANS) {
            long count = collector.getCollectionCount();
            long time = collector.getCollectionTime();
            if (count > 0L) gcCount += count;
            if (time > 0L) gcTimeMs += time;
        }

        double processCpu = readCpuPercent(true);
        double systemCpu = readCpuPercent(false);
        return new MemorySnapshot(
                usedMb,
                Math.max(0L, committedBytes / MIB),
                maxMb,
                Math.max(0L, nonHeap.getUsed() / MIB),
                Math.max(0L, directBytes / MIB),
                livePercent,
                classify(pressurePercent),
                processCpu,
                systemCpu,
                gcCount,
                gcTimeMs,
                usedBytes
        );
    }

    private long resolvePostGcUsedBytes() {
        long poolBytes = 0L;
        boolean hasPoolCollectionUsage = false;
        if (!OLD_GEN_POOL_NAMES.isEmpty()) {
            for (MemoryPoolMXBean pool : HEAP_POOLS) {
                if (!OLD_GEN_POOL_NAMES.contains(pool.getName())) {
                    continue;
                }
                MemoryUsage collectionUsage = pool.getCollectionUsage();
                if (collectionUsage != null) {
                    poolBytes += Math.max(0L, collectionUsage.getUsed());
                    hasPoolCollectionUsage = true;
                }
            }
        } else {
            for (MemoryPoolMXBean pool : HEAP_POOLS) {
                MemoryUsage collectionUsage = pool.getCollectionUsage();
                if (collectionUsage != null) {
                    poolBytes += Math.max(0L, collectionUsage.getUsed());
                    hasPoolCollectionUsage = true;
                }
            }
        }
        long notified = postGcObservedUsedBytes;
        if (hasPoolCollectionUsage && notified >= 0L) {
            return Math.max(poolBytes, notified);
        }
        if (hasPoolCollectionUsage) {
            return poolBytes;
        }
        return notified;
    }

    private static List<MemoryPoolMXBean> findHeapPools() {
        List<MemoryPoolMXBean> result = new ArrayList<>();
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP) {
                result.add(pool);
            }
        }
        return List.copyOf(result);
    }

    private static Set<String> findOldGenPoolNames(List<MemoryPoolMXBean> heapPools) {
        Set<String> names = new HashSet<>();
        for (MemoryPoolMXBean pool : heapPools) {
            String lower = pool.getName().toLowerCase(Locale.ROOT);
            if (lower.contains("old") || lower.contains("tenured")
                    || lower.contains("zheap") || lower.contains("shenandoah")) {
                names.add(pool.getName());
            }
        }
        return Set.copyOf(names);
    }

    private static boolean isSurvivorPoolName(String name) {
        return name != null && name.toLowerCase(Locale.ROOT).contains("survivor");
    }

    private static double readCpuPercent(boolean process) {
        if (OS_BEAN == null) return Double.NaN;
        double load;
        try {
            load = process ? OS_BEAN.getProcessCpuLoad() : OS_BEAN.getCpuLoad();
        } catch (RuntimeException ignored) {
            return Double.NaN;
        }
        if (!Double.isFinite(load) || load < 0.0D) return Double.NaN;
        return Math.max(0.0D, Math.min(100.0D, load * 100.0D));
    }

    private PressureTier classify(double heapPercent) {
        if (heapPercent >= criticalThresholdPercent) return PressureTier.CRITICAL;
        if (heapPercent >= highThresholdPercent) return PressureTier.HIGH;
        if (heapPercent >= mediumThresholdPercent) return PressureTier.MEDIUM;
        return PressureTier.LOW;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isMonitorRunning() {
        TaskHandle task = monitorTask;
        return enabled && !shutdown && task != null && !task.isCancelled();
    }

    public boolean isSweepRunning() {
        return sweepRunning.get();
    }

    public long getMonitorIntervalSeconds() {
        return monitorIntervalTicks / 20L;
    }

    public long getCacheCleanupIntervalSeconds() {
        return cacheCleanupIntervalNanos / 1_000_000_000L;
    }

    public PressureTier getPressureTier() {
        return pressureTier;
    }

    public long getTotalCacheEntriesRemoved() {
        return totalCacheEntriesRemoved.get();
    }

    public long getTotalChunkUnloadRequests() {
        return totalChunkUnloadRequests.get();
    }

    public long getTotalChunksUnloaded() {
        return totalChunksUnloaded.get();
    }

    public long getTotalMaintenancePasses() {
        return totalMaintenancePasses.get();
    }

    public long getTotalChunkInspectionPasses() {
        return totalChunkInspectionPasses.get();
    }

    public int getTrackedChunkCount() {
        return isFolia() ? trackedChunks.size() : idleObservedAtNanos.size();
    }

    public RamFixResult getLastResult() {
        return lastResult;
    }

    public MemorySnapshot getLastSnapshot() {
        return lastSnapshot;
    }

    public enum PressureTier {
        LOW,
        MEDIUM,
        HIGH,
        CRITICAL
    }

    public record MemorySnapshot(
            long heapUsedMb,
            long heapCommittedMb,
            long heapMaxMb,
            long nonHeapUsedMb,
            long directBufferUsedMb,
            double heapUsagePercent,
            PressureTier pressure,
            double processCpuPercent,
            double systemCpuPercent,
            long gcCollections,
            long gcTimeMs,
            long heapUsedBytes
    ) {
    }

    public record RamFixResult(
            long heapBeforeMb,
            long heapAfterMb,
            long heapMaxMb,
            double percentBefore,
            double percentAfter,
            double heapDeltaMb,
            int cacheEntriesRemoved,
            int chunkUnloadRequests,
            int chunksActuallyUnloaded,
            long durationMs
    ) {
    }

    private record ChunkKey(UUID worldId, int x, int z) {
    }

    private static final class TrackedChunk {
        final UUID worldId;
        final String worldName;
        final int x;
        final int z;
        volatile long lastActiveNanos;

        TrackedChunk(UUID worldId, String worldName, int x, int z, long lastActiveNanos) {
            this.worldId = worldId;
            this.worldName = worldName;
            this.x = x;
            this.z = z;
            this.lastActiveNanos = lastActiveNanos;
        }
    }

    private record SpawnChunk(int x, int z) {
    }

    private record PendingUnload(Sweep sweep, long requestedAtNanos) {
    }

    private record GcListenerRegistration(NotificationEmitter emitter, NotificationListener listener) {
    }

    private static final class Sweep {
        final long id = NEXT_SWEEP_ID.incrementAndGet();
        final boolean trimCaches;
        final boolean aggressiveTrim;
        final boolean inspectChunks;
        final MemorySnapshot before;
        final long startedAtNanos = System.nanoTime();
        final AtomicInteger cacheEntriesRemoved = new AtomicInteger();
        final AtomicInteger chunkUnloadRequests = new AtomicInteger();
        final AtomicInteger chunksActuallyUnloaded = new AtomicInteger();
        final AtomicInteger pendingRegionTasks = new AtomicInteger();
        final AtomicInteger totalScanned = new AtomicInteger();
        final AtomicInteger totalDispatched = new AtomicInteger();
        final AtomicBoolean dispatchComplete = new AtomicBoolean();
        final AtomicBoolean finishScheduled = new AtomicBoolean();
        final AtomicBoolean timedOut = new AtomicBoolean();
        final AtomicBoolean finished = new AtomicBoolean();
        volatile TaskHandle chunkSliceTask;
        volatile TaskHandle watchdogTask;

        Sweep(boolean trimCaches, boolean aggressiveTrim, boolean inspectChunks, MemorySnapshot before) {
            this.trimCaches = trimCaches;
            this.aggressiveTrim = aggressiveTrim;
            this.inspectChunks = inspectChunks;
            this.before = before;
        }
    }
}
