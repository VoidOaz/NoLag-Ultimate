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

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.logging.Level;

public final class ChunkOptimizationModule implements Listener {
    private static final int MIN_DISTANCE = 2;
    private static final int MIN_SAFE_SIMULATION_DISTANCE = 4;
    private static final int MAX_DISTANCE = 32;
    private static final int MAX_PRESSURE_LEVEL = PressureSettings.MAX_PRESSURE_LEVEL;
    private static final long PREFETCH_TTL_NANOS = TimeUnit.SECONDS.toNanos(30L);
    private static final long PARTIAL_LOG_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(60L);
    private static final int MAX_PREFETCH_IN_FLIGHT = 64;
    private static final String ANALYZER_KEY = "ChunkNative";
    private static final String BASELINE_RECOVERY_FILE = "chunk-baselines.properties";

    private final NoLag plugin;
    private final boolean foliaServer;
    private final NativeChunkApi nativeApi;
    private final Method isGlobalTickThreadMethod;
    private final Method isOwnedByCurrentRegionMethod;
    private final Object baselineFileLock = new Object();
    private final AtomicLong baselineWriteSequence = new AtomicLong();
    private final AtomicLong latestBaselineWriteSequence = new AtomicLong();

    private final ConcurrentMap<UUID, WorldBaseline> worldBaselines = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, WorldBaseline> orphanedCrashBaselines = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, PlayerBaseline> playerBaselines = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, WorldApplyState> appliedWorldDistances = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, PlayerApplyState> appliedPlayerDistances = new ConcurrentHashMap<>();

    private final ConcurrentMap<ChunkRequestKey, PrefetchEntry> prefetchInFlight = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, Long> lastPrefetchNanosByPlayer = new ConcurrentHashMap<>();
    private final AtomicLong lastPartialWorldLogNanos = new AtomicLong(Long.MIN_VALUE);
    private final AtomicLong lastPartialPlayerLogNanos = new AtomicLong(Long.MIN_VALUE);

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

    public ChunkOptimizationModule(NoLag plugin) {
        if (plugin == null) {
            throw new IllegalArgumentException("plugin cannot be null");
        }
        this.plugin = plugin;
        this.foliaServer = plugin.getSchedulerAdapter().isFolia();
        this.nativeApi = new NativeChunkApi(plugin.getLogger());
        this.isGlobalTickThreadMethod = foliaServer ? findBukkitMethod("isGlobalTickThread") : null;
        this.isOwnedByCurrentRegionMethod = foliaServer
                ? findBukkitMethod("isOwnedByCurrentRegion", Entity.class) : null;
        this.controller = new PressureController(PressureSettings.load(plugin.getConfig()));
    }

    public void reload() {
        startTasks();
    }

    public void startTasks() {
        boolean onRequiredThread = foliaServer ? isGlobalTickThread() : Bukkit.isPrimaryThread();
        if (!onRequiredThread && !shuttingDown && plugin.isEnabled()) {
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

        recoverOrphanedCrashBaselines();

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

        boolean pendingIdleRestore = pressure == 0
                && (hasAnyOwnedWorldDistances() || hasAnyOwnedPlayerViews());
        if (pressure != previousPressure || pendingIdleRestore
                || (pressure > 0 && hasRecoverableExternalStates(current))) {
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
        if (current == null || current.settings().reclaimAfterCycles() <= 0) {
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
        if (!foliaServer) {
            for (World world : Bukkit.getWorlds()) {
                boolean hasPlayers = !world.getPlayers().isEmpty();
                applyWorldDistances(world,
                        hasPlayers ? viewReduction : 0,
                        hasPlayers ? simulationReduction : 0,
                        expectedGeneration);
            }
            for (Player player : Bukkit.getOnlinePlayers()) {
                applyPlayerDistance(player, viewReduction, expectedGeneration);
            }
            refreshDistanceModified();
            return;
        }

        List<Player> onlinePlayers = new ArrayList<>(Bukkit.getOnlinePlayers());
        if (onlinePlayers.isEmpty()) {
            for (World world : Bukkit.getWorlds()) {
                applyWorldDistances(world, 0, 0, expectedGeneration);
            }
            refreshDistanceModified();
            return;
        }

        Set<UUID> populatedWorldIds = ConcurrentHashMap.newKeySet();
        AtomicInteger remaining = new AtomicInteger(onlinePlayers.size());
        Runnable finishAll = () -> {
            if (remaining.decrementAndGet() == 0) {
                runGlobalIfNeeded(() -> {
                    PressureController latest = controller;
                    if (latest == null
                            || !shouldApplyTrackedUpdate(shuttingDown, latest.settings().enabled(),
                            trackingGeneration, expectedGeneration)) {
                        refreshDistanceModified();
                        return;
                    }
                    for (World world : Bukkit.getWorlds()) {
                        boolean hasPlayers = populatedWorldIds.contains(world.getUID());
                        applyWorldDistances(world,
                                hasPlayers ? viewReduction : 0,
                                hasPlayers ? simulationReduction : 0,
                                expectedGeneration);
                    }
                    refreshDistanceModified();
                });
            }
        };

        for (Player player : onlinePlayers) {
            AtomicBoolean completed = new AtomicBoolean(false);
            Runnable markDone = () -> {
                if (completed.compareAndSet(false, true)) {
                    finishAll.run();
                }
            };
            if (shuttingDown || !plugin.isEnabled()) {
                markDone.run();
                continue;
            }
            TaskHandle handle = plugin.getSchedulerAdapter().runEntity(player, () -> {
                try {
                    if (player.isOnline()) {
                        World playerWorld = player.getWorld();
                        if (playerWorld != null) {
                            populatedWorldIds.add(playerWorld.getUID());
                        }
                    }
                    applyPlayerDistance(player, viewReduction, expectedGeneration);
                } finally {
                    markDone.run();
                }
            }, markDone);
            if (handle == null || handle.isCancelled()) {
                markDone.run();
            }
        }
    }

    private void applyWorldDistances(World world, int viewReduction, int simulationReduction,
                                     long expectedGeneration) {
        PressureController current = controller;
        if (current == null
                || !shouldApplyTrackedUpdate(shuttingDown, current.settings().enabled(),
                trackingGeneration, expectedGeneration)) {
            return;
        }
        WorldBaseline baseline = captureWorldBaseline(world);
        WorldApplyState previous = appliedWorldDistances.get(world.getUID());

        int beforeView = nativeApi.getWorldViewDistance(world, baseline.viewDistance());
        int beforeSend = nativeApi.getWorldSendViewDistance(world, baseline.sendViewDistance());
        int beforeSimulation = nativeApi.getWorldSimulationDistance(world, baseline.simulationDistance());
        WorldDistanceState beforeState = new WorldDistanceState(beforeView, beforeSend, beforeSimulation);

        boolean preferPlayerView = nativeApi.supportsPlayerViewDistance();
        int targetView = preferPlayerView
                ? (previous != null && previous.ownsView() ? baseline.viewDistance() : beforeView)
                : reducedDistance(baseline.viewDistance(), viewReduction);
        int effectiveSendBaseline = baseline.sendViewDistance() >= MIN_DISTANCE
                ? baseline.sendViewDistance() : baseline.viewDistance();
        int targetSend = preferPlayerView
                ? (previous != null && previous.ownsSend() ? baseline.sendViewDistance() : beforeSend)
                : (viewReduction == 0 && baseline.sendViewDistance() == -1
                        ? -1 : reducedDistance(effectiveSendBaseline, viewReduction));
        int targetSimulation = boundedSimulationDistance(baseline.simulationDistance(), simulationReduction);
        WorldDistanceState target = new WorldDistanceState(targetView, targetSend, targetSimulation);
        WorldDistanceState original = new WorldDistanceState(
                baseline.viewDistance(), baseline.sendViewDistance(), baseline.simulationDistance());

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
            if (appliedWorldDistances.remove(world.getUID(), previous)) {
                scheduleBaselineSnapshotWrite();
            }
            return;
        }

        boolean throttleActive = viewReduction > 0 || simulationReduction > 0;
        int reclaimAfterCycles = current.settings().reclaimAfterCycles();
        AxisCheckResult viewCheck = previous == null
                ? AxisCheckResult.CLEAN
                : resolveAxisWithReclaim(previous.externalView(), previous.ownsView(),
                previous.values().viewDistance(), previous.externalViewStableCycles(),
                beforeView, throttleActive, reclaimAfterCycles);
        AxisCheckResult sendCheck = previous == null
                ? AxisCheckResult.CLEAN
                : resolveAxisWithReclaim(previous.externalSend(), previous.ownsSend(),
                previous.values().sendViewDistance(), previous.externalSendStableCycles(),
                beforeSend, throttleActive, reclaimAfterCycles);
        AxisCheckResult simulationCheck = previous == null
                ? AxisCheckResult.CLEAN
                : resolveAxisWithReclaim(previous.externalSimulation(), previous.ownsSimulation(),
                previous.values().simulationDistance(), previous.externalSimulationStableCycles(),
                beforeSimulation, throttleActive, reclaimAfterCycles);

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
        boolean nextExternalSimulation = simulationCheck.external() || simulationWriteRejected;

        int nextViewStable = viewWriteRejected ? 0 : viewCheck.stableCycles();
        int nextSendStable = sendWriteRejected ? 0 : sendCheck.stableCycles();
        int nextSimulationStable = simulationWriteRejected ? 0 : simulationCheck.stableCycles();

        boolean ownsView = !nextExternalView && !preferPlayerView && ((viewWritten && viewMatches)
                || (previous != null && previous.ownsView() && actualView == previous.values().viewDistance()));
        boolean ownsSend = !nextExternalSend && !preferPlayerView && ((sendWritten && sendMatches)
                || (previous != null && previous.ownsSend() && actualSend == previous.values().sendViewDistance()));
        boolean ownsSimulation = !nextExternalSimulation && ((simulationWritten && simulationMatches)
                || (previous != null && previous.ownsSimulation()
                && actualSimulation == previous.values().simulationDistance()));

        boolean fullyRestored = !nextExternalView && !nextExternalSend && !nextExternalSimulation
                && actualState.equals(original);
        if (fullyRestored || (!throttleActive && !ownsView && !ownsSend && !ownsSimulation)) {
            if (appliedWorldDistances.remove(world.getUID()) != null) {
                scheduleBaselineSnapshotWrite();
            }
        } else {
            WorldApplyState nextState = new WorldApplyState(
                    actualState,
                    ownsView, ownsSend, ownsSimulation,
                    nextExternalView, nextExternalSend, nextExternalSimulation,
                    nextViewStable, nextSendStable, nextSimulationStable
            );
            appliedWorldDistances.put(world.getUID(), nextState);
            if (previous == null && nextState.ownsAny()) {
                scheduleBaselineSnapshotWrite();
            }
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
        if (!player.isOnline() || current == null
                || !shouldApplyTrackedUpdate(shuttingDown, current.settings().enabled(),
                trackingGeneration, expectedGeneration)) {
            return;
        }
        if (!nativeApi.supportsPlayerViewDistance()) {
            return;
        }

        WorldBaseline worldBaseline = worldBaselineFor(player.getWorld());
        PlayerBaseline baseline = capturePlayerBaseline(player, worldBaseline);
        PlayerApplyState previous = appliedPlayerDistances.get(player.getUniqueId());

        boolean worldManaged = viewReduction == 0
                || isManagedByNetherModule(player);
        if (worldManaged) {
            if (previous != null) {
                restorePlayerView(player, previous, resolvePlayerRestoreDistance(baseline.viewDistance()), worldBaseline);
            }
            return;
        }

        int baseView = resolveEffectivePlayerBaseView(baseline.viewDistance(), worldBaseline.viewDistance());
        int targetView = reducedDistance(baseView, viewReduction);
        int rawBeforePlayerView = nativeApi.getPlayerViewDistance(player, baseView);
        int beforePlayerView = rawBeforePlayerView < MIN_DISTANCE ? baseView : rawBeforePlayerView;

        if (previous != null && !previous.externalView()
                && targetView == previous.viewDistance() && targetView == beforePlayerView) {
            redundantApplySkips.increment();
            return;
        }

        int reclaimAfterCycles = current.settings().reclaimAfterCycles();
        AxisCheckResult viewCheck = previous == null
                ? AxisCheckResult.CLEAN
                : resolveAxisWithReclaim(previous.externalView(), previous.ownsView(),
                previous.viewDistance(), previous.externalStableCycles(),
                beforePlayerView, true, reclaimAfterCycles);
        boolean externalView = viewCheck.external();

        boolean viewWritten = !externalView && beforePlayerView != targetView
                && nativeApi.setPlayerViewDistance(player, targetView);
        int rawActualPlayerView = nativeApi.getPlayerViewDistance(player, baseView);
        int actualPlayerView = rawActualPlayerView < MIN_DISTANCE ? baseView : rawActualPlayerView;
        boolean viewMatches = actualPlayerView == targetView;
        boolean viewWriteRejected = viewWritten && !viewMatches;
        boolean nextExternalView = externalView || viewWriteRejected;
        int nextStableCycles = viewWriteRejected ? 0 : viewCheck.stableCycles();

        boolean ownsView = !nextExternalView && ((viewWritten && viewMatches)
                || (previous != null && previous.ownsView() && actualPlayerView == previous.viewDistance()));
        if (!nextExternalView && !ownsView && actualPlayerView == baseView) {
            appliedPlayerDistances.remove(player.getUniqueId());
            refreshDistanceModified();
            return;
        }
        appliedPlayerDistances.put(player.getUniqueId(), new PlayerApplyState(
                actualPlayerView, ownsView, nextExternalView, nextStableCycles));
        refreshDistanceModified();
        if (!nextExternalView && !viewMatches) {
            logPartialFineOnce(lastPartialPlayerLogNanos,
                    "Player view distance target was not accepted; will retry.");
        }
    }

    private boolean isManagedByNetherModule(Player player) {
        NetherChunkProtectionModule nether = plugin.getNetherChunkModule();
        return nether != null && nether.isPlayerSendViewDistanceManaged(player);
    }

    private void refreshWorldBaseline(World world, WorldDistanceState observed) {
        worldBaselines.put(world.getUID(), new WorldBaseline(
                clampDistance(observed.viewDistance()),
                normalizeBaselineSendDistance(observed.sendViewDistance()),
                clampDistance(observed.simulationDistance())));
    }

    private WorldBaseline captureWorldBaseline(World world) {
        return worldBaselines.computeIfAbsent(world.getUID(), ignored -> {
            int fallbackView = currentServerViewBaseline();
            int view = clampDistance(nativeApi.getWorldViewDistance(world, fallbackView));
            int send = normalizeBaselineSendDistance(nativeApi.getWorldSendViewDistance(world, view));
            int simulation = clampDistance(nativeApi.getWorldSimulationDistance(
                    world, currentServerSimulationBaseline(fallbackView)));
            return new WorldBaseline(view, send, simulation);
        });
    }

    private PlayerBaseline capturePlayerBaseline(Player player, WorldBaseline worldBaseline) {
        return playerBaselines.computeIfAbsent(player.getUniqueId(), ignored -> {
            int currentWorldView = nativeApi.getWorldViewDistance(player.getWorld(), worldBaseline.viewDistance());
            int observedPlayerView = nativeApi.getPlayerViewDistance(player, -1);
            return new PlayerBaseline(resolveCapturedPlayerBaseline(
                    observedPlayerView, currentWorldView, worldBaseline.viewDistance()));
        });
    }

    private WorldBaseline worldBaselineFor(World world) {
        WorldBaseline baseline = worldBaselines.get(world.getUID());
        return baseline != null ? baseline : captureWorldBaseline(world);
    }

    private void restoreAndClearTracking(boolean forShutdown) {
        if (!isDistanceModified()) {
            clearTracking();
            return;
        }
        if (!foliaServer) {
            boolean allWorldsRestored = restoreAllWorldsSynchronously();
            boolean allPlayersRestored = true;
            for (Player player : Bukkit.getOnlinePlayers()) {
                PlayerBaseline baseline = playerBaselines.get(player.getUniqueId());
                PlayerApplyState applied = appliedPlayerDistances.get(player.getUniqueId());
                if (baseline != null && applied != null) {
                    if (!restorePlayerView(player, applied, resolvePlayerRestoreDistance(baseline.viewDistance()),
                            worldBaselineFor(player.getWorld()))) {
                        allPlayersRestored = false;
                    }
                }
            }
            clearRestoredTracking(allWorldsRestored, allPlayersRestored);
            return;
        }

        final long restoreGeneration = trackingGeneration;
        final AtomicInteger pendingRestores = new AtomicInteger(1);
        final AtomicBoolean finalized = new AtomicBoolean();
        final AtomicBoolean preserveWorldTracking = new AtomicBoolean();
        final AtomicBoolean allPlayersRestored = new AtomicBoolean(true);
        final Runnable completeRestore = () -> {
            if (pendingRestores.decrementAndGet() == 0 && finalized.compareAndSet(false, true)) {
                finalizeRestoreTrackingIfGeneration(restoreGeneration,
                        !preserveWorldTracking.get(), allPlayersRestored.get());
            }
        };

        scheduleFoliaWorldRestore(forShutdown, pendingRestores, preserveWorldTracking, completeRestore);
        scheduleFoliaPlayerRestores(forShutdown, pendingRestores, allPlayersRestored, completeRestore);
        completeRestore.run();
    }

    private void scheduleFoliaWorldRestore(boolean forShutdown, AtomicInteger pendingRestores,
                                           AtomicBoolean preserveWorldTracking, Runnable completeRestore) {
        if (!hasAnyOwnedWorldDistances()) {
            return;
        }
        if (isGlobalTickThread()) {
            if (!restoreAllWorldsSynchronously()) {
                preserveWorldTracking.set(true);
            }
        } else if (plugin.isEnabled()) {
            pendingRestores.incrementAndGet();
            TaskHandle handle = plugin.getSchedulerAdapter().runGlobal(() -> {
                try {
                    if (!restoreAllWorldsSynchronously()) {
                        preserveWorldTracking.set(true);
                    }
                } finally {
                    completeRestore.run();
                }
            });
            if (handle == null || handle.isCancelled()) {
                pendingRestores.decrementAndGet();
                preserveWorldTracking.set(true);
                plugin.getLogger().warning("Could not schedule global world distance restoration on Folia; "
                        + "keeping tracked world baselines for retry.");
            }
        } else {
            preserveWorldTracking.set(true);
            plugin.getLogger().warning("Folia plugin is already disabled before global world distance "
                    + "restoration could be scheduled; keeping world baselines for unload restoration.");
        }
    }

    private void scheduleFoliaPlayerRestores(boolean forShutdown, AtomicInteger pendingRestores,
                                             AtomicBoolean allPlayersRestored, Runnable completeRestore) {
        int unscheduledPlayers = 0;
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (!player.isOnline()) {
                continue;
            }
            PlayerBaseline baseline = playerBaselines.get(player.getUniqueId());
            PlayerApplyState applied = appliedPlayerDistances.get(player.getUniqueId());
            if (baseline == null || applied == null || !applied.ownsView()) {
                continue;
            }
            int restoreTarget = resolvePlayerRestoreDistance(baseline.viewDistance());
            if (isOwnedByCurrentRegion(player)) {
                if (!restorePlayerView(player, applied, restoreTarget,
                        worldBaselines.get(player.getWorld().getUID()))) {
                    allPlayersRestored.set(false);
                }
            } else if (plugin.isEnabled()) {
                pendingRestores.incrementAndGet();
                TaskHandle handle = plugin.getSchedulerAdapter().runEntity(player, () -> {
                    try {
                        if (!restorePlayerView(player, applied, restoreTarget,
                                worldBaselines.get(player.getWorld().getUID()))) {
                            allPlayersRestored.set(false);
                        }
                    } finally {
                        completeRestore.run();
                    }
                }, () -> {
                    allPlayersRestored.set(false);
                    completeRestore.run();
                });
                if (handle == null || handle.isCancelled()) {
                    pendingRestores.decrementAndGet();
                    unscheduledPlayers++;
                }
            } else {
                unscheduledPlayers++;
            }
        }
        if (unscheduledPlayers > 0) {
            allPlayersRestored.set(false);
            plugin.getLogger().warning("Could not schedule Folia entity distance restoration for "
                    + unscheduledPlayers + " player(s)" + (forShutdown ? " during plugin disable." : "."));
        }
    }

    private boolean restorePlayerView(Player player, PlayerApplyState applied, int restoreTarget,
                                      WorldBaseline worldBaseline) {
        if (!player.isOnline()) {
            appliedPlayerDistances.remove(player.getUniqueId(), applied);
            return true;
        }
        int observed = nativeApi.getPlayerViewDistance(player, restoreTarget);
        if (shouldRestoreAxis(applied.ownsView(), observed, applied.viewDistance())
                && isRestorableDistance(restoreTarget)) {
            if (!nativeApi.setPlayerViewDistance(player, restoreTarget)) {
                plugin.getLogger().warning("Failed to restore view distance for player '"
                        + player.getName() + "' to " + restoreTarget + "; keeping applied state for retry.");
                refreshDistanceModified();
                return false;
            }
            if (restoreTarget == -1) {
                WorldBaseline effectiveBaseline = worldBaseline != null
                        ? worldBaseline : worldBaselineFor(player.getWorld());
                int afterReset = nativeApi.getPlayerViewDistance(player, -1);
                int worldView = clampDistance(nativeApi.getWorldViewDistance(
                        player.getWorld(), effectiveBaseline.viewDistance()));
                if (afterReset != -1 && afterReset != worldView && afterReset == applied.viewDistance()) {
                    int fallbackTarget = clampDistance(effectiveBaseline.viewDistance());
                    if (!nativeApi.setPlayerViewDistance(player, fallbackTarget)) {
                        plugin.getLogger().warning("Failed to apply fallback world view distance "
                                + fallbackTarget + " for player '" + player.getName()
                                + "'; keeping applied state for retry.");
                        refreshDistanceModified();
                        return false;
                    }
                }
            }
        }
        appliedPlayerDistances.remove(player.getUniqueId(), applied);
        refreshDistanceModified();
        return true;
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

    private boolean restoreAllWorldsSynchronously() {
        boolean allSucceeded = true;
        for (World world : Bukkit.getWorlds()) {
            if (!restoreSingleWorld(world)) {
                allSucceeded = false;
            }
        }
        return allSucceeded;
    }

    private boolean restoreSingleWorld(World world) {
        UUID worldId = world.getUID();
        WorldBaseline baseline = worldBaselines.get(worldId);
        WorldApplyState applied = appliedWorldDistances.get(worldId);
        if (baseline == null || applied == null) {
            return true;
        }

        int currentView = nativeApi.getWorldViewDistance(world, baseline.viewDistance());
        int currentSend = nativeApi.getWorldSendViewDistance(world, baseline.sendViewDistance());
        int currentSimulation = nativeApi.getWorldSimulationDistance(world, baseline.simulationDistance());

        WorldRestorePlan plan = planWorldRestore(
                applied.ownsView(), applied.ownsSend(), applied.ownsSimulation(),
                baseline.viewDistance(), baseline.sendViewDistance(), baseline.simulationDistance(),
                currentView, currentSend, currentSimulation,
                applied.values().viewDistance(), applied.values().sendViewDistance(),
                applied.values().simulationDistance()
        );

        boolean viewFailed = plan.restoreView()
                && !nativeApi.setWorldViewDistance(world, baseline.viewDistance());
        boolean sendFailed = plan.restoreSend()
                && !nativeApi.setWorldSendViewDistance(world, baseline.sendViewDistance());
        boolean simulationFailed = plan.restoreSimulation()
                && !nativeApi.setWorldSimulationDistance(world, baseline.simulationDistance());

        if (viewFailed || sendFailed || simulationFailed) {
            WorldDistanceState actual = new WorldDistanceState(
                    nativeApi.getWorldViewDistance(world, currentView),
                    nativeApi.getWorldSendViewDistance(world, currentSend),
                    nativeApi.getWorldSimulationDistance(world, currentSimulation)
            );
            WorldApplyState retained = retainFailedWorldAxes(
                    applied, actual, viewFailed, sendFailed, simulationFailed);
            appliedWorldDistances.put(worldId, retained);
            refreshDistanceModified();
            plugin.getLogger().warning("Failed to restore "
                    + describeFailedWorldAxes(viewFailed, sendFailed, simulationFailed)
                    + " for world '" + world.getName() + "'; retaining state for retry.");
            scheduleBaselineSnapshotWrite();
            return false;
        }

        appliedWorldDistances.remove(worldId, applied);
        refreshDistanceModified();
        if (shouldDeleteBaselineRecoveryFile(true, hasAnyOwnedWorldDistances(), !orphanedCrashBaselines.isEmpty())) {
            deleteBaselineRecoveryFile();
        } else if (hasAnyOwnedWorldDistances()) {
            scheduleBaselineSnapshotWrite();
        }
        return true;
    }

    private static String describeFailedWorldAxes(boolean viewFailed, boolean sendFailed, boolean simulationFailed) {
        StringBuilder sb = new StringBuilder();
        if (viewFailed) {
            sb.append("viewDistance");
        }
        if (sendFailed) {
            if (sb.length() > 0) sb.append(", ");
            sb.append("sendViewDistance");
        }
        if (simulationFailed) {
            if (sb.length() > 0) sb.append(", ");
            sb.append("simulationDistance");
        }
        return sb.length() == 0 ? "world distances" : sb.toString();
    }

    static WorldApplyState retainFailedWorldAxes(WorldApplyState previous, WorldDistanceState actual,
                                                   boolean viewFailed, boolean sendFailed, boolean simulationFailed) {
        return new WorldApplyState(
                actual,
                viewFailed,
                sendFailed,
                simulationFailed,
                previous.externalView(),
                previous.externalSend(),
                previous.externalSimulation(),
                previous.externalViewStableCycles(),
                previous.externalSendStableCycles(),
                previous.externalSimulationStableCycles()
        );
    }

    static boolean shouldDeleteBaselineRecoveryFile(boolean allWorldsRestored,
                                                   boolean hasOwnedWorldDistances,
                                                   boolean hasOrphanedCrashBaselines) {
        return allWorldsRestored && !hasOwnedWorldDistances && !hasOrphanedCrashBaselines;
    }

    private void runGlobalIfNeeded(Runnable action) {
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
        if (!foliaServer || isOwnedByCurrentRegionMethod == null) {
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
        if (shuttingDown) {
            return 0;
        }
        int before = trackedStateSize();
        if (!foliaServer) {
            worldBaselines.keySet().removeIf(id -> Bukkit.getWorld(id) == null);
            appliedWorldDistances.keySet().removeIf(id -> Bukkit.getWorld(id) == null);
            playerBaselines.keySet().removeIf(id -> Bukkit.getPlayer(id) == null);
            appliedPlayerDistances.keySet().removeIf(id -> Bukkit.getPlayer(id) == null);
            lastPrefetchNanosByPlayer.keySet().removeIf(id -> Bukkit.getPlayer(id) == null);
        }
        evictExpiredPrefetchRequests(System.nanoTime());
        refreshDistanceModified();
        return Math.max(0, before - trackedStateSize());
    }

    private int trackedStateSize() {
        return worldBaselines.size() + appliedWorldDistances.size() + playerBaselines.size()
                + appliedPlayerDistances.size() + lastPrefetchNanosByPlayer.size() + prefetchInFlight.size();
    }

    private void evictExpiredPrefetchRequests(long nowNanos) {
        prefetchInFlight.entrySet().removeIf(entry -> nowNanos - entry.getValue().createdAtNanos() > PREFETCH_TTL_NANOS);
    }

    private void finalizeRestoreTrackingIfGeneration(long expectedGeneration,
                                                     boolean allWorldsRestored,
                                                     boolean allPlayersRestored) {
        synchronized (this) {
            if (trackingGeneration == expectedGeneration) {
                clearRestoredTracking(allWorldsRestored, allPlayersRestored);
            }
        }
    }

    private void clearRestoredTracking(boolean allWorldsRestored, boolean allPlayersRestored) {
        synchronized (this) {
            trackingGeneration++;
            prefetchInFlight.clear();
            lastPrefetchNanosByPlayer.clear();
            boolean clearAllWorlds = allWorldsRestored && !hasAnyOwnedWorldDistances();
            if (clearAllWorlds) {
                worldBaselines.clear();
                appliedWorldDistances.clear();
            } else {
                appliedWorldDistances.entrySet().removeIf(entry -> !entry.getValue().ownsAny());
                worldBaselines.keySet().removeIf(id -> !appliedWorldDistances.containsKey(id));
            }
            boolean clearAllPlayers = allPlayersRestored && !hasAnyOwnedPlayerViews();
            if (clearAllPlayers) {
                playerBaselines.clear();
                appliedPlayerDistances.clear();
            } else {
                appliedPlayerDistances.entrySet().removeIf(entry -> !entry.getValue().ownsView());
                playerBaselines.keySet().removeIf(id -> !appliedPlayerDistances.containsKey(id));
            }
            refreshDistanceModified();
            if (shouldDeleteBaselineRecoveryFile(
                    allWorldsRestored, hasAnyOwnedWorldDistances(), !orphanedCrashBaselines.isEmpty())) {
                deleteBaselineRecoveryFile();
            } else if (hasAnyOwnedWorldDistances()) {
                writeBaselineRecoveryFileSync(snapshotPendingBaselines(), baselineWriteSequence.incrementAndGet());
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
            if (orphanedCrashBaselines.isEmpty()) {
                deleteBaselineRecoveryFile();
            }
        }
    }

    private void logPartialFineOnce(AtomicLong lastLogNanos, String message) {
        long now = System.nanoTime();
        long previous = lastLogNanos.get();
        if (previous != Long.MIN_VALUE && now - previous < PARTIAL_LOG_COOLDOWN_NANOS) {
            return;
        }
        if (lastLogNanos.compareAndSet(previous, now)) {
            plugin.getLogger().fine(message);
        }
    }

    private void registerPrefetchListener() {
        unregisterPrefetchListener();
        PressureSettings settings = currentSettings();
        if (!settings.enablePrefetch() || !isPrefetchAvailable()) {
            return;
        }
        Listener listener = new PrefetchListener(this);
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
        if (plugin.equals(event.getPlugin())) {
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
        refreshDistanceModified();
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onWorldLoad(WorldLoadEvent event) {
        if (!isActive()) {
            return;
        }
        World world = event.getWorld();
        restoreOrphanedWorldBaselineIfPresent(world);
        applyWorldSnapshot(world);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        World world = event.getWorld();
        UUID id = world.getUID();
        restoreSingleWorld(world);
        boolean removed = worldBaselines.remove(id) != null;
        appliedWorldDistances.remove(id);
        prefetchInFlight.keySet().removeIf(key -> key.worldId().equals(id));
        refreshDistanceModified();
        if (removed) {
            scheduleBaselineSnapshotWrite();
        }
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
        if (current == null) {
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

    static AxisCheckResult resolveAxisWithReclaim(boolean alreadyExternal, boolean ownsAxis,
                                                  int lastObservedValue, int stableCycles,
                                                  int currentValue, boolean throttleActive,
                                                  int reclaimAfterCycles) {
        if (!throttleActive) {
            return AxisCheckResult.CLEAN;
        }
        if (alreadyExternal) {
            return resolveExternalAxis(true, lastObservedValue, stableCycles, currentValue, reclaimAfterCycles);
        }
        if (ownsAxis && lastObservedValue != currentValue) {
            return new AxisCheckResult(true, 0);
        }
        return AxisCheckResult.CLEAN;
    }

    static AxisCheckResult resolveConservativeExternalAxis(boolean alreadyExternal, boolean ownsAxis,
                                                           int lastObservedValue, int currentValue,
                                                           boolean throttleActive) {
        if (!throttleActive) {
            return AxisCheckResult.CLEAN;
        }
        if (alreadyExternal) {
            return new AxisCheckResult(true, 0);
        }
        if (ownsAxis && lastObservedValue != currentValue) {
            return new AxisCheckResult(true, 0);
        }
        return AxisCheckResult.CLEAN;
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

    static int resolveEffectivePlayerBaseView(int playerBaselineView, int worldBaselineView) {
        return playerBaselineView >= MIN_DISTANCE
                ? clampDistance(playerBaselineView)
                : clampDistance(worldBaselineView);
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

    static int boundedSimulationDistance(int baseline, int reduction) {
        int clamped = clampDistance(baseline);
        int floor = Math.min(clamped, MIN_SAFE_SIMULATION_DISTANCE);
        return Math.max(floor, clamped - Math.max(0, reduction));
    }

    private static int normalizeBaselineSendDistance(int distance) {
        return distance == -1 ? -1 : clampDistance(distance);
    }

    private static int clampDistance(int distance) {
        return Math.max(MIN_DISTANCE, Math.min(MAX_DISTANCE, distance));
    }

    private int currentServerViewBaseline() {
        return clampDistance(readServerViewDistance());
    }

    private int currentServerSimulationBaseline(int fallbackViewDistance) {
        return clampDistance(readServerSimulationDistance(fallbackViewDistance));
    }

    static int resolveEffectivePrefetchViewDistance(int rawPlayerView, int worldViewDistance) {
        int fallbackWorldView = clampDistance(worldViewDistance);
        return rawPlayerView < MIN_DISTANCE ? fallbackWorldView : clampDistance(rawPlayerView);
    }

    static int resolvePrefetchLookahead(int playerViewDistance) {
        return Math.max(1, clampDistance(playerViewDistance));
    }

    private static int readServerViewDistance() {
        try {
            return Bukkit.getViewDistance();
        } catch (RuntimeException exception) {
            return 8;
        }
    }

    private int readServerSimulationDistance(int fallbackViewDistance) {
        try {
            for (World world : Bukkit.getWorlds()) {
                return nativeApi.getWorldSimulationDistance(world, fallbackViewDistance);
            }
        } catch (RuntimeException exception) {
            plugin.getLogger().log(Level.FINE,
                    "Could not read the initial simulation distance; using the view distance as fallback.", exception);
        }
        return fallbackViewDistance;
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

    private WorldApplyState representativeWorldState() {
        var worlds = Bukkit.getWorlds();
        if (!worlds.isEmpty()) {
            WorldApplyState main = appliedWorldDistances.get(worlds.get(0).getUID());
            if (main != null) {
                return main;
            }
        }
        WorldApplyState widest = null;
        for (WorldApplyState state : appliedWorldDistances.values()) {
            if (widest == null || state.values().viewDistance() > widest.values().viewDistance()) {
                widest = state;
            }
        }
        return widest;
    }

    public int getCurrentViewDistance() {
        WorldApplyState state = representativeWorldState();
        if (state != null && state.ownsView() && !state.externalView()) {
            return state.values().viewDistance();
        }
        PressureController current = controller;
        return reducedDistance(currentServerViewBaseline(), current == null ? 0 : current.currentViewReduction());
    }

    public int getCurrentSimulationDistance() {
        WorldApplyState state = representativeWorldState();
        if (state != null && state.ownsSimulation() && !state.externalSimulation()) {
            return state.values().simulationDistance();
        }
        PressureController current = controller;
        int viewBaseline = currentServerViewBaseline();
        return boundedSimulationDistance(currentServerSimulationBaseline(viewBaseline),
                current == null ? 0 : current.currentSimulationReduction());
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

    private static final class PrefetchListener implements Listener {
        private final ChunkOptimizationModule module;

        private PrefetchListener(ChunkOptimizationModule module) {
            this.module = module;
        }

        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        public void onPlayerMove(PlayerMoveEvent event) {
            PressureSettings settings = module.currentSettings();
            if (module.shuttingDown || settings == null || !settings.enabled() || !settings.enablePrefetch()
                    || !module.isPrefetchAvailable()) {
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
                module.prefetchSkipped.increment();
                return;
            }

            UUID playerId = event.getPlayer().getUniqueId();
            Long last = module.lastPrefetchNanosByPlayer.get(playerId);
            if (last != null && now - last < TimeUnit.MILLISECONDS.toNanos(settings.prefetchCooldownMillis())) {
                module.prefetchSkipped.increment();
                return;
            }

            var monitor = module.plugin.getTPSMonitor();
            double tps = monitor == null ? 20.0D : monitor.getTPS();
            if (!Double.isFinite(tps) || tps < settings.prefetchMinTps()) {
                module.prefetchSkipped.increment();
                return;
            }

            int deltaChunkX = Integer.compare(toChunkX, fromChunkX);
            int deltaChunkZ = Integer.compare(toChunkZ, fromChunkZ);
            int moveBlockX = to.getBlockX() - from.getBlockX();
            int moveBlockZ = to.getBlockZ() - from.getBlockZ();
            int stepX = deltaChunkX != 0 ? deltaChunkX : Integer.compare(moveBlockX, 0);
            int stepZ = deltaChunkZ != 0 ? deltaChunkZ : Integer.compare(moveBlockZ, 0);
            World world = to.getWorld();
            int worldViewDistance = module.worldBaselineFor(world).viewDistance();
            int rawPlayerView = module.nativeApi.getPlayerViewDistance(event.getPlayer(), worldViewDistance);
            int playerViewDistance = resolveEffectivePrefetchViewDistance(rawPlayerView, worldViewDistance);
            int lookahead = resolvePrefetchLookahead(playerViewDistance);
            int targetChunkX;
            int targetChunkZ;
            if (Math.abs(moveBlockX) >= Math.abs(moveBlockZ)) {
                targetChunkX = toChunkX + stepX * lookahead;
                targetChunkZ = toChunkZ;
            } else {
                targetChunkX = toChunkX;
                targetChunkZ = toChunkZ + stepZ * lookahead;
            }

            if (world.isChunkLoaded(targetChunkX, targetChunkZ)
                    || !module.nativeApi.isChunkGenerated(world, targetChunkX, targetChunkZ)) {
                module.prefetchSkipped.increment();
                return;
            }

            if (module.prefetchInFlight.size() >= MAX_PREFETCH_IN_FLIGHT) {
                module.evictExpiredPrefetchRequests(now);
                if (module.prefetchInFlight.size() >= MAX_PREFETCH_IN_FLIGHT) {
                    module.prefetchSkipped.increment();
                    return;
                }
            }

            ChunkRequestKey key = new ChunkRequestKey(world.getUID(), targetChunkX, targetChunkZ);
            PrefetchEntry entry = new PrefetchEntry(now);
            if (module.prefetchInFlight.putIfAbsent(key, entry) != null) {
                module.prefetchSkipped.increment();
                return;
            }
            module.lastPrefetchNanosByPlayer.put(playerId, now);
            module.prefetchRequests.increment();
            try {
                module.nativeApi.requestExistingChunk(world, targetChunkX, targetChunkZ, chunk -> {
                    module.prefetchInFlight.remove(key, entry);
                    PressureSettings latest = module.currentSettings();
                    if (module.shuttingDown || latest == null || !latest.enabled()) {
                        return;
                    }
                    if (chunk == null) {
                        module.lastPrefetchNanosByPlayer.remove(playerId, now);
                        module.prefetchMisses.increment();
                    } else {
                        module.prefetchCompletions.increment();
                    }
                });
            } catch (RuntimeException | LinkageError exception) {
                module.prefetchInFlight.remove(key, entry);
                module.lastPrefetchNanosByPlayer.remove(playerId, now);
                module.prefetchFailures.increment();
                module.nativeApi.logPrefetchFailureOnce(exception);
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

    private void recoverOrphanedCrashBaselines() {
        File recoveryFile = new File(plugin.getDataFolder(), BASELINE_RECOVERY_FILE);
        List<String> lines;
        synchronized (baselineFileLock) {
            if (!recoveryFile.exists()) {
                return;
            }
            try {
                lines = Files.readAllLines(recoveryFile.toPath(), StandardCharsets.UTF_8);
            } catch (IOException | RuntimeException exception) {
                plugin.getLogger().log(Level.WARNING, "Failed to read chunk baseline recovery file.", exception);
                return;
            }
        }
        for (String line : lines) {
            if (line == null || line.isBlank() || line.startsWith("#")) {
                continue;
            }
            int eq = line.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            try {
                UUID worldId = UUID.fromString(line.substring(0, eq).trim());
                String[] parts = line.substring(eq + 1).trim().split(",");
                if (parts.length != 3) {
                    continue;
                }
                int view = clampDistance(Integer.parseInt(parts[0].trim()));
                int send = normalizeBaselineSendDistance(Integer.parseInt(parts[1].trim()));
                int sim = clampDistance(Integer.parseInt(parts[2].trim()));
                orphanedCrashBaselines.put(worldId, new WorldBaseline(view, send, sim));
            } catch (IllegalArgumentException ignored) {
            }
        }
        if (orphanedCrashBaselines.isEmpty()) {
            deleteBaselineRecoveryFile(baselineWriteSequence.incrementAndGet());
            return;
        }
        for (World world : Bukkit.getWorlds()) {
            restoreOrphanedWorldBaselineIfPresent(world);
        }
        long seq = baselineWriteSequence.incrementAndGet();
        if (orphanedCrashBaselines.isEmpty()) {
            deleteBaselineRecoveryFile(seq);
        } else {
            writeBaselineRecoveryFileSync(snapshotPendingBaselines(), seq);
        }
    }

    private void restoreOrphanedWorldBaselineIfPresent(World world) {
        if (world == null) {
            return;
        }
        WorldBaseline recovered = orphanedCrashBaselines.remove(world.getUID());
        if (recovered == null) {
            return;
        }
        int currentView = nativeApi.getWorldViewDistance(world, recovered.viewDistance());
        int currentSend = nativeApi.getWorldSendViewDistance(world, recovered.sendViewDistance());
        int currentSim = nativeApi.getWorldSimulationDistance(world, recovered.simulationDistance());
        if (currentView < recovered.viewDistance()) {
            nativeApi.setWorldViewDistance(world, recovered.viewDistance());
        }
        if (recovered.sendViewDistance() == -1 && currentSend != -1 && currentSend < recovered.viewDistance()) {
            nativeApi.setWorldSendViewDistance(world, -1);
        } else if (recovered.sendViewDistance() >= MIN_DISTANCE && currentSend < recovered.sendViewDistance()) {
            nativeApi.setWorldSendViewDistance(world, recovered.sendViewDistance());
        }
        if (currentSim < recovered.simulationDistance()) {
            nativeApi.setWorldSimulationDistance(world, recovered.simulationDistance());
        }
        worldBaselines.put(world.getUID(), recovered);
        plugin.getLogger().info("Restored orphaned distance baseline for world '"
                + world.getName() + "' after unclean shutdown.");
    }

    private String snapshotPendingBaselines() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<UUID, WorldApplyState> entry : appliedWorldDistances.entrySet()) {
            if (!entry.getValue().ownsAny()) {
                continue;
            }
            WorldBaseline baseline = worldBaselines.get(entry.getKey());
            if (baseline != null) {
                sb.append(entry.getKey()).append('=')
                        .append(baseline.viewDistance()).append(',')
                        .append(baseline.sendViewDistance()).append(',')
                        .append(baseline.simulationDistance()).append('\n');
            }
        }
        for (Map.Entry<UUID, WorldBaseline> entry : orphanedCrashBaselines.entrySet()) {
            WorldBaseline baseline = entry.getValue();
            sb.append(entry.getKey()).append('=')
                    .append(baseline.viewDistance()).append(',')
                    .append(baseline.sendViewDistance()).append(',')
                    .append(baseline.simulationDistance()).append('\n');
        }
        return sb.toString();
    }

    private void scheduleBaselineSnapshotWrite() {
        long sequence = baselineWriteSequence.incrementAndGet();
        String payload = snapshotPendingBaselines();
        if (payload.isEmpty()) {
            if (plugin.isEnabled() && plugin.getSchedulerAdapter() != null && !shuttingDown) {
                plugin.getSchedulerAdapter().runAsync(() -> deleteBaselineRecoveryFile(sequence));
            } else {
                deleteBaselineRecoveryFile(sequence);
            }
            return;
        }
        if (plugin.isEnabled() && plugin.getSchedulerAdapter() != null && !shuttingDown) {
            plugin.getSchedulerAdapter().runAsync(() -> writeBaselineRecoveryFileSync(payload, sequence));
        } else {
            writeBaselineRecoveryFileSync(payload, sequence);
        }
    }

    static boolean shouldApplyBaselineSequence(long candidateSeq, long latestWrittenSeq) {
        return candidateSeq >= latestWrittenSeq;
    }

    private void writeBaselineRecoveryFileSync(String content, long sequence) {
        if (content == null || content.isEmpty()) {
            deleteBaselineRecoveryFile(sequence);
            return;
        }
        if (!shouldApplyBaselineSequence(sequence, latestBaselineWriteSequence.get())) {
            return;
        }
        synchronized (baselineFileLock) {
            if (!shouldApplyBaselineSequence(sequence, latestBaselineWriteSequence.get())) {
                return;
            }
            Path target = new File(plugin.getDataFolder(), BASELINE_RECOVERY_FILE).toPath();
            Path parent = target.getParent();
            Path tmp = null;
            try {
                if (parent != null) {
                    Files.createDirectories(parent);
                    tmp = Files.createTempFile(parent, "chunk-baselines-", ".tmp");
                } else {
                    tmp = Files.createTempFile("chunk-baselines-", ".tmp");
                }
                Files.writeString(tmp, content, StandardCharsets.UTF_8);
                try {
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
                latestBaselineWriteSequence.accumulateAndGet(sequence, Math::max);
            } catch (IOException | RuntimeException exception) {
                plugin.getLogger().log(Level.FINE, "Could not persist chunk baseline recovery file.", exception);
            } finally {
                if (tmp != null) {
                    try {
                        Files.deleteIfExists(tmp);
                    } catch (IOException ignored) {
                    }
                }
            }
        }
    }

    private void deleteBaselineRecoveryFile() {
        deleteBaselineRecoveryFile(baselineWriteSequence.incrementAndGet());
    }

    private void deleteBaselineRecoveryFile(long sequence) {
        if (!shouldApplyBaselineSequence(sequence, latestBaselineWriteSequence.get())) {
            return;
        }
        synchronized (baselineFileLock) {
            if (!shouldApplyBaselineSequence(sequence, latestBaselineWriteSequence.get())) {
                return;
            }
            try {
                Files.deleteIfExists(new File(plugin.getDataFolder(), BASELINE_RECOVERY_FILE).toPath());
                latestBaselineWriteSequence.accumulateAndGet(sequence, Math::max);
            } catch (IOException | RuntimeException ignored) {
            }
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
    record WorldDistanceState(int viewDistance, int sendViewDistance, int simulationDistance) {}
    record WorldApplyState(WorldDistanceState values, boolean ownsView, boolean ownsSend,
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
