package me.nolag.modules.physics;

import me.nolag.NoLag;
import me.nolag.config.FeatureFlags;
import me.nolag.performance.PerformanceImpactAnalyzer;
import me.nolag.platform.PlatformDetector;
import me.nolag.platform.SchedulerAdapter;
import me.nolag.platform.SchedulerAdapter.TaskHandle;
import me.nolag.util.FeatureGuard;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.BlockRedstoneEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.world.WorldUnloadEvent;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

public final class PhysicsOptimizationModule implements Listener {

    private static final int MAX_TRACKED_REDSTONE_BLOCKS = 50_000;
    private static final int SHARD_COUNT = 16;
    private static final int SHARD_MASK = SHARD_COUNT - 1;
    private static final int EXPIRY_RING_BUCKETS = 16;
    private static final long EXPIRY_BUCKET_NANOS = 250_000_000L;
    private static final long DEBUG_LOG_INTERVAL_NANOS = 5_000_000_000L;
    private static final long ACTIVITY_WINDOW_NANOS = 2_000_000_000L;
    private static final long EXPIRATION_NANOS = 2_000_000_000L;
    private static final long SWEEP_BUDGET_NANOS = 1_000_000L;
    private static final long PRUNE_PERIOD_TICKS = 5L;
    private static final int MIN_OSCILLATION_BUCKETS = 3;
    private static final double HYSTERESIS_TPS = 3.0D;
    private static final double MAX_FREEZE_TPS = 19.0D;
    private static final double MAX_EXIT_TPS = 19.5D;
    private static final double RECENT_TICK_ENTRY_MS = 100.0D;
    private static final long MAX_THROTTLE_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(30L);
    private static final long THROTTLE_REENTRY_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(2L);
    private static final long BYPASS_GRACE_NANOS = TimeUnit.SECONDS.toNanos(10L);
    private static final int MAX_RECOVERY_BLOCKS_PER_WORLD = 4_096;
    private static final int RECOVERY_SLICE_LIMIT = 256;
    private static final int RECOVERY_TICK_SLICE_BLOCKS = 64;
    private static final int DEFAULT_MAX_REDSTONE_UPDATES = 400;

    private final NoLag plugin;
    private final Map<UUID, WorldRedstoneState> worldStates = new ConcurrentHashMap<>();
    private final FeatureGuard featureGuard = new FeatureGuard("nolag.physics.bypass", BYPASS_GRACE_NANOS);
    private final AtomicInteger trackedRedstoneBlocks = new AtomicInteger();
    private final AtomicInteger worldPruneCursor = new AtomicInteger();
    private final LongAdder suppressedUpdates = new LongAdder();
    private final LongAdder observationOnlyUpdates = new LongAdder();
    private final LongAdder recoveredUpdates = new LongAdder();
    private final AtomicLong lastDebugLogNanos = new AtomicLong();
    private final AtomicBoolean schedulerWarningLogged = new AtomicBoolean();
    private final AtomicBoolean foliaWarningLogged = new AtomicBoolean();
    private final AtomicBoolean throttleWindowActive = new AtomicBoolean();
    private final List<UUID> worldIdPruneBuffer = new ArrayList<>();

    private volatile Settings settings;
    private volatile TaskHandle resetTask;
    private volatile boolean stopped = true;
    private volatile long throttleOpenedAtNanos = Long.MIN_VALUE;
    private volatile long throttleCooldownUntilNanos = Long.MIN_VALUE;

    public PhysicsOptimizationModule(NoLag plugin) {
        this.plugin = plugin;
        reload();
    }

    public void reload() {
        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        if (Bukkit.getServer() != null && !Bukkit.isPrimaryThread()
                && scheduler != null && !PlatformDetector.isFolia(scheduler)) {
            scheduler.runGlobal(this::applyReloadedSettings);
            return;
        }
        applyReloadedSettings();
    }

    private synchronized void applyReloadedSettings() {
        var config = plugin.getConfig();
        Settings next = Settings.load(config);
        this.settings = next;
        featureGuard.configure(next.whitelistedWorlds(), next.bypassPermission());
        boolean folia = PlatformDetector.isFolia(plugin.getSchedulerAdapter());
        if (!next.enabled() || folia) {
            this.stopped = true;
            stopResetTask();
            clearActivity();
            if (folia && next.enabled() && foliaWarningLogged.compareAndSet(false, true)) {
                plugin.getLogger().warning("[Physics] PhysicsOptimization is disabled on Folia because global TPS throttling is unsupported across independent regions.");
            }
            return;
        }
        this.stopped = false;
        startResetTaskIfNeeded();
    }

    private synchronized void startResetTaskIfNeeded() {
        if (resetTask != null && !resetTask.isCancelled()) {
            return;
        }
        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        if (scheduler == null) {
            if (schedulerWarningLogged.compareAndSet(false, true)) {
                plugin.getLogger().warning("[Physics] Scheduler adapter is unavailable; "
                        + "redstone activity pruning is disabled until the next reload.");
            }
            return;
        }
        resetTask = scheduler.runGlobalTimer(this::pruneExpiredActivity, PRUNE_PERIOD_TICKS, PRUNE_PERIOD_TICKS);
        if (resetTask == null || resetTask.isCancelled()) {
            resetTask = null;
            if (schedulerWarningLogged.compareAndSet(false, true)) {
                plugin.getLogger().warning("[Physics] Activity pruning task could not be scheduled; "
                        + "the tracked-block cache will not expire automatically.");
            }
        }
    }

    private synchronized void stopResetTask() {
        if (resetTask != null) {
            resetTask.cancel();
            resetTask = null;
        }
    }

    public void stop() {
        this.stopped = true;
        stopResetTask();
        clearActivity();
        schedulerWarningLogged.set(false);
    }

    private void clearActivity() {
        worldStates.clear();
        featureGuard.clear();
        trackedRedstoneBlocks.set(0);
        worldPruneCursor.set(0);
        throttleWindowActive.set(false);
        throttleOpenedAtNanos = Long.MIN_VALUE;
        throttleCooldownUntilNanos = Long.MIN_VALUE;
        synchronized (worldIdPruneBuffer) {
            worldIdPruneBuffer.clear();
        }
    }

    private void pruneExpiredActivity() {
        if (stopped) {
            return;
        }
        Settings current = settings;
        if (current == null || !current.enabled()) {
            return;
        }
        long now = System.nanoTime();
        long deadline = now + SWEEP_BUDGET_NANOS;
        featureGuard.pruneExpiredBypasses(now);

        if (throttleWindowActive.get()) {
            long opened = throttleOpenedAtNanos;
            if (opened != Long.MIN_VALUE && now - opened >= MAX_THROTTLE_WINDOW_NANOS) {
                closeThrottleWindow(now, true);
            }
        }

        int totalRemoved;
        synchronized (worldIdPruneBuffer) {
            totalRemoved = pruneStatesWithBudget(
                    worldStates, worldPruneCursor, worldIdPruneBuffer, now, EXPIRATION_NANOS, deadline);
        }
        if (totalRemoved > 0) {
            final int delta = totalRemoved;
            trackedRedstoneBlocks.updateAndGet(v -> Math.max(0, v - delta));
        }
    }

    static int pruneStatesWithBudget(Map<UUID, WorldRedstoneState> states,
                                     AtomicInteger cursor,
                                     long nowNanos,
                                     long expirationNanos,
                                     long deadlineNanos) {
        if (states == null || states.isEmpty()) {
            return 0;
        }
        return pruneStatesWithBudget(
                states, cursor, new ArrayList<>(states.size()), nowNanos, expirationNanos, deadlineNanos);
    }

    static int pruneStatesWithBudget(Map<UUID, WorldRedstoneState> states,
                                     AtomicInteger cursor,
                                     List<UUID> worldIdsBuffer,
                                     long nowNanos,
                                     long expirationNanos,
                                     long deadlineNanos) {
        if (states == null || states.isEmpty()) {
            return 0;
        }
        if (states.size() == 1) {
            Map.Entry<UUID, WorldRedstoneState> single = states.entrySet().iterator().next();
            WorldRedstoneState state = single.getValue();
            cursor.set(0);
            return state == null ? 0 : state.pruneExpired(nowNanos, expirationNanos, deadlineNanos);
        }
        worldIdsBuffer.clear();
        worldIdsBuffer.addAll(states.keySet());
        int count = worldIdsBuffer.size();
        if (count == 0) {
            return 0;
        }
        if (count > 1) {
            worldIdsBuffer.sort(UUID::compareTo);
        }
        int start = Math.floorMod(cursor.get(), count);
        int visited = 0;
        int removed = 0;
        for (int i = 0; i < count; i++) {
            if (visited > 0 && System.nanoTime() > deadlineNanos) {
                break;
            }
            UUID worldId = worldIdsBuffer.get((start + i) % count);
            WorldRedstoneState state = states.get(worldId);
            visited++;
            if (state != null) {
                removed += state.pruneExpired(nowNanos, expirationNanos, deadlineNanos);
            }
        }
        worldIdsBuffer.clear();
        cursor.set((start + visited) % count);
        return removed;
    }

    static boolean nextThrottleState(boolean active, double tps, double maxRecentTickMs,
                                     double enterTps, double exitTps) {
        if (active) {
            if (!Double.isFinite(tps)) {
                return false;
            }
            return tps < exitTps;
        }
        if (Double.isFinite(maxRecentTickMs) && maxRecentTickMs >= RECENT_TICK_ENTRY_MS) {
            return true;
        }
        return Double.isFinite(tps) && tps < enterTps;
    }

    static boolean nextThrottleState(boolean active, double tps, double maxRecentTickMs,
                                     double enterTps, double exitTps,
                                     long openedAtNanos, long nowNanos, long maxDurationNanos,
                                     long reentryCooldownUntilNanos) {
        if (active) {
            if (openedAtNanos != Long.MIN_VALUE && maxDurationNanos > 0L
                    && nowNanos - openedAtNanos >= maxDurationNanos) {
                return false;
            }
            if (!Double.isFinite(tps)) {
                return false;
            }
            return tps < exitTps;
        }
        if (reentryCooldownUntilNanos != Long.MIN_VALUE && nowNanos - reentryCooldownUntilNanos < 0L) {
            return false;
        }
        return nextThrottleState(false, tps, maxRecentTickMs, enterTps, exitTps);
    }

    static boolean shouldSuppressUpdate(int oldCurrent, int newCurrent, int updateCount, int maximumUpdates) {
        return newCurrent > oldCurrent && updateCount > maximumUpdates;
    }

    static boolean shouldSuppressUpdate(int oldCurrent, int newCurrent, int updateCount,
                                        int maximumUpdates, int activeBuckets) {
        return newCurrent > oldCurrent
                && updateCount > maximumUpdates
                && activeBuckets >= MIN_OSCILLATION_BUCKETS;
    }

    static int suppressedCurrent(int oldCurrent, int newCurrent) {
        if (newCurrent > oldCurrent) {
            return oldCurrent;
        }
        return newCurrent;
    }

    private static double finiteClamp(double value, double fallback, double min, double max) {
        if (!Double.isFinite(value)) {
            value = fallback;
        }
        return Math.max(min, Math.min(max, value));
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onRedstone(BlockRedstoneEvent event) {
        if (stopped) {
            return;
        }
        Settings cfg = settings;
        if (cfg == null || !cfg.enabled() || event.getNewCurrent() <= event.getOldCurrent()
                || (plugin.getWorldModule() != null && plugin.getWorldModule().shouldSuppressTransientTpsActions())) {
            return;
        }

        if (plugin.getTPSMonitor() == null) {
            return;
        }

        long now = System.nanoTime();
        double currentTps = plugin.getTPSMonitor().getTPS();
        double maxRecentTickMs = plugin.getTPSMonitor().getMaxRecentTickMs();
        boolean wasActive = throttleWindowActive.get();
        boolean throttleActive = nextThrottleState(
                wasActive, currentTps, maxRecentTickMs,
                cfg.physicsFreezeTps(), cfg.exitTps(),
                throttleOpenedAtNanos, now, MAX_THROTTLE_WINDOW_NANOS, throttleCooldownUntilNanos);

        if (throttleActive != wasActive) {
            if (throttleActive) {
                if (throttleWindowActive.compareAndSet(false, true)) {
                    throttleOpenedAtNanos = now;
                }
            } else {
                boolean forcedDuration = throttleOpenedAtNanos != Long.MIN_VALUE
                        && now - throttleOpenedAtNanos >= MAX_THROTTLE_WINDOW_NANOS;
                closeThrottleWindow(now, forcedDuration);
            }
        }
        if (!throttleActive) {
            return;
        }

        Block block = event.getBlock();
        World world = block.getWorld();
        if (featureGuard.isWorldWhitelisted(world)) {
            return;
        }
        UUID worldId = world.getUID();
        int blockX = block.getX();
        int blockY = block.getY();
        int blockZ = block.getZ();
        if (featureGuard.isChunkBypassed(worldId, blockX >> 4, blockZ >> 4, now)) {
            return;
        }

        PerformanceImpactAnalyzer analyzer = plugin.getPerformanceAnalyzer();
        boolean recordPerformance = analyzer != null && analyzer.isEnabled();
        long startNanos = recordPerformance ? System.nanoTime() : 0L;
        try {
            WorldRedstoneState worldState = getOrCreateWorldState(world, worldId);
            long packedBlock = packBlock(blockX, blockY, blockZ);
            long packedSample = worldState.recordActivity(
                    packedBlock, now, ACTIVITY_WINDOW_NANOS, cfg.maxRedstoneUpdates(),
                    trackedRedstoneBlocks);
            if (!shouldSuppressUpdate(event.getOldCurrent(), event.getNewCurrent(),
                    sampleUpdateCount(packedSample), cfg.maxRedstoneUpdates(), sampleActiveBuckets(packedSample))) {
                return;
            }

            boolean throttled = cfg.hardRedstoneThrottle();
            if (throttled) {
                suppressedUpdates.increment();
                int suppressed = suppressedCurrent(event.getOldCurrent(), event.getNewCurrent());
                event.setNewCurrent(suppressed);
                worldState.enqueueRecovery(packedBlock);
            } else {
                observationOnlyUpdates.increment();
            }
            logThrottleEvent(block, throttled);
        } finally {
            if (recordPerformance) {
                analyzer.record("Redstone", System.nanoTime() - startNanos, 1);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBypassBlockPlace(BlockPlaceEvent event) {
        if (stopped || !isEnabled()) {
            return;
        }
        if (!featureGuard.hasBypass(event.getPlayer())) {
            return;
        }
        Block block = event.getBlockPlaced();
        featureGuard.markChunkBypass(block.getWorld().getUID(),
                block.getX() >> 4, block.getZ() >> 4, System.nanoTime());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBypassInteract(PlayerInteractEvent event) {
        if (stopped || !isEnabled()) {
            return;
        }
        Block clicked = event.getClickedBlock();
        if (clicked == null || !featureGuard.hasBypass(event.getPlayer())) {
            return;
        }
        featureGuard.markChunkBypass(clicked.getWorld().getUID(),
                clicked.getX() >> 4, clicked.getZ() >> 4, System.nanoTime());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        World world = event.getWorld();
        featureGuard.onWorldUnload(world);
        WorldRedstoneState removed = worldStates.remove(world.getUID());
        if (removed != null) {
            int remainingEntries = removed.clearAll();
            if (remainingEntries > 0) {
                trackedRedstoneBlocks.updateAndGet(v -> Math.max(0, v - remainingEntries));
            }
        }
    }

    private void closeThrottleWindow(long nowNanos, boolean forcedTimeout) {
        if (throttleWindowActive.compareAndSet(true, false)) {
            throttleOpenedAtNanos = Long.MIN_VALUE;
            if (forcedTimeout) {
                throttleCooldownUntilNanos = nowNanos + THROTTLE_REENTRY_COOLDOWN_NANOS;
            }
            scheduleRecoveryFlush(RECOVERY_SLICE_LIMIT);
        }
    }

    public int restoreThrottledBlocks() {
        return scheduleRecoveryFlush(MAX_RECOVERY_BLOCKS_PER_WORLD);
    }

    private int scheduleRecoveryFlush(int maxPerWorld) {
        if (stopped) {
            return 0;
        }
        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        int scheduled = 0;
        for (Map.Entry<UUID, WorldRedstoneState> entry : worldStates.entrySet()) {
            World world = Bukkit.getWorld(entry.getKey());
            if (world == null) {
                entry.getValue().clearRecoveryQueue();
                continue;
            }
            long[] rawBatch = entry.getValue().drainRecoveryBatch(maxPerWorld);
            if (rawBatch.length == 0) {
                continue;
            }
            long[] blocks = filterValidHeightBlocks(world, rawBatch);
            if (blocks.length == 0) {
                continue;
            }
            if (scheduler == null) {
                if (isPrimaryServerThread()) {
                    for (long packed : blocks) {
                        triggerBlockPhysics(world, blockX(packed), blockY(packed), blockZ(packed));
                    }
                    scheduled += blocks.length;
                }
                continue;
            }
            if (!scheduler.isFolia()) {
                TaskHandle handle = scheduler.runGlobal(() -> runRecoverySliceGlobal(world, blocks, 0));
                if (handle != null && !handle.isCancelled()) {
                    scheduled += blocks.length;
                }
                continue;
            }
            Map<Long, long[]> grouped = groupBlocksByChunk(blocks);
            for (long[] chunkBlocks : grouped.values()) {
                long first = chunkBlocks[0];
                Location anchor = new Location(world, blockX(first), blockY(first), blockZ(first));
                TaskHandle handle = scheduler.runRegion(anchor,
                        () -> runRecoverySliceRegion(world, anchor, chunkBlocks, 0));
                if (handle != null && !handle.isCancelled()) {
                    scheduled += chunkBlocks.length;
                }
            }
        }
        return scheduled;
    }

    private void runRecoverySliceGlobal(World world, long[] blocks, int offset) {
        if (stopped || offset >= blocks.length) {
            return;
        }
        int end = Math.min(blocks.length, offset + RECOVERY_TICK_SLICE_BLOCKS);
        for (int i = offset; i < end; i++) {
            long packed = blocks[i];
            triggerBlockPhysics(world, blockX(packed), blockY(packed), blockZ(packed));
        }
        if (end < blocks.length && !stopped) {
            SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
            if (scheduler != null) {
                scheduler.runGlobalLater(() -> runRecoverySliceGlobal(world, blocks, end), 1L);
            }
        }
    }

    private void runRecoverySliceRegion(World world, Location anchor, long[] chunkBlocks, int offset) {
        if (stopped || offset >= chunkBlocks.length) {
            return;
        }
        int end = Math.min(chunkBlocks.length, offset + RECOVERY_TICK_SLICE_BLOCKS);
        for (int i = offset; i < end; i++) {
            long packed = chunkBlocks[i];
            triggerBlockPhysics(world, blockX(packed), blockY(packed), blockZ(packed));
        }
        if (end < chunkBlocks.length && !stopped) {
            SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
            if (scheduler != null) {
                scheduler.runRegionLater(anchor, () -> runRecoverySliceRegion(world, anchor, chunkBlocks, end), 1L);
            }
        }
    }

    private static long[] filterValidHeightBlocks(World world, long[] rawBatch) {
        int minY = world.getMinHeight();
        int maxY = world.getMaxHeight();
        long[] valid = new long[rawBatch.length];
        int validCount = 0;
        for (long packed : rawBatch) {
            int y = blockY(packed);
            if (y >= minY && y < maxY) {
                valid[validCount++] = packed;
            }
        }
        return validCount == valid.length ? valid : Arrays.copyOf(valid, validCount);
    }

    static Map<Long, long[]> groupBlocksByChunk(long[] blocks) {
        Map<Long, List<Long>> buckets = new HashMap<>();
        for (long packed : blocks) {
            int chunkX = blockX(packed) >> 4;
            int chunkZ = blockZ(packed) >> 4;
            long chunkKey = ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL);
            buckets.computeIfAbsent(chunkKey, ignored -> new ArrayList<>()).add(packed);
        }
        Map<Long, long[]> grouped = new HashMap<>(buckets.size());
        for (Map.Entry<Long, List<Long>> entry : buckets.entrySet()) {
            List<Long> list = entry.getValue();
            long[] arr = new long[list.size()];
            for (int i = 0; i < list.size(); i++) {
                arr[i] = list.get(i);
            }
            grouped.put(entry.getKey(), arr);
        }
        return grouped;
    }

    private void triggerBlockPhysics(World world, int x, int y, int z) {
        if (stopped || !world.isChunkLoaded(x >> 4, z >> 4)) {
            return;
        }
        try {
            Block block = world.getBlockAt(x, y, z);
            if (block.getType() != Material.AIR) {
                block.getState().update(true, true);
                recoveredUpdates.increment();
            }
        } catch (RuntimeException ignored) {
        }
    }

    public int trimCaches() {
        if (stopped) {
            return 0;
        }
        long now = System.nanoTime();
        long deadline = now + SWEEP_BUDGET_NANOS;
        featureGuard.pruneExpiredBypasses(now);
        int removed;
        synchronized (worldIdPruneBuffer) {
            removed = pruneStatesWithBudget(
                    worldStates, worldPruneCursor, worldIdPruneBuffer, now, EXPIRATION_NANOS, deadline);
        }
        if (removed > 0) {
            final int delta = removed;
            trackedRedstoneBlocks.updateAndGet(v -> Math.max(0, v - delta));
        }
        return removed;
    }

    public void resetStatistics() {
        suppressedUpdates.reset();
        observationOnlyUpdates.reset();
        recoveredUpdates.reset();
    }

    public boolean isEnabled() {
        Settings current = settings;
        return !stopped && current != null && current.enabled();
    }

    public boolean isHardThrottleEnabled() {
        Settings current = settings;
        return current != null && current.hardRedstoneThrottle();
    }

    public double getFreezeTps() {
        Settings current = settings;
        return current == null ? 15.0D : current.physicsFreezeTps();
    }

    public double getExitTps() {
        Settings current = settings;
        return current == null ? Math.min(MAX_EXIT_TPS, 15.0D + HYSTERESIS_TPS) : current.exitTps();
    }

    public int getTrackedBlockCount() {
        return trackedRedstoneBlocks.get();
    }

    public long getSuppressedUpdateCount() {
        return suppressedUpdates.sum();
    }

    public long getObservationOnlyCount() {
        return observationOnlyUpdates.sum();
    }

    public long getRecoveredUpdateCount() {
        return recoveredUpdates.sum();
    }

    public int getPendingRecoveryCount() {
        int total = 0;
        for (WorldRedstoneState state : worldStates.values()) {
            total += state.recoverySize();
        }
        return total;
    }

    public boolean isThrottleWindowActive() {
        return throttleWindowActive.get();
    }

    private WorldRedstoneState getOrCreateWorldState(World world, UUID worldId) {
        return worldStates.computeIfAbsent(worldId, ignored -> new WorldRedstoneState());
    }

    private void logThrottleEvent(Block block, boolean throttled) {
        Settings cfg = settings;
        if (cfg == null || !cfg.debugMode()) {
            return;
        }
        long now = System.nanoTime();
        long previous = lastDebugLogNanos.get();
        if (previous != 0L && now - previous < DEBUG_LOG_INTERVAL_NANOS) {
            return;
        }
        if (!lastDebugLogNanos.compareAndSet(previous, now)) {
            return;
        }
        String action = throttled
                ? "dampened"
                : "would be dampened (observation mode)";
        plugin.getLogger().info("[NoLag] Redstone power increase " + action + " at "
                + block.getWorld().getName() + " (" + block.getX() + ", "
                + block.getY() + ", " + block.getZ() + ")");
    }

    private static boolean isPrimaryServerThread() {
        return Bukkit.getServer() == null || Bukkit.isPrimaryThread();
    }

    static long packBlock(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38)
                | ((long) (y & 0xFFF) << 26)
                | (z & 0x3FFFFFFL);
    }

    static int blockX(long packed) {
        return (int) (packed >> 38);
    }

    static int blockY(long packed) {
        return (int) ((packed << 26) >> 52);
    }

    static int blockZ(long packed) {
        return (int) ((packed << 38) >> 38);
    }

    private static int mix64ToInt(long value) {
        value ^= value >>> 33;
        value *= 0xff51afd7ed558ccdL;
        value ^= value >>> 33;
        value *= 0xc4ceb9fe1a85ec53L;
        value ^= value >>> 33;
        return (int) value;
    }

    static long packActivitySample(int updateCount, int activeBuckets) {
        return (((long) updateCount) << 32) | (activeBuckets & 0xFFFFFFFFL);
    }

    static int sampleUpdateCount(long packedSample) {
        return (int) (packedSample >>> 32);
    }

    static int sampleActiveBuckets(long packedSample) {
        return (int) packedSample;
    }

    private record Settings(
            boolean enabled,
            int maxRedstoneUpdates,
            boolean hardRedstoneThrottle,
            double physicsFreezeTps,
            double exitTps,
            boolean debugMode,
            String bypassPermission,
            List<String> whitelistedWorlds
    ) {
        static Settings load(org.bukkit.configuration.file.FileConfiguration config) {
            boolean enabled = FeatureFlags.antiLagMachineEnabled(config);
            int maxUpdates = Math.max(20, Math.min(10_000,
                    config.getInt("settings.max-redstone-updates", DEFAULT_MAX_REDSTONE_UPDATES)));
            boolean hardThrottle = config.getBoolean(
                    "advanced-optimization.redstone-hard-throttle-enabled", false);
            double freezeTps = finiteClamp(
                    config.getDouble("advanced-optimization.physics-freeze-tps", 15.0D),
                    15.0D, 1.0D, MAX_FREEZE_TPS);
            double exitTps = Math.min(MAX_EXIT_TPS, freezeTps + HYSTERESIS_TPS);
            boolean debug = config.getBoolean("settings.debug", false);
            String bypassPerm = config.getString("advanced-optimization.physics-bypass-permission",
                    "nolag.physics.bypass");
            List<String> whitelist = config.getStringList("advanced-optimization.physics-whitelisted-worlds");
            return new Settings(enabled, maxUpdates, hardThrottle, freezeTps, exitTps, debug,
                    bypassPerm, whitelist == null ? List.of() : List.copyOf(whitelist));
        }
    }

    static final class WorldRedstoneState {
        private final ActivityShard[] shards = new ActivityShard[SHARD_COUNT];
        private final RecoveryRing recoveryRing = new RecoveryRing(MAX_RECOVERY_BLOCKS_PER_WORLD);
        private final AtomicInteger shardCursor = new AtomicInteger();

        WorldRedstoneState() {
            for (int i = 0; i < SHARD_COUNT; i++) {
                shards[i] = new ActivityShard();
            }
        }

        long recordActivity(long packedBlock, long nowNanos, long windowNanos,
                            int maximumUpdates, AtomicInteger globalTrackedCount) {
            ActivityShard shard = shards[mix64ToInt(packedBlock) & SHARD_MASK];
            return shard.record(packedBlock, nowNanos, windowNanos, maximumUpdates, globalTrackedCount);
        }

        int pruneExpired(long nowNanos, long expirationNanos, long deadlineNanos) {
            int start = Math.floorMod(shardCursor.get(), SHARD_COUNT);
            int scanned = 0;
            int removed = 0;
            for (int i = 0; i < SHARD_COUNT; i++) {
                if (scanned > 0 && System.nanoTime() > deadlineNanos) {
                    break;
                }
                ActivityShard shard = shards[(start + i) & SHARD_MASK];
                removed += shard.pruneExpired(nowNanos, expirationNanos);
                scanned++;
            }
            shardCursor.set((start + scanned) & SHARD_MASK);
            return removed;
        }

        int clearAll() {
            int cleared = 0;
            for (ActivityShard shard : shards) {
                cleared += shard.clear();
            }
            shardCursor.set(0);
            recoveryRing.clear();
            return cleared;
        }

        void enqueueRecovery(long packedBlock) {
            recoveryRing.add(packedBlock);
        }

        long[] drainRecoveryBatch(int maxCount) {
            return recoveryRing.drain(maxCount);
        }

        void clearRecoveryQueue() {
            recoveryRing.clear();
        }

        int recoverySize() {
            return recoveryRing.size();
        }
    }

    static final class ActivityShard {
        private static final int INITIAL_CAPACITY = 32;
        private static final int MAX_SHARD_CAPACITY = 1 << 14;
        private static final int LRU_SAMPLE_STRIDE = 16;

        private long[] keys = new long[INITIAL_CAPACITY];
        private RedstoneActivityWindow[] windows = new RedstoneActivityWindow[INITIAL_CAPACITY];
        private long[] lastBucketEpoch = new long[INITIAL_CAPACITY];
        private boolean[] used = new boolean[INITIAL_CAPACITY];
        private int mask = INITIAL_CAPACITY - 1;
        private int size;
        private int evictCursor;

        private final ExpiryBucket[] expiryBuckets = new ExpiryBucket[EXPIRY_RING_BUCKETS];

        ActivityShard() {
            for (int i = 0; i < EXPIRY_RING_BUCKETS; i++) {
                expiryBuckets[i] = new ExpiryBucket();
            }
        }

        synchronized long record(long key, long nowNanos, long windowNanos,
                                 int maximumUpdates, AtomicInteger globalTrackedCount) {
            long currentBucket = Math.floorDiv(nowNanos, EXPIRY_BUCKET_NANOS);
            int slot = findSlot(key);
            RedstoneActivityWindow window;
            if (used[slot]) {
                window = windows[slot];
                if (window.isRetired()) {
                    window.reset(nowNanos);
                }
            } else {
                boolean overGlobalCap = globalTrackedCount != null
                        && globalTrackedCount.get() >= MAX_TRACKED_REDSTONE_BLOCKS;
                boolean evicted = false;
                if ((overGlobalCap || size >= (MAX_TRACKED_REDSTONE_BLOCKS / SHARD_COUNT)) && size > 0) {
                    RedstoneActivityWindow reused = evictOneAndReuse(nowNanos);
                    if (reused != null) {
                        window = reused;
                        evicted = true;
                    } else {
                        window = new RedstoneActivityWindow(windowNanos);
                    }
                    slot = findSlot(key);
                } else {
                    window = new RedstoneActivityWindow(windowNanos);
                    if ((size + 1) * 10 >= keys.length * 7 && keys.length < MAX_SHARD_CAPACITY) {
                        resize(keys.length << 1);
                        slot = findSlot(key);
                    }
                }
                used[slot] = true;
                keys[slot] = key;
                windows[slot] = window;
                lastBucketEpoch[slot] = Long.MIN_VALUE;
                size++;
                if (globalTrackedCount != null && !evicted) {
                    globalTrackedCount.incrementAndGet();
                }
            }

            if (lastBucketEpoch[slot] != currentBucket) {
                lastBucketEpoch[slot] = currentBucket;
                enqueueExpiryBucket(key, currentBucket, nowNanos, EXPIRATION_NANOS, globalTrackedCount);
            }

            int updates = window.record(nowNanos, windowNanos, maximumUpdates);
            if (updates < 0) {
                window.reset(nowNanos);
                updates = window.record(nowNanos, windowNanos, maximumUpdates);
            }
            int buckets = window.activeBuckets(nowNanos, windowNanos);
            return packActivitySample(updates, buckets);
        }

        synchronized int pruneExpired(long nowNanos, long expirationNanos) {
            if (size == 0) {
                return 0;
            }
            long currentBucket = Math.floorDiv(nowNanos, EXPIRY_BUCKET_NANOS);
            long expiredBeforeEpoch = currentBucket - Math.max(1L, Math.floorDiv(expirationNanos, EXPIRY_BUCKET_NANOS));
            int removed = 0;
            for (ExpiryBucket bucket : expiryBuckets) {
                if ((bucket.count == 0 && !bucket.overflowed)
                        || bucket.epoch == Long.MIN_VALUE
                        || bucket.epoch > expiredBeforeEpoch) {
                    continue;
                }
                removed += drainBucket(bucket, nowNanos, expirationNanos);
            }
            return removed;
        }

        synchronized int clear() {
            int previousSize = size;
            Arrays.fill(used, false);
            Arrays.fill(windows, null);
            Arrays.fill(lastBucketEpoch, Long.MIN_VALUE);
            for (ExpiryBucket bucket : expiryBuckets) {
                bucket.clear();
            }
            size = 0;
            return previousSize;
        }

        private void enqueueExpiryBucket(long key, long currentBucket, long nowNanos,
                                         long expirationNanos, AtomicInteger globalTrackedCount) {
            ExpiryBucket bucket = expiryBuckets[(int) Math.floorMod(currentBucket, EXPIRY_RING_BUCKETS)];
            if (bucket.epoch != currentBucket) {
                if (bucket.count > 0 || bucket.overflowed) {
                    int drained = drainBucket(bucket, nowNanos, expirationNanos);
                    if (drained > 0 && globalTrackedCount != null) {
                        globalTrackedCount.updateAndGet(v -> Math.max(0, v - drained));
                    }
                }
                bucket.epoch = currentBucket;
                bucket.count = 0;
                bucket.overflowed = false;
            }
            bucket.add(key);
        }

        private int drainBucket(ExpiryBucket bucket, long nowNanos, long expirationNanos) {
            long bucketEpoch = bucket.epoch;
            int count = bucket.count;
            long[] bucketKeys = bucket.keys;
            boolean overflowed = bucket.overflowed;
            int removed = 0;
            for (int i = 0; i < count; i++) {
                long k = bucketKeys[i];
                int slot = findSlot(k);
                if (!used[slot] || lastBucketEpoch[slot] != bucketEpoch) {
                    continue;
                }
                RedstoneActivityWindow window = windows[slot];
                if (window != null && window.retireIfExpired(nowNanos, expirationNanos)) {
                    removeAt(slot);
                    removed++;
                }
            }
            if (overflowed) {
                boolean removedAny;
                do {
                    removedAny = false;
                    int slot = 0;
                    while (slot < keys.length) {
                        if (!used[slot] || lastBucketEpoch[slot] != bucketEpoch) {
                            slot++;
                            continue;
                        }
                        RedstoneActivityWindow window = windows[slot];
                        if (window != null && window.retireIfExpired(nowNanos, expirationNanos)) {
                            removeAt(slot);
                            removed++;
                            removedAny = true;
                            continue;
                        }
                        slot++;
                    }
                } while (removedAny);
            }
            bucket.count = 0;
            bucket.overflowed = false;
            bucket.epoch = Long.MIN_VALUE;
            return removed;
        }

        private RedstoneActivityWindow evictOneAndReuse(long nowNanos) {
            int victimSlot = -1;
            long oldestSeen = Long.MAX_VALUE;
            int start = evictCursor & mask;
            int sampled = 0;
            for (int i = 0; i < keys.length && sampled < LRU_SAMPLE_STRIDE; i++) {
                int slot = (start + i) & mask;
                if (!used[slot]) {
                    continue;
                }
                sampled++;
                long seen = windows[slot].getLastSeenNanos();
                if (seen < oldestSeen) {
                    oldestSeen = seen;
                    victimSlot = slot;
                }
            }
            evictCursor = (start + LRU_SAMPLE_STRIDE) & mask;
            if (victimSlot < 0) {
                return null;
            }
            RedstoneActivityWindow reused = windows[victimSlot];
            removeAt(victimSlot);
            reused.reset(nowNanos);
            return reused;
        }

        private void resize(int newCapacity) {
            long[] oldKeys = keys;
            RedstoneActivityWindow[] oldWindows = windows;
            long[] oldEpochs = lastBucketEpoch;
            boolean[] oldUsed = used;

            keys = new long[newCapacity];
            windows = new RedstoneActivityWindow[newCapacity];
            lastBucketEpoch = new long[newCapacity];
            used = new boolean[newCapacity];
            mask = newCapacity - 1;
            size = 0;

            for (int i = 0; i < oldKeys.length; i++) {
                if (!oldUsed[i]) {
                    continue;
                }
                int slot = findSlot(oldKeys[i]);
                used[slot] = true;
                keys[slot] = oldKeys[i];
                windows[slot] = oldWindows[i];
                lastBucketEpoch[slot] = oldEpochs[i];
                size++;
            }
        }

        private int findSlot(long key) {
            int index = mix64ToInt(key) & mask;
            while (used[index] && keys[index] != key) {
                index = (index + 1) & mask;
            }
            return index;
        }

        private void removeAt(int index) {
            if (!used[index]) {
                return;
            }
            int hole = index;
            int next = (hole + 1) & mask;
            while (used[next]) {
                int home = mix64ToInt(keys[next]) & mask;
                if (((next - home) & mask) >= ((next - hole) & mask)) {
                    keys[hole] = keys[next];
                    windows[hole] = windows[next];
                    lastBucketEpoch[hole] = lastBucketEpoch[next];
                    hole = next;
                }
                next = (next + 1) & mask;
            }
            used[hole] = false;
            windows[hole] = null;
            lastBucketEpoch[hole] = Long.MIN_VALUE;
            size--;
        }

        private static final class ExpiryBucket {
            long epoch = Long.MIN_VALUE;
            long[] keys = new long[16];
            int count;
            boolean overflowed;

            boolean add(long key) {
                if (count >= keys.length) {
                    if (keys.length >= MAX_SHARD_CAPACITY) {
                        overflowed = true;
                        return false;
                    }
                    keys = Arrays.copyOf(keys, Math.min(MAX_SHARD_CAPACITY, keys.length << 1));
                }
                keys[count++] = key;
                return true;
            }

            void clear() {
                epoch = Long.MIN_VALUE;
                count = 0;
                overflowed = false;
            }
        }
    }

    static final class RecoveryRing {
        private final long[] keys;
        private final LongHashSet members;
        private int head;
        private int count;

        RecoveryRing(int capacity) {
            int boundedCapacity = Math.max(16, capacity);
            this.keys = new long[boundedCapacity];
            this.members = new LongHashSet(boundedCapacity);
        }

        synchronized void add(long key) {
            if (members.contains(key)) {
                return;
            }
            if (count == keys.length) {
                long evicted = keys[head];
                head = (head + 1) % keys.length;
                count--;
                members.remove(evicted);
            }
            keys[(head + count) % keys.length] = key;
            count++;
            members.add(key);
        }

        synchronized long[] drain(int maxCount) {
            int take = Math.min(count, Math.max(0, maxCount));
            if (take == 0) {
                return new long[0];
            }
            long[] out = new long[take];
            for (int i = 0; i < take; i++) {
                long key = keys[head];
                out[i] = key;
                head = (head + 1) % keys.length;
                members.remove(key);
            }
            count -= take;
            return out;
        }

        synchronized void clear() {
            head = 0;
            count = 0;
            members.clear();
        }

        synchronized int size() {
            return count;
        }

        private static final class LongHashSet {
            private final long[] table;
            private final boolean[] used;
            private final int mask;

            LongHashSet(int expectedEntries) {
                int capacity = tableSizeFor(Math.max(16, expectedEntries * 2));
                this.table = new long[capacity];
                this.used = new boolean[capacity];
                this.mask = capacity - 1;
            }

            private static int tableSizeFor(int cap) {
                int size = Integer.highestOneBit(Math.max(1, cap - 1)) << 1;
                return Math.max(16, size);
            }

            boolean contains(long key) {
                int slot = mix64ToInt(key) & mask;
                while (used[slot]) {
                    if (table[slot] == key) {
                        return true;
                    }
                    slot = (slot + 1) & mask;
                }
                return false;
            }

            void add(long key) {
                int slot = mix64ToInt(key) & mask;
                while (used[slot]) {
                    if (table[slot] == key) {
                        return;
                    }
                    slot = (slot + 1) & mask;
                }
                used[slot] = true;
                table[slot] = key;
            }

            void remove(long key) {
                int slot = mix64ToInt(key) & mask;
                while (used[slot] && table[slot] != key) {
                    slot = (slot + 1) & mask;
                }
                if (!used[slot]) {
                    return;
                }
                int hole = slot;
                int next = (hole + 1) & mask;
                while (used[next]) {
                    int home = mix64ToInt(table[next]) & mask;
                    if (((next - home) & mask) >= ((next - hole) & mask)) {
                        table[hole] = table[next];
                        hole = next;
                    }
                    next = (next + 1) & mask;
                }
                used[hole] = false;
            }

            void clear() {
                Arrays.fill(used, false);
            }
        }
    }
}
