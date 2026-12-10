package me.nolag.modules.physics;

import me.nolag.modules.redstone.RedstoneBlockKey.WorldBlock;

import me.nolag.NoLag;
import me.nolag.config.FeatureFlags;
import me.nolag.platform.SchedulerAdapter;
import me.nolag.platform.SchedulerAdapter.TaskHandle;
import me.nolag.performance.PerformanceImpactAnalyzer;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockRedstoneEvent;
import org.bukkit.event.world.WorldUnloadEvent;

import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Counts (and, when hard throttling is enabled, suppresses) redstone power increases that exceed
 * a per-block sliding-window budget while the server is under TPS pressure.
 *
 * <p>Observation is the default. With {@code advanced-optimization.redstone-hard-throttle-enabled}
 * false the module only counts and, in debug mode, logs. Suppressed updates are therefore reported
 * separately from observed ones.</p>
 */
public final class PhysicsOptimizationModule implements Listener {

    private static final int MAX_TRACKED_REDSTONE_BLOCKS = 50_000;
    private static final long DEBUG_LOG_INTERVAL_NANOS = 5_000_000_000L;
    private static final long ACTIVITY_WINDOW_NANOS = 2_000_000_000L;
    private static final long EXPIRATION_NANOS = 2_000_000_000L;
    private static final long SWEEP_BUDGET_NANOS = 200_000L;
    private static final int SWEEP_BUDGET_CHECK_INTERVAL = 64;
    private static final int SWEEP_MAX_INSPECT = 4_096;
    private static final double HYSTERESIS_TPS = 3.0D;
    private static final double RECENT_TICK_ENTRY_MS = 100.0D;

    private final NoLag plugin;
    private final Map<WorldBlock, RedstoneActivityWindow> redstoneActivity = new ConcurrentHashMap<>();
    private final Object activityLifecycleLock = new Object();
    private final Object pruneLock = new Object();
    private final AtomicInteger trackedRedstoneBlocks = new AtomicInteger();
    private final AtomicLong suppressedUpdates = new AtomicLong();
    private final AtomicLong observationOnlyUpdates = new AtomicLong();
    private final AtomicLong lastDebugLogNanos = new AtomicLong();
    private final AtomicLong activityGeneration = new AtomicLong();
    private final AtomicBoolean schedulerWarningLogged = new AtomicBoolean();
    private Iterator<Map.Entry<WorldBlock, RedstoneActivityWindow>> pruneCursor;
    private long pruneCursorGeneration = -1L;

    private volatile TaskHandle resetTask;
    private volatile boolean antiLagMachineEnabled = true;
    private volatile int maxRedstoneUpdates = 20;
    private volatile boolean hardRedstoneThrottle;
    private volatile double physicsFreezeTps = 15.0;
    private volatile boolean debugMode;
    private volatile boolean throttleWindowActive;

    public PhysicsOptimizationModule(NoLag plugin) {
        this.plugin = plugin;
        reload();
    }

    public void reload() {
        var config = plugin.getConfig();
        antiLagMachineEnabled = FeatureFlags.antiLagMachineEnabled(config);
        maxRedstoneUpdates = Math.max(20, Math.min(10_000,
                config.getInt("settings.max-redstone-updates", 100)));
        hardRedstoneThrottle = config.getBoolean(
                "advanced-optimization.redstone-hard-throttle-enabled", false);
        physicsFreezeTps = finiteClamp(
                config.getDouble("advanced-optimization.physics-freeze-tps", 15.0), 15.0, 1.0, 20.0);
        debugMode = config.getBoolean("settings.debug", false);
        if (antiLagMachineEnabled) {
            startResetTaskIfNeeded();
        } else {
            stopResetTask();
            clearActivity();
        }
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
        resetTask = scheduler.runGlobalTimer(this::pruneExpiredActivity, 20L, 20L);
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
        stopResetTask();
        clearActivity();
        schedulerWarningLogged.set(false);
    }

    private void clearActivity() {
        synchronized (pruneLock) {
            synchronized (activityLifecycleLock) {
                activityGeneration.incrementAndGet();
                redstoneActivity.clear();
                trackedRedstoneBlocks.set(0);
                pruneCursor = null;
                pruneCursorGeneration = -1L;
            }
        }
    }

    private void pruneExpiredActivity() {
        if (!antiLagMachineEnabled) {
            return;
        }
        long now = System.nanoTime();
        long deadline = now + SWEEP_BUDGET_NANOS;
        int removed = 0;
        synchronized (pruneLock) {
            int size = redstoneActivity.size();
            if (size == 0) {
                pruneCursor = null;
                return;
            }

            long generation = activityGeneration.get();
            if (pruneCursor == null || pruneCursorGeneration != generation) {
                pruneCursor = redstoneActivity.entrySet().iterator();
                pruneCursorGeneration = generation;
            }

            int maxInspect = Math.min(SWEEP_MAX_INSPECT, size);
            int inspected = 0;
            while (inspected < maxInspect) {
                if ((inspected & (SWEEP_BUDGET_CHECK_INTERVAL - 1)) == 0 && System.nanoTime() > deadline) {
                    break;
                }
                long currentGeneration = activityGeneration.get();
                if (currentGeneration != pruneCursorGeneration) {
                    pruneCursor = redstoneActivity.entrySet().iterator();
                    pruneCursorGeneration = currentGeneration;
                }
                if (!pruneCursor.hasNext()) {
                    pruneCursor = redstoneActivity.entrySet().iterator();
                    pruneCursorGeneration = activityGeneration.get();
                    if (!pruneCursor.hasNext()) {
                        pruneCursor = null;
                        break;
                    }
                }

                Map.Entry<WorldBlock, RedstoneActivityWindow> entry = pruneCursor.next();
                inspected++;
                RedstoneActivityWindow activity = entry.getValue();
                if (activity.retireIfExpired(now, EXPIRATION_NANOS)
                        && redstoneActivity.remove(entry.getKey(), activity)) {
                    removed++;
                }
            }
            if (removed > 0) {
                // Same lock order as clearActivity() and onWorldUnload(): pruneLock then
                // activityLifecycleLock. The cap check reads this counter under the lifecycle
                // lock, so the decrement must happen there too, or a concurrent insert sees a
                // stale high count and is rejected.
                synchronized (activityLifecycleLock) {
                    final int delta = removed;
                    trackedRedstoneBlocks.updateAndGet(value -> Math.max(0, value - delta));
                }
            }
        }
    }

    /**
     * Entry/exit rule for the TPS throttle. Entry uses the reported TPS plus the worst recent tick
     * so a violent spike is caught before the one-minute TPS average reacts; exit needs the higher
     * hysteresis threshold so the state does not oscillate at the boundary.
     */
    static boolean nextThrottleState(boolean active, double tps, double maxRecentTickMs,
                                     double enterTps, double exitTps) {
        if (active) {
            return !(Double.isFinite(tps) && tps >= exitTps);
        }
        if (Double.isFinite(maxRecentTickMs) && maxRecentTickMs >= RECENT_TICK_ENTRY_MS) {
            return true;
        }
        return Double.isFinite(tps) && tps < enterTps;
    }

    static boolean shouldSuppressUpdate(int oldCurrent, int newCurrent, int updateCount, int maximumUpdates) {
        return newCurrent > oldCurrent && updateCount > maximumUpdates;
    }

    private static double finiteClamp(double value, double fallback, double min, double max) {
        if (!Double.isFinite(value)) {
            value = fallback;
        }
        return Math.max(min, Math.min(max, value));
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onRedstone(BlockRedstoneEvent event) {
        if (!antiLagMachineEnabled || event.getNewCurrent() <= event.getOldCurrent()
                || (plugin.getWorldModule() != null && plugin.getWorldModule().shouldSuppressTransientTpsActions())) {
            return;
        }

        if (plugin.getTPSMonitor() == null) {
            return;
        }
        double currentTps = plugin.getTPSMonitor().getTPS();
        double maxRecentTickMs = plugin.getTPSMonitor().getMaxRecentTickMs();
        double exitTps = Math.min(20.0D, physicsFreezeTps + HYSTERESIS_TPS);
        boolean throttleActive = nextThrottleState(throttleWindowActive, currentTps,
                maxRecentTickMs, physicsFreezeTps, exitTps);
        throttleWindowActive = throttleActive;
        if (!throttleActive) {
            return;
        }

        PerformanceImpactAnalyzer analyzer = plugin.getPerformanceAnalyzer();
        boolean recordPerformance = analyzer != null && analyzer.isEnabled();
        long startNanos = recordPerformance ? System.nanoTime() : 0L;
        try {
            Block block = event.getBlock();
            World world = block.getWorld();
            UUID worldId = world.getUID();
            int blockX = block.getX();
            int blockY = block.getY();
            int blockZ = block.getZ();
            long now = System.nanoTime();
            RedstoneActivityWindow activity = findOrCreateActivity(worldId, blockX, blockY, blockZ);
            if (activity == null) {
                return;
            }

            int updateCount = activity.record(now, ACTIVITY_WINDOW_NANOS, maxRedstoneUpdates);
            if (updateCount < 0) {
                removeActivity(worldId, blockX, blockY, blockZ, activity);
                activity = findOrCreateActivity(worldId, blockX, blockY, blockZ);
                if (activity == null) {
                    return;
                }
                updateCount = activity.record(now, ACTIVITY_WINDOW_NANOS, maxRedstoneUpdates);
                if (updateCount < 0) {
                    return;
                }
            }
            if (!shouldSuppressUpdate(event.getOldCurrent(), event.getNewCurrent(),
                    updateCount, maxRedstoneUpdates)) {
                return;
            }

            boolean throttled = hardRedstoneThrottle;
            if (throttled) {
                suppressedUpdates.incrementAndGet();
                event.setNewCurrent(event.getOldCurrent());
            } else {
                observationOnlyUpdates.incrementAndGet();
            }
            logThrottleEvent(block, throttled);
        } finally {
            if (recordPerformance) {
                analyzer.record("Redstone", System.nanoTime() - startNanos, 1);
            }
        }
    }

    private RedstoneActivityWindow findOrCreateActivity(UUID worldId, int x, int y, int z) {
        WorldBlock lookup = new WorldBlock(worldId, x, y, z);
        RedstoneActivityWindow activity = redstoneActivity.get(lookup);
        if (activity != null) {
            return activity;
        }

        synchronized (activityLifecycleLock) {
            activity = redstoneActivity.get(lookup);
            if (activity != null) {
                return activity;
            }
            if (trackedRedstoneBlocks.get() >= MAX_TRACKED_REDSTONE_BLOCKS) {
                return null;
            }
            RedstoneActivityWindow created = new RedstoneActivityWindow();
            RedstoneActivityWindow previous = redstoneActivity.putIfAbsent(lookup, created);
            if (previous != null) {
                return previous;
            }
            trackedRedstoneBlocks.incrementAndGet();
            return created;
        }
    }

    private void removeActivity(UUID worldId, int x, int y, int z, RedstoneActivityWindow activity) {
        if (redstoneActivity.remove(new WorldBlock(worldId, x, y, z), activity)) {
            synchronized (activityLifecycleLock) {
                trackedRedstoneBlocks.updateAndGet(value -> Math.max(0, value - 1));
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        if (redstoneActivity.isEmpty()) {
            return;
        }
        UUID worldId = event.getWorld().getUID();
        synchronized (pruneLock) {
            synchronized (activityLifecycleLock) {
                activityGeneration.incrementAndGet();
                // The cursor is not reset here: the generation bump already replaces the
                // iterator, and resetting it on every unload restarted the sweep before it could
                // evict anything on servers that reload worlds often.
                redstoneActivity.keySet().removeIf(key -> key.worldId().equals(worldId));
                trackedRedstoneBlocks.set(redstoneActivity.size());
            }
        }
    }

    public boolean isEnabled() {
        return antiLagMachineEnabled;
    }

    public int getTrackedBlockCount() {
        return trackedRedstoneBlocks.get();
    }

    public long getSuppressedUpdateCount() {
        return suppressedUpdates.get();
    }

    public long getObservationOnlyCount() {
        return observationOnlyUpdates.get();
    }

    /** True while the TPS/tick-time throttle window is open. */
    public boolean isThrottleWindowActive() {
        return throttleWindowActive;
    }

    private void logThrottleEvent(Block block, boolean throttled) {
        if (!debugMode) {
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
                ? "throttled"
                : "would be throttled (observation mode)";
        plugin.getLogger().info("[NoLag] Redstone power increase " + action + " at "
                + block.getWorld().getName() + " (" + block.getX() + ", "
                + block.getY() + ", " + block.getZ() + ")");
    }
}
