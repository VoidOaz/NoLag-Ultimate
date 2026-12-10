package me.nolag.modules.ramfixer;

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
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.event.world.WorldUnloadEvent;

import java.lang.management.BufferPoolMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class RamFixerModule implements Listener {

    private static final long MIB = 1024L * 1024L;
    private static final MemoryMXBean MEMORY_BEAN = ManagementFactory.getMemoryMXBean();
    private static final List<GarbageCollectorMXBean> GC_BEANS = ManagementFactory.getGarbageCollectorMXBeans();
    private static final List<BufferPoolMXBean> BUFFER_POOLS = ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class);
    private static final OperatingSystemMXBean OS_BEAN = ManagementFactory.getOperatingSystemMXBean()
            instanceof OperatingSystemMXBean extended ? extended : null;

    private static final int CHUNK_CHECKS_PER_TICK_SLICE = 24;
    private static final int CHUNK_SCAN_PER_TICK_SLICE = 128;
    private static final long SWEEP_WATCHDOG_TICKS = 30L * 20L;

    private final NoLag plugin;
    private final SchedulerAdapter scheduler;

    private final Map<ChunkKey, TrackedChunk> trackedChunks = new ConcurrentHashMap<>();
    private final Map<UUID, SpawnChunk> worldSpawnChunks = new ConcurrentHashMap<>();

    private volatile Iterator<TrackedChunk> chunkScanCursor = Collections.emptyIterator();
    private final Map<ChunkKey, PendingUnload> pendingUnloadSweeps = new ConcurrentHashMap<>();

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

    private volatile TaskHandle monitorTask;
    private volatile TaskHandle seedTask;
    private final Deque<ChunkKey> pendingSeedChunks = new ConcurrentLinkedDeque<>();
    private volatile long lastCacheMaintenanceAtNanos = Long.MIN_VALUE;
    private volatile long lastChunkInspectionAtNanos = Long.MIN_VALUE;
    private volatile PressureTier pressureTier = PressureTier.LOW;
    private volatile MemorySnapshot lastSnapshot;
    private volatile Sweep activeSweep;
    private volatile RamFixResult lastResult;
    private volatile boolean debugMode;
    private volatile boolean shutdown;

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

        if (!enabled) {
            cancelMonitorTask();
            clearRuntimeState();
        } else if ((!wasRunning || previousInterval != monitorIntervalTicks) && !shutdown) {
            start();
        }
    }

    private void loadConfiguration() {
        var config = plugin.getConfig();
        enabled = config.getBoolean("features.ram-fixer.enabled", true);
        debugMode = config.getBoolean("settings.debug", false);

        long intervalSeconds = clampLong(
                config.getLong("features.ram-fixer.monitor-interval-seconds", 10L), 5L, 120L);
        monitorIntervalTicks = intervalSeconds * 20L;
        cacheCleanupIntervalNanos = clampLong(
                config.getLong("features.ram-fixer.cache-cleanup-interval-seconds", 30L), 10L, 600L)
                * 1_000_000_000L;

        mediumThresholdPercent = clampDouble(
                config.getDouble("features.ram-fixer.medium-threshold-percent", 70.0D), 40.0D, 90.0D);
        highThresholdPercent = Math.max(mediumThresholdPercent + 1.0D,
                clampDouble(config.getDouble("features.ram-fixer.high-threshold-percent", 82.0D), 50.0D, 96.0D));
        criticalThresholdPercent = Math.max(highThresholdPercent + 1.0D,
                clampDouble(config.getDouble("features.ram-fixer.critical-threshold-percent", 90.0D), 60.0D, 99.0D));

        chunkCleanupCooldownNanos = clampLong(
                config.getLong("features.ram-fixer.auto-sweep-cooldown-seconds", 120L), 30L, 3_600L)
                * 1_000_000_000L;
        minChunkIdleNanos = clampLong(
                config.getLong("features.ram-fixer.minimum-chunk-idle-seconds", 180L), 30L, 7_200L)
                * 1_000_000_000L;
        maxChunkChecksPerSweep = (int) clampLong(
                config.getLong("features.ram-fixer.max-chunk-checks-per-sweep", 256L), 16L, 2_048L);
        maxTrackedChunks = (int) clampLong(
                config.getLong("features.ram-fixer.max-tracked-chunks", 20_000L), 1_024L, 100_000L);
        spawnProtectionRadiusChunks = (int) clampLong(
                config.getLong("features.ram-fixer.protect-spawn-radius-chunks", 8L), 0L, 64L);
    }

    public synchronized void start() {
        cancelMonitorTask();
        clearRuntimeState();
        shutdown = false;
        if (!enabled) {
            lastSnapshot = getSnapshot();
            pressureTier = lastSnapshot.pressure();
            plugin.getLogger().info("[RamFixer] Disabled by configuration.");
            return;
        }

        if (scheduler.isFolia()) {
            TaskHandle spawnTask = scheduler.runGlobal(this::captureLoadedWorldSpawns);
            if (spawnTask == null || spawnTask.isCancelled()) {
                plugin.getLogger().warning("[RamFixer] Could not snapshot world spawn metadata; chunk unloads will remain protected until it is available.");
            }
        } else {
            captureLoadedWorldSpawns();
            startIncrementalSeed();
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
                + (scheduler.isFolia() ? "Folia region-safe" : "Paper synchronous")
                + ", monitorInterval=" + (monitorIntervalTicks / 20L) + "s"
                + ", cacheInterval=" + (cacheCleanupIntervalNanos / 1_000_000_000L) + "s"
                + ", trackedChunks=" + trackedChunks.size() + ".");
    }

    public synchronized void stop() {
        shutdown = true;
        cancelMonitorTask();
        clearRuntimeState();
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
        sweepRunning.set(false);
        pendingUnloadSweeps.clear();
        pendingSeedChunks.clear();
        trackedChunks.clear();
        worldSpawnChunks.clear();
        chunkScanCursor = Collections.emptyIterator();
    }

    private void cancelMonitorTask() {
        TaskHandle task = monitorTask;
        monitorTask = null;
        if (task != null && !task.isCancelled()) {
            task.cancel();
        }
        TaskHandle seed = seedTask;
        seedTask = null;
        if (seed != null && !seed.isCancelled()) {
            seed.cancel();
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
        pendingSeedChunks.clear();
        Set<ChunkKey> queued = new HashSet<>();
        for (World world : Bukkit.getWorlds()) {
            if (queued.size() >= maxTrackedChunks) {
                break;
            }
            enqueueWorldSeedCoords(world, queued);
        }
        if (pendingSeedChunks.isEmpty()) {
            return;
        }
        seedTask = scheduler.runGlobalTimer(this::stepIncrementalSeed, 1L, 1L);
        if (seedTask == null || seedTask.isCancelled()) {
            seedTask = null;
            pendingSeedChunks.clear();
        }
    }

    private void enqueueWorldSeedCoords(World world, Set<ChunkKey> seen) {
        if (world == null) {
            return;
        }
        UUID worldId = world.getUID();
        SpawnChunk spawn = worldSpawnChunks.get(worldId);
        int spawnRadius = Math.max(4, Math.min(16, spawnProtectionRadiusChunks + 2));
        if (spawn != null) {
            for (int dx = -spawnRadius; dx <= spawnRadius; dx++) {
                for (int dz = -spawnRadius; dz <= spawnRadius; dz++) {
                    if (seen.size() >= maxTrackedChunks) {
                        return;
                    }
                    ChunkKey key = new ChunkKey(worldId, spawn.x + dx, spawn.z + dz);
                    if (seen.add(key)) {
                        pendingSeedChunks.addLast(key);
                    }
                }
            }
        }
        int viewRadius = Math.max(2, Math.min(16, world.getViewDistance()));
        for (Player player : world.getPlayers()) {
            Location loc = player.getLocation();
            int pcx = loc.getBlockX() >> 4;
            int pcz = loc.getBlockZ() >> 4;
            for (int dx = -viewRadius; dx <= viewRadius; dx++) {
                for (int dz = -viewRadius; dz <= viewRadius; dz++) {
                    if (seen.size() >= maxTrackedChunks) {
                        return;
                    }
                    ChunkKey key = new ChunkKey(worldId, pcx + dx, pcz + dz);
                    if (seen.add(key)) {
                        pendingSeedChunks.addLast(key);
                    }
                }
            }
        }
    }

    private void stepIncrementalSeed() {
        if (shutdown || !enabled || pendingSeedChunks.isEmpty() || trackedChunks.size() >= maxTrackedChunks) {
            pendingSeedChunks.clear();
            TaskHandle task = seedTask;
            seedTask = null;
            if (task != null && !task.isCancelled()) {
                task.cancel();
            }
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
            if (world == null || !world.isChunkLoaded(key.x, key.z)) {
                continue;
            }
            TrackedChunk entry = new TrackedChunk(world, key.worldId, world.getName(), key.x, key.z, now);
            putTrackedIfAbsent(key, entry);
        }
        if (pendingSeedChunks.isEmpty() || trackedChunks.size() >= maxTrackedChunks) {
            pendingSeedChunks.clear();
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
        Chunk chunk = event.getChunk();
        World world = chunk.getWorld();
        ChunkKey key = new ChunkKey(world.getUID(), chunk.getX(), chunk.getZ());
        pendingUnloadSweeps.remove(key);

        TrackedChunk entry = new TrackedChunk(world, world.getUID(), world.getName(), chunk.getX(), chunk.getZ(),
                System.nanoTime());
        upsertTrackedChunk(key, entry);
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
        if (trackedChunks.isEmpty() && pendingUnloadSweeps.isEmpty()) {
            return;
        }
        Chunk chunk = event.getChunk();
        ChunkKey key = new ChunkKey(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ());
        trackedChunks.remove(key);
        PendingUnload pending = pendingUnloadSweeps.remove(key);
        if (pending != null) {
            totalChunksUnloaded.incrementAndGet();
            Sweep sweep = activeSweep;
            if (sweep != null && sweep.id.equals(pending.sweepId) && !sweep.finished.get()) {
                sweep.chunksActuallyUnloaded.incrementAndGet();
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldLoad(WorldLoadEvent event) {
        World world = event.getWorld();
        if (scheduler.isFolia()) {
            scheduler.runGlobal(() -> captureWorldSpawn(world));
        } else {
            captureWorldSpawn(world);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        UUID worldId = event.getWorld().getUID();
        trackedChunks.keySet().removeIf(key -> key.worldId.equals(worldId));
        pendingUnloadSweeps.keySet().removeIf(key -> key.worldId.equals(worldId));
        worldSpawnChunks.remove(worldId);

    }

    private void expireOldPendingUnloadMarkers() {
        if (pendingUnloadSweeps.isEmpty()) {
            return;
        }
        long now = System.nanoTime();
        pendingUnloadSweeps.forEach((key, pending) -> {
            if (now - pending.requestedAtNanos >= 120_000_000_000L) {
                pendingUnloadSweeps.remove(key, pending);
            }
        });
    }

    private void heartbeatAsync() {
        if (!enabled || shutdown
                || (plugin.getWorldModule() != null && plugin.getWorldModule().shouldPauseBackgroundWork())) {
            return;
        }

        expireOldPendingUnloadMarkers();
        MemorySnapshot snapshot = getSnapshot();
        lastSnapshot = snapshot;
        PressureTier tier = classify(snapshot.heapUsagePercent());
        pressureTier = tier;

        if (sweepRunning.get()) return;

        long now = System.nanoTime();
        boolean cacheMaintenanceDue = lastCacheMaintenanceAtNanos == Long.MIN_VALUE
                || now - lastCacheMaintenanceAtNanos >= cacheCleanupIntervalNanos;
        boolean chunkInspectionDue = tier.ordinal() >= PressureTier.HIGH.ordinal()
                && (lastChunkInspectionAtNanos == Long.MIN_VALUE
                || now - lastChunkInspectionAtNanos >= chunkCleanupCooldownNanos);

        if (!cacheMaintenanceDue && !chunkInspectionDue) return;

        startBackgroundMaintenance(cacheMaintenanceDue, chunkInspectionDue, snapshot);
    }

    private boolean startBackgroundMaintenance(boolean trimCaches, boolean inspectChunks, MemorySnapshot before) {
        if (!enabled || shutdown || !sweepRunning.compareAndSet(false, true)) return false;

        Sweep sweep = new Sweep(trimCaches, inspectChunks, before);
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
            return false;
        }
        return true;
    }

    private void timeoutSweep(Sweep sweep) {
        if (activeSweep != sweep || sweep.finished.get()) {
            return;
        }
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

        boolean scheduledContinuation = false;
        try {
            if (sweep.trimCaches) {
                int removed = trimSafeCaches();
                sweep.cacheEntriesRemoved.set(removed);
                totalCacheEntriesRemoved.addAndGet(removed);
                totalMaintenancePasses.incrementAndGet();
            }

            if (sweep.inspectChunks) {
                totalChunkInspectionPasses.incrementAndGet();
                scheduledContinuation = true;
                if (sweep.trimCaches) {
                    scheduleNextChunkSlice(sweep);
                } else {
                    runChunkCheckSlice(sweep);
                }
            } else {
                scheduledContinuation = true;
                sweep.dispatchComplete.set(true);
                maybeScheduleFinish(sweep);
            }
        } catch (Throwable throwable) {
            plugin.getLogger().warning("[RamFixer] Background maintenance failed: "
                    + throwable.getClass().getSimpleName()
                    + (throwable.getMessage() == null ? "" : " - " + throwable.getMessage()));
            sweep.dispatchComplete.set(true);
            maybeScheduleFinish(sweep);
            scheduledContinuation = true;
            if (throwable instanceof Error error) {
                throw error;
            }
        } finally {
            if (!scheduledContinuation && !sweep.finished.get()) {
                finishSweep(sweep);
            }
        }
    }

    private int trimSafeCaches() {
        return plugin.trimModuleCaches();
    }

    private void scheduleNextChunkSlice(Sweep sweep) {
        if (shutdown || !enabled || sweep.finished.get() || activeSweep != sweep) {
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
            TrackedChunk tracked = nextTrackedChunk();
            if (tracked == null) {
                exhaustedCursor = true;
                break;
            }
            scannedThisSlice++;
            sweep.totalScanned.incrementAndGet();

            ChunkKey key = new ChunkKey(tracked.worldId, tracked.x, tracked.z);
            if (trackedChunks.get(key) != tracked) continue;
            if (now - tracked.loadedAtNanos < minChunkIdleNanos) continue;

            if (tracked.world == null || Bukkit.getWorld(tracked.worldId) != tracked.world) {
                trackedChunks.remove(key, tracked);
                continue;
            }
            dispatchedThisSlice++;
            sweep.totalDispatched.incrementAndGet();
            if (scheduler.isFolia()) {
                sweep.pendingRegionTasks.incrementAndGet();
                Location regionAnchor = new Location(tracked.world, (tracked.x << 4) + 8.0D, 0.0D,
                        (tracked.z << 4) + 8.0D);
                TaskHandle task = scheduler.runRegion(regionAnchor, () -> {
                    try {
                        inspectChunkCandidate(sweep, tracked);
                    } finally {
                        if (sweep.pendingRegionTasks.decrementAndGet() == 0) {
                            maybeScheduleFinish(sweep);
                        }
                    }
                });
                if (task == null || task.isCancelled()) {
                    if (sweep.pendingRegionTasks.decrementAndGet() == 0) {
                        maybeScheduleFinish(sweep);
                    }
                }
            } else {
                inspectChunkCandidate(sweep, tracked);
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

    static int nextSliceBudget(int remainingBudget, int perTickLimit) {
        if (remainingBudget <= 0 || perTickLimit <= 0) {
            return 0;
        }
        return Math.min(remainingBudget, perTickLimit);
    }

    private synchronized TrackedChunk nextTrackedChunk() {
        if (!chunkScanCursor.hasNext()) {
            chunkScanCursor = trackedChunks.values().iterator();
        }
        return chunkScanCursor.hasNext() ? chunkScanCursor.next() : null;
    }

    private void inspectChunkCandidate(Sweep sweep, TrackedChunk tracked) {
        if (sweep.finished.get() || shutdown
                || (plugin.getWorldModule() != null && plugin.getWorldModule().shouldPauseBackgroundWork())) return;

        ChunkKey key = new ChunkKey(tracked.worldId, tracked.x, tracked.z);
        if (trackedChunks.get(key) != tracked) return;

        try {
            World world = tracked.world;
            if (!world.isChunkLoaded(tracked.x, tracked.z)) {
                trackedChunks.remove(key, tracked);
                return;
            }
            if (world.isChunkForceLoaded(tracked.x, tracked.z)) return;
            if (isChunkInUse(world, tracked.x, tracked.z)) return;
            if (!world.getPluginChunkTickets(tracked.x, tracked.z).isEmpty()) return;
            if (isNearWorldSpawn(tracked)) return;

            PendingUnload pending = new PendingUnload(sweep.id, System.nanoTime());
            if (pendingUnloadSweeps.putIfAbsent(key, pending) != null) return;
            if (world.unloadChunkRequest(tracked.x, tracked.z)) {
                sweep.chunkUnloadRequests.incrementAndGet();
                totalChunkUnloadRequests.incrementAndGet();
            } else {
                pendingUnloadSweeps.remove(key, pending);
            }
        } catch (RuntimeException throwable) {
            PendingUnload pending = pendingUnloadSweeps.get(key);
            if (pending != null && pending.sweepId.equals(sweep.id)) {
                pendingUnloadSweeps.remove(key, pending);
            }
            if (debugMode) {
                plugin.getLogger().warning("[RamFixer] Skipped chunk " + tracked.x + "," + tracked.z + " in "
                        + tracked.worldName + ": " + throwable.getClass().getSimpleName());
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static boolean isChunkInUse(World world, int chunkX, int chunkZ) {
        return world.isChunkInUse(chunkX, chunkZ);
    }

    private boolean isNearWorldSpawn(TrackedChunk tracked) {
        if (spawnProtectionRadiusChunks <= 0) return false;
        SpawnChunk spawn = worldSpawnChunks.get(tracked.worldId);

        if (spawn == null) return true;
        return Math.abs(tracked.x - spawn.x) <= spawnProtectionRadiusChunks
                && Math.abs(tracked.z - spawn.z) <= spawnProtectionRadiusChunks;
    }

    private void maybeScheduleFinish(Sweep sweep) {
        if (!sweep.dispatchComplete.get() || sweep.pendingRegionTasks.get() > 0
                || !sweep.finishScheduled.compareAndSet(false, true)) {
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
        TaskHandle watchdog = sweep.watchdogTask;
        sweep.watchdogTask = null;
        if (watchdog != null && !watchdog.isCancelled()) {
            watchdog.cancel();
        }

        Runnable finalizeAsync = () -> recordSweepResult(sweep, getSnapshot());
        TaskHandle asyncHandle = scheduler.runAsync(finalizeAsync);
        if (asyncHandle == null || asyncHandle.isCancelled()) {
            finalizeAsync.run();
        }
    }

    private void recordSweepResult(Sweep sweep, MemorySnapshot after) {
        double heapDelta = (after.heapUsedBytes() - sweep.before.heapUsedBytes()) / (double) MIB;
        long durationMs = Math.max(0L, (System.nanoTime() - sweep.startedAtNanos) / 1_000_000L);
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

        lastResult = result;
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
        double percent = maxBytes > 0L ? Math.min(100.0D, usedBytes * 100.0D / maxBytes) : 0.0D;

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
                percent,
                classify(percent),
                processCpu,
                systemCpu,
                gcCount,
                gcTimeMs,
                usedBytes
        );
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
        return trackedChunks.size();
    }

    public RamFixResult getLastResult() {
        return lastResult;
    }

    public MemorySnapshot getLastSnapshot() {
        return lastSnapshot;
    }

    private static long clampLong(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    private static double clampDouble(double value, double min, double max) {
        if (!Double.isFinite(value)) return min;
        return Math.max(min, Math.min(max, value));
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

    private record TrackedChunk(World world, UUID worldId, String worldName, int x, int z,
                                long loadedAtNanos) {
    }

    private record SpawnChunk(int x, int z) {
    }

    private record PendingUnload(UUID sweepId, long requestedAtNanos) {
    }

    private static final class Sweep {
        final UUID id = UUID.randomUUID();
        final boolean trimCaches;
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
        final AtomicBoolean finished = new AtomicBoolean();
        volatile TaskHandle chunkSliceTask;
        volatile TaskHandle watchdogTask;

        Sweep(boolean trimCaches, boolean inspectChunks, MemorySnapshot before) {
            this.trimCaches = trimCaches;
            this.inspectChunks = inspectChunks;
            this.before = before;
        }
    }
}
