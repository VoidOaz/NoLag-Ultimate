package me.nolag.modules.chunk;

import me.nolag.NoLag;
import me.nolag.modules.antiexploit.NetherChunkProtectionModule;
import me.nolag.platform.SchedulerAdapter.TaskHandle;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.event.world.WorldUnloadEvent;

import java.lang.reflect.Method;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.logging.Level;

public final class ChunkOptimizationModule implements Listener {
    private static final int MIN_DISTANCE = 2;
    private static final int MAX_DISTANCE = 32;
    private static final int MAX_PRESSURE_LEVEL = PressureSettings.MAX_PRESSURE_LEVEL;
    private static final long PREFETCH_TTL_NANOS = TimeUnit.SECONDS.toNanos(30L);
    private static final long PARTIAL_LOG_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(60L);
    private static final int MAX_PREFETCH_IN_FLIGHT = 64;
    private static final String ANALYZER_KEY = "ChunkNative";

    private final NoLag plugin;
    private final boolean foliaServer;
    private final int serverViewBaseline;
    private final NativeChunkApi nativeApi;
    private final int serverSimulationBaseline;
    private final Method isGlobalTickThreadMethod;
    private final Method isOwnedByCurrentRegionMethod;

    private final ConcurrentMap<UUID, WorldBaseline> worldBaselines = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, PlayerBaseline> playerBaselines = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, WorldApplyState> appliedWorldDistances = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, PlayerApplyState> appliedPlayerDistances = new ConcurrentHashMap<>();

    private final ConcurrentMap<ChunkRequestKey, PrefetchEntry> prefetchInFlight = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, Long> lastPrefetchNanosByPlayer = new ConcurrentHashMap<>();
    private final AtomicLong lastPartialWorldLogNanos = new AtomicLong();
    private final AtomicLong lastPartialPlayerLogNanos = new AtomicLong();

    private final LongAdder controllerCycles = new LongAdder();
    private final LongAdder distanceStepsApplied = new LongAdder();
    private final LongAdder redundantApplySkips = new LongAdder();
    private final LongAdder chunkLoadEvents = new LongAdder();
    private final LongAdder chunkUnloadEvents = new LongAdder();
    private final LongAdder newlyGeneratedChunkLoads = new LongAdder();
    private final LongAdder prefetchRequests = new LongAdder();
    private final LongAdder prefetchCompletions = new LongAdder();
    private final LongAdder prefetchMisses = new LongAdder();
    private final LongAdder prefetchFailures = new LongAdder();
    private final LongAdder prefetchSkipped = new LongAdder();

    private volatile PressureController controller;
    private volatile TaskHandle controllerTask;
    private volatile Listener prefetchListener;
    private volatile boolean shuttingDown;
    private volatile boolean distanceModified;
    private volatile long trackingGeneration;
    private volatile CountDownLatch pendingRestoreLatch;

    public ChunkOptimizationModule(NoLag plugin) {
        if (plugin == null) {
            throw new IllegalArgumentException("plugin cannot be null");
        }
        this.plugin = plugin;
        this.foliaServer = plugin.getSchedulerAdapter().isFolia();
        this.serverViewBaseline = clampDistance(readServerViewDistance());
        this.nativeApi = new NativeChunkApi(plugin.getLogger());
        this.serverSimulationBaseline = clampDistance(readServerSimulationDistance());
        this.isGlobalTickThreadMethod = foliaServer ? findBukkitMethod("isGlobalTickThread") : null;
        this.isOwnedByCurrentRegionMethod = foliaServer
                ? findBukkitMethod("isOwnedByCurrentRegion", Entity.class) : null;
        this.controller = new PressureController(PressureSettings.load(plugin.getConfig()));
    }

    public void reload() {
        startTasks();
    }

    public void startTasks() {
        if (!foliaServer && !Bukkit.isPrimaryThread()) {
            plugin.getSchedulerAdapter().runGlobal(this::startTasks);
            return;
        }
        synchronized (this) {
            startTasksNow();
        }
    }

    private void startTasksNow() {
        boolean wasRunning = controllerTask != null && !controllerTask.isCancelled();
        boolean wasModified = isDistanceModified();
        stopTasks();
        shuttingDown = false;
        PressureSettings settings = PressureSettings.load(plugin.getConfig());
        PressureController nextController = new PressureController(settings);
        controller = nextController;

        if (!settings.enabled()) {
            if (wasModified) {
                restoreAndClearTracking(false);
            } else {
                clearTracking();
            }
            return;
        }

        if (!wasModified) {
            clearTracking();
        }
        runGlobalIfNeeded(this::applyCurrentDistances);
        registerPrefetchListener();
        controllerTask = plugin.getSchedulerAdapter().runGlobalTimer(
                this::controlCycle,
                settings.controlIntervalTicks(),
                settings.controlIntervalTicks()
        );
        if (!wasRunning) {
            plugin.getLogger().info("Native chunk pressure controller enabled; "
                    + "prefetchAvailable=" + isPrefetchAvailable()
                    + ", prefetchEnabled=" + settings.enablePrefetch()
                    + ", asyncApi=" + nativeApi.getAsyncSignatureDescription()
                    + ", reclaimAfterCycles=" + settings.reclaimAfterCycles() + ".");
        }
    }

    public synchronized void stopTasks() {
        unregisterPrefetchListener();
        TaskHandle task = controllerTask;
        controllerTask = null;
        if (task != null) {
            try {
                if (!task.isCancelled()) {
                    task.cancel();
                }
            } catch (RuntimeException exception) {
                plugin.getLogger().log(Level.FINE, "Failed to cancel the chunk controller task.", exception);
            }
        }
    }

    public synchronized void prepareShutdown() {
        if (shuttingDown) {
            return;
        }
        stopTasks();
        shuttingDown = true;
        restoreAndClearTracking(true);
        PressureController current = controller;
        if (current != null) {
            current.reset();
        }
    }

    public synchronized void shutdown() {
        prepareShutdown();
    }

    public void awaitPendingShutdownRestore(long timeoutMillis) {
        if (!foliaServer || isGlobalTickThread() || timeoutMillis <= 0L) {
            return;
        }
        CountDownLatch latch = pendingRestoreLatch;
        if (latch == null) {
            return;
        }
        try {
            latch.await(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void controlCycle() {
        PressureController current = controller;
        if (shuttingDown || current == null || !current.settings().enabled()
                || pausedByWorldModule()) {
            return;
        }

        long started = System.nanoTime();
        evictExpiredPrefetchRequests(started);
        controllerCycles.increment();
        var tpsMonitor = plugin.getTPSMonitor();
        double tps = tpsMonitor == null ? 20.0D : tpsMonitor.getTPS();
        double mspt = tpsMonitor == null ? 0.0D : tpsMonitor.getMSPT();
        int previousPressure = current.pressureLevel();
        int onlinePlayers = safeOnlinePlayerCount();
        int pressure = current.update(tps, mspt, controllerCycles.sum(), onlinePlayers);
        if (pressure != previousPressure) {
            distanceStepsApplied.add(Math.abs(pressure - previousPressure));
        }

        if (pressure != previousPressure || (pressure > 0 && hasRecoverableExternalStates(current))) {
            applyCurrentDistances();
        }

        var analyzer = plugin.getPerformanceAnalyzer();
        if (analyzer != null && analyzer.isEnabled()) {
            analyzer.record(ANALYZER_KEY, System.nanoTime() - started, onlinePlayers);
        }
    }

    private boolean pausedByWorldModule() {
        var worldModule = plugin.getWorldModule();
        return worldModule != null && worldModule.shouldPauseBackgroundWork();
    }

    private boolean hasRecoverableExternalStates(PressureController current) {
        if (current.settings().reclaimAfterCycles() <= 0) {
            return false;
        }
        for (WorldApplyState state : appliedWorldDistances.values()) {
            if (state.hasAnyExternal()) {
                return true;
            }
        }
        for (PlayerApplyState state : appliedPlayerDistances.values()) {
            if (state.externalView()) {
                return true;
            }
        }
        return false;
    }

    private void applyCurrentDistances() {
        PressureController current = controller;
        if (shuttingDown || current == null || !current.settings().enabled() || !isActive()) {
            return;
        }

        final int viewReduction = current.currentViewReduction();
        final int simulationReduction = current.currentSimulationReduction();
        final long expectedGeneration = trackingGeneration;
        for (World world : Bukkit.getWorlds()) {
            if (world == null) {
                continue;
            }
            boolean hasPlayers = !world.getPlayers().isEmpty();
            applyWorldDistances(world,
                    hasPlayers ? viewReduction : 0,
                    hasPlayers ? simulationReduction : 0,
                    expectedGeneration);
        }
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player != null) {
                runForPlayer(player, () -> applyPlayerDistance(player, viewReduction, expectedGeneration));
            }
        }
        refreshDistanceModified();
    }

    private void applyWorldDistances(World world, int viewReduction, int simulationReduction,
                                     long expectedGeneration) {
        PressureController current = controller;
        if (world == null || current == null
                || !shouldApplyTrackedUpdate(shuttingDown, current.settings().enabled(),
                trackingGeneration, expectedGeneration)) {
            return;
        }
        int reclaimCycles = current.settings().reclaimAfterCycles();
        WorldBaseline baseline = captureWorldBaseline(world);
        int targetView = reducedDistance(baseline.viewDistance(), viewReduction);
        int effectiveSendBaseline = baseline.sendViewDistance() >= MIN_DISTANCE
                ? baseline.sendViewDistance() : baseline.viewDistance();
        int targetSend = viewReduction == 0 && baseline.sendViewDistance() == -1
                ? -1 : reducedDistance(effectiveSendBaseline, viewReduction);
        int targetSimulation = reducedDistance(baseline.simulationDistance(), simulationReduction);
        WorldDistanceState target = new WorldDistanceState(targetView, targetSend, targetSimulation);
        WorldDistanceState original = new WorldDistanceState(
                baseline.viewDistance(), baseline.sendViewDistance(), baseline.simulationDistance());
        WorldApplyState previous = appliedWorldDistances.get(world.getUID());

        int beforeView = nativeApi.getWorldViewDistance(world, baseline.viewDistance());
        int beforeSend = nativeApi.getWorldSendViewDistance(world, baseline.sendViewDistance());
        int beforeSimulation = nativeApi.getWorldSimulationDistance(world, baseline.simulationDistance());
        WorldDistanceState beforeState = new WorldDistanceState(beforeView, beforeSend, beforeSimulation);

        if (previous != null && !previous.hasAnyExternal()
                && target.equals(previous.values()) && target.equals(beforeState)) {
            redundantApplySkips.increment();
            return;
        }

        if (previous == null && viewReduction == 0 && simulationReduction == 0) {
            refreshWorldBaseline(world, beforeState);
            return;
        }

        if (previous != null && !previous.ownsAny() && beforeState.equals(previous.values())
                && target.equals(beforeState)) {
            appliedWorldDistances.remove(world.getUID(), previous);
            return;
        }

        AxisCheckResult viewCheck = previous == null
                ? AxisCheckResult.CLEAN
                : resolveExternalAxis(previous.externalView(), previous.values().viewDistance(),
                previous.externalViewStableCycles(), beforeView, reclaimCycles);
        AxisCheckResult sendCheck = previous == null
                ? AxisCheckResult.CLEAN
                : resolveExternalAxis(previous.externalSend(), previous.values().sendViewDistance(),
                previous.externalSendStableCycles(), beforeSend, reclaimCycles);
        AxisCheckResult simulationCheck = previous == null
                ? AxisCheckResult.CLEAN
                : resolveExternalAxis(previous.externalSimulation(), previous.values().simulationDistance(),
                previous.externalSimulationStableCycles(), beforeSimulation, reclaimCycles);

        boolean externalView = viewCheck.external();
        boolean externalSend = sendCheck.external();
        boolean externalSimulation = simulationCheck.external();

        boolean viewWritten = !externalView && beforeView != target.viewDistance()
                && nativeApi.setWorldViewDistance(world, target.viewDistance());
        boolean sendWritten = !externalSend && beforeSend != target.sendViewDistance()
                && nativeApi.setWorldSendViewDistance(world, target.sendViewDistance());
        boolean simulationWritten = !externalSimulation && beforeSimulation != target.simulationDistance()
                && nativeApi.setWorldSimulationDistance(world, target.simulationDistance());

        int actualView = nativeApi.getWorldViewDistance(world, baseline.viewDistance());
        int actualSend = nativeApi.getWorldSendViewDistance(world, baseline.sendViewDistance());
        int actualSimulation = nativeApi.getWorldSimulationDistance(world, baseline.simulationDistance());
        WorldDistanceState actualState = new WorldDistanceState(actualView, actualSend, actualSimulation);

        boolean viewMatches = actualView == target.viewDistance();
        boolean sendMatches = isSendDistanceMatch(target.sendViewDistance(), actualSend, actualView);
        boolean simulationMatches = actualSimulation == target.simulationDistance();

        boolean viewWriteRejected = viewWritten && !viewMatches;
        boolean sendWriteRejected = sendWritten && !sendMatches;
        boolean simulationWriteRejected = simulationWritten && !simulationMatches;

        boolean nextExternalView = externalView || viewWriteRejected;
        boolean nextExternalSend = externalSend || sendWriteRejected;
        boolean nextExternalSimulation = externalSimulation || simulationWriteRejected;

        int nextViewStable = viewWriteRejected ? 0 : viewCheck.stableCycles();
        int nextSendStable = sendWriteRejected ? 0 : sendCheck.stableCycles();
        int nextSimulationStable = simulationWriteRejected ? 0 : simulationCheck.stableCycles();

        boolean ownsView = !nextExternalView && ((viewWritten && viewMatches)
                || (previous != null && previous.ownsView() && actualView == previous.values().viewDistance()));
        boolean ownsSend = !nextExternalSend && ((sendWritten && sendMatches)
                || (previous != null && previous.ownsSend() && actualSend == previous.values().sendViewDistance()));
        boolean ownsSimulation = !nextExternalSimulation && ((simulationWritten && simulationMatches)
                || (previous != null && previous.ownsSimulation()
                && actualSimulation == previous.values().simulationDistance()));

        boolean fullyRestored = !nextExternalView && !nextExternalSend && !nextExternalSimulation
                && actualState.equals(original);
        if (fullyRestored || (viewReduction == 0 && simulationReduction == 0
                && !ownsView && !ownsSend && !ownsSimulation)) {
            appliedWorldDistances.remove(world.getUID());
        } else {
            appliedWorldDistances.put(world.getUID(), new WorldApplyState(
                    actualState,
                    ownsView, ownsSend, ownsSimulation,
                    nextExternalView, nextExternalSend, nextExternalSimulation,
                    nextViewStable, nextSendStable, nextSimulationStable
            ));
        }

        boolean viewSatisfied = nextExternalView || viewMatches;
        boolean sendSatisfied = nextExternalSend || sendMatches;
        boolean simulationSatisfied = nextExternalSimulation || simulationMatches;
        if (!(viewSatisfied && sendSatisfied && simulationSatisfied)) {
            logPartialFineOnce(lastPartialWorldLogNanos,
                    "Native world distance target is only partially applied; will retry.");
        }
    }

    private void applyPlayerDistance(Player player, int viewReduction, long expectedGeneration) {
        PressureController current = controller;
        if (player == null || !player.isOnline() || current == null
                || !shouldApplyTrackedUpdate(shuttingDown, current.settings().enabled(),
                trackingGeneration, expectedGeneration)) {
            return;
        }
        if (!nativeApi.supportsPlayerViewDistance()) {
            return;
        }

        int reclaimCycles = current.settings().reclaimAfterCycles();
        WorldBaseline worldBaseline = worldBaselineFor(player.getWorld());
        PlayerBaseline baseline = capturePlayerBaseline(player, worldBaseline);
        PlayerApplyState previous = appliedPlayerDistances.get(player.getUniqueId());

        boolean worldManaged = viewReduction == 0
                || baseline.viewDistance() < MIN_DISTANCE
                || isManagedByNetherModule(player);
        if (worldManaged) {
            if (previous != null) {
                restorePlayerBaseline(player, baseline, worldBaseline, previous);
            }
            return;
        }

        int baseView = baseline.viewDistance();
        int targetView = reducedDistance(baseView, viewReduction);
        int beforePlayerView = nativeApi.getPlayerViewDistance(player, baseView);

        if (previous != null && !previous.externalView()
                && targetView == previous.viewDistance() && targetView == beforePlayerView) {
            redundantApplySkips.increment();
            return;
        }

        AxisCheckResult viewCheck = previous == null
                ? AxisCheckResult.CLEAN
                : resolveExternalAxis(previous.externalView(), previous.viewDistance(),
                previous.externalStableCycles(), beforePlayerView, reclaimCycles);
        boolean externalView = viewCheck.external();

        boolean viewWritten = !externalView && beforePlayerView != targetView
                && nativeApi.setPlayerViewDistance(player, targetView);
        int actualPlayerView = nativeApi.getPlayerViewDistance(player, baseView);
        boolean viewMatches = actualPlayerView == targetView;
        boolean viewWriteRejected = viewWritten && !viewMatches;
        boolean nextExternalView = externalView || viewWriteRejected;
        int nextStableCycles = viewWriteRejected ? 0 : viewCheck.stableCycles();

        boolean ownsView = !nextExternalView && ((viewWritten && viewMatches)
                || (previous != null && previous.ownsView() && actualPlayerView == previous.viewDistance()));
        if (!nextExternalView && !ownsView && actualPlayerView == baseView) {
            appliedPlayerDistances.remove(player.getUniqueId());
            return;
        }
        appliedPlayerDistances.put(player.getUniqueId(), new PlayerApplyState(
                actualPlayerView, ownsView, nextExternalView, nextStableCycles));
        if (!nextExternalView && !viewMatches) {
            logPartialFineOnce(lastPartialPlayerLogNanos,
                    "Player view distance target was not accepted; will retry.");
        }
    }

    private void restorePlayerBaseline(Player player, PlayerBaseline baseline,
                                       WorldBaseline worldBaseline, PlayerApplyState applied) {
        int restoreTarget = resolvePlayerRestoreDistance(baseline.viewDistance());
        int observed = nativeApi.getPlayerViewDistance(player, restoreTarget);
        if (shouldRestoreAxis(applied.ownsView(), observed, applied.viewDistance())
                && isRestorableDistance(restoreTarget)) {
            if (nativeApi.setPlayerViewDistance(player, restoreTarget)
                    && restoreTarget == -1
                    && nativeApi.getPlayerViewDistance(player, -1) != -1) {
                nativeApi.setPlayerViewDistance(player, clampDistance(worldBaseline.viewDistance()));
            }
        }
        appliedPlayerDistances.remove(player.getUniqueId(), applied);
    }

    private boolean isManagedByNetherModule(Player player) {
        NetherChunkProtectionModule nether = plugin.getNetherChunkModule();
        return nether != null && nether.isPlayerSendViewDistanceManaged(player);
    }

    private void refreshWorldBaseline(World world, WorldDistanceState observed) {
        if (observed == null) {
            return;
        }
        worldBaselines.put(world.getUID(), new WorldBaseline(
                clampDistance(observed.viewDistance()),
                normalizeBaselineSendDistance(observed.sendViewDistance()),
                clampDistance(observed.simulationDistance())));
    }

    private WorldBaseline captureWorldBaseline(World world) {
        return worldBaselines.computeIfAbsent(world.getUID(), ignored -> {
            int view = clampDistance(nativeApi.getWorldViewDistance(world, serverViewBaseline));
            int send = normalizeBaselineSendDistance(nativeApi.getWorldSendViewDistance(world, view));
            int simulation = clampDistance(nativeApi.getWorldSimulationDistance(world, serverSimulationBaseline));
            return new WorldBaseline(view, send, simulation);
        });
    }

    private PlayerBaseline capturePlayerBaseline(Player player, WorldBaseline worldBaseline) {
        return playerBaselines.computeIfAbsent(player.getUniqueId(), ignored -> {
            World world = player.getWorld();
            int currentWorldView = world == null
                    ? worldBaseline.viewDistance()
                    : nativeApi.getWorldViewDistance(world, worldBaseline.viewDistance());
            int observedPlayerView = nativeApi.getPlayerViewDistance(player, -1);
            return new PlayerBaseline(resolveCapturedPlayerBaseline(
                    observedPlayerView, currentWorldView, worldBaseline.viewDistance()));
        });
    }

    private WorldBaseline worldBaselineFor(World world) {
        if (world == null) {
            return new WorldBaseline(serverViewBaseline, -1, serverSimulationBaseline);
        }
        WorldBaseline baseline = worldBaselines.get(world.getUID());
        return baseline != null ? baseline : captureWorldBaseline(world);
    }

    private void restoreAndClearTracking(boolean forShutdown) {
        if (!isDistanceModified()) {
            clearTracking();
            return;
        }
        if (!foliaServer) {
            restoreAllWorldsSynchronously();
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (player == null) {
                    continue;
                }
                PlayerBaseline baseline = playerBaselines.get(player.getUniqueId());
                PlayerApplyState applied = appliedPlayerDistances.get(player.getUniqueId());
                if (baseline != null && applied != null) {
                    restorePlayerBaseline(player, baseline, worldBaselineFor(player.getWorld()), applied);
                }
            }
            clearTracking();
            return;
        }

        final long restoreGeneration = trackingGeneration;
        final CountDownLatch restoreLatch = new CountDownLatch(1);
        pendingRestoreLatch = restoreLatch;
        final AtomicInteger pendingRestores = new AtomicInteger(1);
        final AtomicBoolean finalized = new AtomicBoolean(false);
        final AtomicBoolean preserveWorldTracking = new AtomicBoolean(false);
        final Runnable completeRestore = () -> {
            if (pendingRestores.decrementAndGet() == 0 && finalized.compareAndSet(false, true)) {
                try {
                    if (preserveWorldTracking.get()) {
                        clearNonWorldTrackingIfGeneration(restoreGeneration);
                    } else {
                        clearTrackingIfGeneration(restoreGeneration);
                    }
                } finally {
                    restoreLatch.countDown();
                }
            }
        };

        boolean hasOwnedWorldDistances = hasAnyOwnedWorldDistances();
        if (hasOwnedWorldDistances) {
            if (isGlobalTickThread()) {
                restoreAllWorldsSynchronously();
            } else if (plugin.isEnabled()) {
                pendingRestores.incrementAndGet();
                TaskHandle handle = plugin.getSchedulerAdapter().runGlobal(() -> {
                    try {
                        restoreAllWorldsSynchronously();
                    } finally {
                        completeRestore.run();
                    }
                });
                if (handle == null || handle.isCancelled()) {
                    pendingRestores.decrementAndGet();
                    preserveWorldTracking.set(forShutdown);
                    plugin.getLogger().warning("Could not schedule global world distance restoration on Folia; "
                            + "modified world distances may stay reduced.");
                }
            } else {
                preserveWorldTracking.set(forShutdown);
                plugin.getLogger().warning("Folia plugin is already disabled before global world distance "
                        + "restoration could be scheduled; keeping world baselines for unload restoration.");
            }
        }

        int unscheduledPlayers = 0;
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player == null || !player.isOnline()) {
                continue;
            }
            PlayerBaseline baseline = playerBaselines.get(player.getUniqueId());
            PlayerApplyState applied = appliedPlayerDistances.get(player.getUniqueId());
            if (baseline == null || applied == null || !applied.ownsView()) {
                continue;
            }
            int restoreTarget = resolvePlayerRestoreDistance(baseline.viewDistance());
            if (isOwnedByCurrentRegion(player)) {
                restorePlayerView(player, applied, restoreTarget);
            } else if (plugin.isEnabled()) {
                pendingRestores.incrementAndGet();
                TaskHandle handle = plugin.getSchedulerAdapter().runEntity(player, () -> {
                    try {
                        restorePlayerView(player, applied, restoreTarget);
                    } finally {
                        completeRestore.run();
                    }
                }, completeRestore);
                if (handle == null || handle.isCancelled()) {
                    pendingRestores.decrementAndGet();
                    unscheduledPlayers++;
                }
            } else {
                unscheduledPlayers++;
            }
        }
        if (unscheduledPlayers > 0) {
            plugin.getLogger().warning("Could not schedule Folia entity distance restoration for "
                    + unscheduledPlayers + " player(s)" + (forShutdown ? " during plugin disable." : "."));
        }

        completeRestore.run();
    }

    private void restorePlayerView(Player player, PlayerApplyState applied, int restoreTarget) {
        if (player == null || !player.isOnline()) {
            return;
        }
        int observed = nativeApi.getPlayerViewDistance(player, restoreTarget);
        if (shouldRestoreAxis(applied.ownsView(), observed, applied.viewDistance())
                && isRestorableDistance(restoreTarget)) {
            if (nativeApi.setPlayerViewDistance(player, restoreTarget)
                    && restoreTarget == -1
                    && nativeApi.getPlayerViewDistance(player, -1) != -1) {
                nativeApi.setPlayerViewDistance(player,
                        clampDistance(worldBaselineFor(player.getWorld()).viewDistance()));
            }
        }
        appliedPlayerDistances.remove(player.getUniqueId(), applied);
    }

    private boolean hasAnyOwnedWorldDistances() {
        for (WorldApplyState state : appliedWorldDistances.values()) {
            if (state.ownsAny()) {
                return true;
            }
        }
        return false;
    }

    private boolean hasAnyOwnedPlayerViews() {
        for (PlayerApplyState state : appliedPlayerDistances.values()) {
            if (state.ownsView()) {
                return true;
            }
        }
        return false;
    }

    private boolean isDistanceModified() {
        return distanceModified || hasAnyOwnedWorldDistances() || hasAnyOwnedPlayerViews();
    }

    private void refreshDistanceModified() {
        distanceModified = hasAnyOwnedWorldDistances() || hasAnyOwnedPlayerViews();
    }

    private void restoreAllWorldsSynchronously() {
        for (World world : Bukkit.getWorlds()) {
            if (world != null) {
                restoreSingleWorld(world);
            }
        }
    }

    private void restoreSingleWorld(World world) {
        UUID worldId = world.getUID();
        WorldBaseline baseline = worldBaselines.get(worldId);
        WorldApplyState applied = appliedWorldDistances.get(worldId);
        if (baseline == null || applied == null) {
            return;
        }

        WorldRestorePlan plan = planWorldRestore(
                applied.ownsView(), applied.ownsSend(), applied.ownsSimulation(),
                baseline.viewDistance(), baseline.sendViewDistance(), baseline.simulationDistance(),
                nativeApi.getWorldViewDistance(world, baseline.viewDistance()),
                nativeApi.getWorldSendViewDistance(world, baseline.sendViewDistance()),
                nativeApi.getWorldSimulationDistance(world, baseline.simulationDistance()),
                applied.values().viewDistance(), applied.values().sendViewDistance(),
                applied.values().simulationDistance()
        );
        if (plan.restoreView()) {
            nativeApi.setWorldViewDistance(world, baseline.viewDistance());
        }
        if (plan.restoreSend()) {
            nativeApi.setWorldSendViewDistance(world, baseline.sendViewDistance());
        }
        if (plan.restoreSimulation()) {
            nativeApi.setWorldSimulationDistance(world, baseline.simulationDistance());
        }
        appliedWorldDistances.remove(worldId, applied);
    }

    private void runGlobalIfNeeded(Runnable action) {
        if (action == null) {
            return;
        }
        if (!foliaServer || isGlobalTickThread()) {
            action.run();
        } else if (!shuttingDown && plugin.isEnabled()) {
            plugin.getSchedulerAdapter().runGlobal(action);
        }
    }

    private boolean isGlobalTickThread() {
        if (!foliaServer || isGlobalTickThreadMethod == null) {
            return !foliaServer;
        }
        return invokeBoolean(isGlobalTickThreadMethod, null);
    }

    private boolean isOwnedByCurrentRegion(Entity entity) {
        if (!foliaServer || isOwnedByCurrentRegionMethod == null || entity == null) {
            return !foliaServer;
        }
        return invokeBoolean(isOwnedByCurrentRegionMethod, entity);
    }

    private boolean invokeBoolean(Method method, Object receiver) {
        try {
            Object result = receiver == null ? method.invoke(null) : method.invoke(null, receiver);
            return result instanceof Boolean flag && flag;
        } catch (ReflectiveOperationException | RuntimeException exception) {
            return false;
        }
    }

    private void runForPlayer(Player player, Runnable action) {
        if (foliaServer) {
            if (shuttingDown || !plugin.isEnabled()) {
                return;
            }
            plugin.getSchedulerAdapter().runEntity(player, action);
        } else {
            action.run();
        }
    }

    public int trimCaches() {
        if (shuttingDown || foliaServer) {
            return 0;
        }
        int before = trackedStateSize();
        worldBaselines.keySet().removeIf(id -> Bukkit.getWorld(id) == null);
        appliedWorldDistances.keySet().removeIf(id -> Bukkit.getWorld(id) == null);
        playerBaselines.keySet().removeIf(id -> Bukkit.getPlayer(id) == null);
        appliedPlayerDistances.keySet().removeIf(id -> Bukkit.getPlayer(id) == null);
        lastPrefetchNanosByPlayer.keySet().removeIf(id -> Bukkit.getPlayer(id) == null);
        evictExpiredPrefetchRequests(System.nanoTime());
        refreshDistanceModified();
        return Math.max(0, before - trackedStateSize());
    }

    private int trackedStateSize() {
        return worldBaselines.size() + appliedWorldDistances.size() + playerBaselines.size()
                + appliedPlayerDistances.size() + lastPrefetchNanosByPlayer.size() + prefetchInFlight.size();
    }

    private void evictExpiredPrefetchRequests(long nowNanos) {
        if (prefetchInFlight.isEmpty()) {
            return;
        }
        prefetchInFlight.entrySet().removeIf(entry -> nowNanos - entry.getValue().createdAtNanos() > PREFETCH_TTL_NANOS);
    }

    private void clearTrackingIfGeneration(long expectedGeneration) {
        synchronized (this) {
            if (trackingGeneration == expectedGeneration) {
                clearTracking();
            }
        }
    }

    private void clearNonWorldTrackingIfGeneration(long expectedGeneration) {
        synchronized (this) {
            if (trackingGeneration == expectedGeneration) {
                trackingGeneration++;
                playerBaselines.clear();
                appliedPlayerDistances.clear();
                prefetchInFlight.clear();
                lastPrefetchNanosByPlayer.clear();
                refreshDistanceModified();
            }
        }
    }

    private void clearTracking() {
        synchronized (this) {
            trackingGeneration++;
            worldBaselines.clear();
            playerBaselines.clear();
            appliedWorldDistances.clear();
            appliedPlayerDistances.clear();
            prefetchInFlight.clear();
            lastPrefetchNanosByPlayer.clear();
            distanceModified = false;
        }
    }

    private void logPartialFineOnce(AtomicLong lastLogNanos, String message) {
        long now = System.nanoTime();
        long previous = lastLogNanos.get();
        if (previous != 0L && now - previous < PARTIAL_LOG_COOLDOWN_NANOS) {
            return;
        }
        if (lastLogNanos.compareAndSet(previous, now)) {
            plugin.getLogger().fine(message);
        }
    }

    private void registerPrefetchListener() {
        unregisterPrefetchListener();
        PressureSettings settings = currentSettings();
        if (settings == null || !settings.enablePrefetch() || !isPrefetchAvailable()) {
            return;
        }
        Listener listener = new PrefetchListener();
        prefetchListener = listener;
        Bukkit.getPluginManager().registerEvents(listener, plugin);
    }

    private void unregisterPrefetchListener() {
        Listener listener = prefetchListener;
        prefetchListener = null;
        if (listener != null) {
            HandlerList.unregisterAll(listener);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPluginDisable(PluginDisableEvent event) {
        if (event != null && plugin.equals(event.getPlugin())) {
            prepareShutdown();
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerJoin(PlayerJoinEvent event) {
        if (!isActive()) {
            return;
        }
        Player player = event.getPlayer();
        snapshotAndApply(player);
        applyWorldSnapshot(player.getWorld());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        playerBaselines.remove(id);
        appliedPlayerDistances.remove(id);
        lastPrefetchNanosByPlayer.remove(id);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onWorldLoad(WorldLoadEvent event) {
        if (!isActive()) {
            return;
        }
        applyWorldSnapshot(event.getWorld());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        World world = event.getWorld();
        UUID id = world.getUID();
        worldBaselines.remove(id);
        appliedWorldDistances.remove(id);
        prefetchInFlight.keySet().removeIf(key -> key.worldId().equals(id));
        refreshDistanceModified();
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerChangedWorld(PlayerChangedWorldEvent event) {
        if (!isActive()) {
            return;
        }
        Player player = event.getPlayer();
        snapshotAndApply(player);
        applyWorldSnapshot(player.getWorld());
    }

    private void snapshotAndApply(Player player) {
        PressureController current = controller;
        if (current == null) {
            return;
        }
        int viewReduction = current.currentViewReduction();
        long expectedGeneration = trackingGeneration;
        runForPlayer(player, () -> applyPlayerDistance(player, viewReduction, expectedGeneration));
    }

    private void applyWorldSnapshot(World world) {
        PressureController current = controller;
        if (world == null || current == null) {
            return;
        }
        int viewReduction = current.currentViewReduction();
        int simulationReduction = current.currentSimulationReduction();
        long expectedGeneration = trackingGeneration;
        runGlobalIfNeeded(() -> applyWorldDistances(world, viewReduction, simulationReduction, expectedGeneration));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(ChunkLoadEvent event) {
        if (!isActive()) {
            return;
        }
        chunkLoadEvents.increment();
        if (event.isNewChunk()) {
            newlyGeneratedChunkLoads.increment();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent event) {
        if (isActive()) {
            chunkUnloadEvents.increment();
        }
    }

    private boolean isActive() {
        PressureController current = controller;
        return !shuttingDown && current != null && current.settings().enabled();
    }

    private PressureSettings currentSettings() {
        PressureController current = controller;
        return current == null ? null : current.settings();
    }

    static boolean shouldApplyTrackedUpdate(boolean shuttingDown, boolean enabled,
                                            long currentGeneration, long expectedGeneration) {
        return !shuttingDown && enabled && currentGeneration == expectedGeneration;
    }

    private int safeOnlinePlayerCount() {
        try {
            return Bukkit.getOnlinePlayers().size();
        } catch (RuntimeException exception) {
            return 0;
        }
    }

    static AxisCheckResult resolveExternalAxis(boolean alreadyExternal, int lastObservedValue,
                                               int stableCycles, int currentValue, int reclaimAfterCycles) {
        if (!alreadyExternal) {
            return lastObservedValue != currentValue
                    ? new AxisCheckResult(true, 0)
                    : AxisCheckResult.CLEAN;
        }
        if (reclaimAfterCycles <= 0 || lastObservedValue != currentValue) {
            return new AxisCheckResult(true, 0);
        }
        int nextStable = stableCycles + 1;
        if (nextStable >= reclaimAfterCycles) {
            return AxisCheckResult.CLEAN;
        }
        return new AxisCheckResult(true, nextStable);
    }

    static boolean shouldRestoreAxis(boolean ownsAxis, int currentObserved, int lastApplied) {
        return ownsAxis && currentObserved == lastApplied;
    }

    static int resolveCapturedPlayerBaseline(int observedPlayerView, int currentWorldView, int worldBaselineView) {
        if (observedPlayerView < MIN_DISTANCE) {
            return -1;
        }
        if (observedPlayerView == currentWorldView || observedPlayerView == worldBaselineView) {
            return -1;
        }
        return clampDistance(observedPlayerView);
    }

    static int resolvePlayerRestoreDistance(int baselineView) {
        return baselineView < MIN_DISTANCE ? -1 : clampDistance(baselineView);
    }

    static WorldRestorePlan planWorldRestore(boolean ownsView, boolean ownsSend, boolean ownsSimulation,
                                             int baselineView, int baselineSend, int baselineSimulation,
                                             int currentView, int currentSend, int currentSimulation,
                                             int appliedView, int appliedSend, int appliedSimulation) {
        boolean restoreView = shouldRestoreAxis(ownsView, currentView, appliedView) && baselineView != appliedView;
        boolean restoreSend = shouldRestoreAxis(ownsSend, currentSend, appliedSend) && baselineSend != appliedSend;
        boolean restoreSimulation = shouldRestoreAxis(ownsSimulation, currentSimulation, appliedSimulation)
                && baselineSimulation != appliedSimulation;
        return new WorldRestorePlan(restoreView, restoreSend, restoreSimulation);
    }

    private static boolean isSendDistanceMatch(int targetSend, int actualSend, int actualView) {
        if (targetSend == -1) {
            return actualSend == -1 || actualSend == actualView;
        }
        return actualSend == targetSend;
    }

    private static boolean isRestorableDistance(int distance) {
        return distance == -1 || distance >= MIN_DISTANCE;
    }

    private static int reducedDistance(int baseline, int reduction) {
        return Math.max(MIN_DISTANCE, Math.min(MAX_DISTANCE, baseline) - Math.max(0, reduction));
    }

    private static int normalizeBaselineSendDistance(int distance) {
        return distance == -1 ? -1 : clampDistance(distance);
    }

    private static int clampDistance(int distance) {
        return Math.max(MIN_DISTANCE, Math.min(MAX_DISTANCE, distance));
    }

    private static int readServerViewDistance() {
        try {
            return Bukkit.getViewDistance();
        } catch (RuntimeException exception) {
            return 8;
        }
    }

    private int readServerSimulationDistance() {
        try {
            for (World world : Bukkit.getWorlds()) {
                if (world != null) {
                    return nativeApi.getWorldSimulationDistance(world, serverViewBaseline);
                }
            }
        } catch (RuntimeException exception) {
            plugin.getLogger().log(Level.FINE,
                    "Could not read the initial simulation distance; using the view distance as fallback.", exception);
        }
        return serverViewBaseline;
    }

    public boolean isEnabled() {
        return isActive();
    }

    public boolean isPrefetchAvailable() {
        return !foliaServer && nativeApi.supportsAsyncChunkRequests();
    }

    public boolean isFoliaServer() {
        return foliaServer;
    }

    private WorldDistanceState representativeWorldState() {
        var worlds = Bukkit.getWorlds();
        if (!worlds.isEmpty() && worlds.get(0) != null) {
            WorldApplyState main = appliedWorldDistances.get(worlds.get(0).getUID());
            if (main != null) {
                return main.values();
            }
        }
        WorldDistanceState widest = null;
        for (WorldApplyState state : appliedWorldDistances.values()) {
            if (widest == null || state.values().viewDistance() > widest.viewDistance()) {
                widest = state.values();
            }
        }
        return widest;
    }

    public int getCurrentViewDistance() {
        WorldDistanceState state = representativeWorldState();
        if (state != null) {
            return state.viewDistance();
        }
        PressureController current = controller;
        return reducedDistance(serverViewBaseline, current == null ? 0 : current.currentViewReduction());
    }

    public int getCurrentSimulationDistance() {
        WorldDistanceState state = representativeWorldState();
        if (state != null) {
            return state.simulationDistance();
        }
        PressureController current = controller;
        return reducedDistance(serverSimulationBaseline, current == null ? 0 : current.currentSimulationReduction());
    }

    public int getPressureLevel() {
        PressureController current = controller;
        return current == null ? 0 : current.pressureLevel();
    }

    public int getMaxPressureLevel() {
        return MAX_PRESSURE_LEVEL;
    }

    public boolean isChunkOptimizerEnabled() {
        PressureSettings settings = currentSettings();
        return settings != null && settings.enabled();
    }

    public long getControllerCycles() { return controllerCycles.sum(); }
    public long getDistanceStepsApplied() { return distanceStepsApplied.sum(); }
    public long getRedundantApplySkips() { return redundantApplySkips.sum(); }
    public long getChunkLoadEvents() { return chunkLoadEvents.sum(); }
    public long getChunkUnloadEvents() { return chunkUnloadEvents.sum(); }
    public long getNewlyGeneratedChunkLoads() { return newlyGeneratedChunkLoads.sum(); }
    public long getPrefetchRequests() { return prefetchRequests.sum(); }
    public long getPrefetchCompletions() { return prefetchCompletions.sum(); }
    public long getPrefetchMisses() { return prefetchMisses.sum(); }
    public long getPrefetchFailures() { return prefetchFailures.sum(); }
    public long getPrefetchSkipped() { return prefetchSkipped.sum(); }
    public int getPrefetchInFlight() { return prefetchInFlight.size(); }

    private final class PrefetchListener implements Listener {

        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        public void onPlayerMove(PlayerMoveEvent event) {
            PressureSettings settings = currentSettings();
            if (shuttingDown || settings == null || !settings.enabled() || !settings.enablePrefetch()
                    || foliaServer || !nativeApi.supportsAsyncChunkRequests()) {
                return;
            }
            var from = event.getFrom();
            var to = event.getTo();
            if (to == null || from.getWorld() == null || from.getWorld() != to.getWorld()) {
                return;
            }

            int fromChunkX = from.getBlockX() >> 4;
            int fromChunkZ = from.getBlockZ() >> 4;
            int toChunkX = to.getBlockX() >> 4;
            int toChunkZ = to.getBlockZ() >> 4;
            if (fromChunkX == toChunkX && fromChunkZ == toChunkZ) {
                return;
            }

            long now = System.nanoTime();
            if (Math.abs((long) to.getBlockX() - from.getBlockX()) > 32L
                    || Math.abs((long) to.getBlockZ() - from.getBlockZ()) > 32L) {
                prefetchSkipped.increment();
                return;
            }

            Long last = lastPrefetchNanosByPlayer.get(event.getPlayer().getUniqueId());
            if (last != null && now - last < TimeUnit.MILLISECONDS.toNanos(settings.prefetchCooldownMillis())) {
                prefetchSkipped.increment();
                return;
            }

            var monitor = plugin.getTPSMonitor();
            double tps = monitor == null ? 20.0D : monitor.getTPS();
            if (!Double.isFinite(tps) || tps < settings.prefetchMinTps()) {
                prefetchSkipped.increment();
                return;
            }

            int deltaChunkX = Integer.compare(toChunkX, fromChunkX);
            int deltaChunkZ = Integer.compare(toChunkZ, fromChunkZ);
            int moveBlockX = to.getBlockX() - from.getBlockX();
            int moveBlockZ = to.getBlockZ() - from.getBlockZ();
            int stepX = deltaChunkX != 0 ? deltaChunkX : Integer.compare(moveBlockX, 0);
            int stepZ = deltaChunkZ != 0 ? deltaChunkZ : Integer.compare(moveBlockZ, 0);
            World world = to.getWorld();
            if (world == null) {
                prefetchSkipped.increment();
                return;
            }
            int playerViewDistance = clampDistance(nativeApi.getPlayerViewDistance(
                    event.getPlayer(), worldBaselineFor(world).viewDistance()));
            int lookahead = playerViewDistance + 1;
            int targetChunkX;
            int targetChunkZ;
            if (Math.abs(moveBlockX) >= Math.abs(moveBlockZ)) {
                targetChunkX = toChunkX + stepX * lookahead;
                targetChunkZ = toChunkZ;
            } else {
                targetChunkX = toChunkX;
                targetChunkZ = toChunkZ + stepZ * lookahead;
            }

            if (world.isChunkLoaded(targetChunkX, targetChunkZ)) {
                prefetchSkipped.increment();
                return;
            }

            if (prefetchInFlight.size() >= MAX_PREFETCH_IN_FLIGHT) {
                evictExpiredPrefetchRequests(now);
                if (prefetchInFlight.size() >= MAX_PREFETCH_IN_FLIGHT) {
                    prefetchSkipped.increment();
                    return;
                }
            }

            ChunkRequestKey key = new ChunkRequestKey(world.getUID(), targetChunkX, targetChunkZ);
            PrefetchEntry entry = new PrefetchEntry(now);
            if (prefetchInFlight.putIfAbsent(key, entry) != null) {
                prefetchSkipped.increment();
                return;
            }
            lastPrefetchNanosByPlayer.put(event.getPlayer().getUniqueId(), now);
            prefetchRequests.increment();
            try {
                nativeApi.requestExistingChunk(world, targetChunkX, targetChunkZ, chunk -> {
                    prefetchInFlight.remove(key, entry);
                    PressureSettings latest = currentSettings();
                    if (shuttingDown || latest == null || !latest.enabled()) {
                        return;
                    }
                    if (chunk == null) {
                        prefetchMisses.increment();
                    } else {
                        prefetchCompletions.increment();
                    }
                });
            } catch (RuntimeException | LinkageError exception) {
                prefetchInFlight.remove(key, entry);
                prefetchFailures.increment();
                nativeApi.logPrefetchFailureOnce(exception);
            }
        }
    }

    private static Method findBukkitMethod(String name, Class<?>... parameterTypes) {
        try {
            return Bukkit.class.getMethod(name, parameterTypes);
        } catch (NoSuchMethodException | SecurityException exception) {
            return null;
        }
    }

    record AxisCheckResult(boolean external, int stableCycles) {
        static final AxisCheckResult CLEAN = new AxisCheckResult(false, 0);
    }

    record WorldRestorePlan(boolean restoreView, boolean restoreSend, boolean restoreSimulation) {
    }

    private record WorldBaseline(int viewDistance, int sendViewDistance, int simulationDistance) {}
    private record PlayerBaseline(int viewDistance) {}
    private record PlayerApplyState(int viewDistance, boolean ownsView, boolean externalView, int externalStableCycles) {}
    private record WorldDistanceState(int viewDistance, int sendViewDistance, int simulationDistance) {}
    private record WorldApplyState(WorldDistanceState values, boolean ownsView, boolean ownsSend,
                                   boolean ownsSimulation, boolean externalView, boolean externalSend,
                                   boolean externalSimulation, int externalViewStableCycles,
                                   int externalSendStableCycles, int externalSimulationStableCycles) {
        boolean hasAnyExternal() {
            return externalView || externalSend || externalSimulation;
        }

        boolean ownsAny() {
            return ownsView || ownsSend || ownsSimulation;
        }
    }
    private record ChunkRequestKey(UUID worldId, int x, int z) {}
    private record PrefetchEntry(long createdAtNanos) {}
}
