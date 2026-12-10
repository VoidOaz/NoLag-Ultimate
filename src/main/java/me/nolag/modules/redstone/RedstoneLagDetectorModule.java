package me.nolag.modules.redstone;

import me.nolag.NoLag;
import me.nolag.config.FeatureFlags;
import me.nolag.tps.TPSMonitor;
import me.nolag.platform.PlatformDetector;
import me.nolag.platform.SchedulerAdapter;
import me.nolag.util.LoadedBlockAccess;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockRedstoneEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

public final class RedstoneLagDetectorModule implements Listener {

    private static final long RAPID_INTERVAL_NANOS = 125_000_000L;
    private static final long PROBE_INTERVAL_NANOS = 500_000_000L;
    private static final long DISTINCT_BLOCK_WINDOW_NANOS = 1_000_000_000L;
    private static final long CLEANUP_QUIET_NANOS = 8_000_000_000L;
    private static final long LOG_COOLDOWN_NANOS = 5_000_000_000L;

    private static final int BUCKET_COUNT = 12;
    private static final long BUCKET_NANOS = 100_000_000L;
    private static final int MAX_BLOCK_SAMPLES = 1024;
    private static final int INITIAL_BLOCK_SAMPLES = 16;
    private static final double MAX_SUSTAINED_HEAT = 5_000.0D;
    private static final int MAX_LOCAL_MACHINE_WEIGHT = 32;
    private static final int DEFAULT_AREA_HOT_BLOCKS = 12;
    private static final double DEFAULT_TPS_GATE = 18.0D;
    private static final long DEFAULT_MAX_FREEZE_MILLIS = 15_000L;
    private static final int MAX_FREEZE_STRIKES = 2;
    private static final long HEAT_DECAY_MIN_STEP_NANOS = 20_000_000L;

    private static final int DEFAULT_CHUNK_WARN_SCORE = 60;
    /**
     * Area-assisted ("whole chunk is a clock farm") evidence needs this much weighted chunk heat.
     * 250 was reached by two ordinary observer clocks in one chunk, so the default is far higher
     * and the hard-confirm path also requires the TPS gate and machine context.
     */
    private static final int DEFAULT_CHUNK_BLOCK_SCORE = 2_000;
    private static final long DEFAULT_HALF_LIFE_MILLIS = 20_000L;
    private static final long DEFAULT_CLOCK_WINDOW_MILLIS = 1_000L;
    private static final int DEFAULT_CLOCK_TRIGGER_COUNT = 6;
    private static final long DEFAULT_FREEZE_MILLIS = 5_000L;
    private static final int DEFAULT_MIN_EVENTS = 5;

    private static final int MAX_TRACKED_BLOCKS_PER_WORLD = 50_000;
    private static final int MAX_TRACKED_CHUNKS_PER_WORLD = 8_000;
    private static final int LAZY_PRUNE_BLOCKS_THRESHOLD = (MAX_TRACKED_BLOCKS_PER_WORLD * 4) / 5;
    private static final int LAZY_PRUNE_CHUNKS_THRESHOLD = (MAX_TRACKED_CHUNKS_PER_WORLD * 4) / 5;
    /**
     * Minimum prune budget per pass. 192 blocks per 5 s cleared a full 50k table in ~5 minutes,
     * while the quiet TTL is 8 s, so the table stayed full and new machines were never tracked.
     * Callers raise the budget to a slice of the current size.
     */
    private static final int MIN_PRUNE_BUDGET = 768;

    private volatile int chunkWarnScore;
    private volatile int chunkBlockScore;
    private volatile long chunkScoreHalfLifeNanos;

    private volatile long clockWindowNanos;
    private volatile int clockTriggerCount;
    private volatile long baseFreezeNanos;
    private volatile int minEventsBeforeWeighing;

    private volatile int singleBlockRateThreshold;
    private volatile int areaAssistedRateThreshold;
    private volatile int blockWindowCapacity;
    private volatile int areaHotBlocks;
    private volatile double tpsGate;
    private volatile long maxFreezeNanos;

    private final Plugin owner;
    private final SchedulerAdapter schedulerAdapter;
    private final boolean foliaServer;
    private final boolean useConfigThresholds;
    private final Map<UUID, WorldState> worlds = new ConcurrentHashMap<>();

    private final Set<UUID> exemptWorlds = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Set<Long>> exemptBlocks = new ConcurrentHashMap<>();

    private final LongAdder observedTransitions = new LongAdder();
    private final LongAdder suppressedTransitions = new LongAdder();
    private final LongAdder ineffectiveSuppressions = new LongAdder();
    private final LongAdder confirmedMachines = new LongAdder();
    private final LongAdder areaAssistedSuppressions = new LongAdder();
    private final LongAdder detectorErrors = new LongAdder();
    private final LongAdder tpsGateSkips = new LongAdder();

    private final AtomicBoolean shutdown = new AtomicBoolean(false);
    private final AtomicLong observedCounter = new AtomicLong();
    private volatile boolean enabled;

    private volatile SchedulerAdapter.TaskHandle maintenanceTask;
    private volatile long lastErrorLogNanos = Long.MIN_VALUE;
    private volatile long lastSuppressionLogNanos = Long.MIN_VALUE;
    private volatile boolean stackTraceLogged;
    private volatile long tpsSampleNanos = Long.MIN_VALUE;
    private volatile boolean tpsGateOpen;

    private static final int[] NEIGHBOUR_OFFSETS = buildNeighbourOffsets();

    public RedstoneLagDetectorModule(Plugin owner) {
        this(owner, null, DetectorConfig.defaults());
    }

    public RedstoneLagDetectorModule(Plugin owner, SchedulerAdapter schedulerAdapter) {
        this(owner, schedulerAdapter, DetectorConfig.defaults());
    }

    /**
     * Explicit thresholds for tests and integrations. Config keys still decide whether detection is
     * enabled at all.
     */
    public RedstoneLagDetectorModule(Plugin owner, SchedulerAdapter schedulerAdapter, DetectorConfig config) {
        if (owner == null) {
            throw new IllegalArgumentException("owner cannot be null");
        }

        this.owner = owner;
        this.schedulerAdapter = schedulerAdapter;
        this.foliaServer = schedulerAdapter != null
                ? schedulerAdapter.isFolia()
                : PlatformDetector.detect() == PlatformDetector.Platform.FOLIA;
        this.useConfigThresholds = owner.getConfig() != null;

        applyThresholdValues(config == null ? DetectorConfig.defaults() : config);

        if (this.useConfigThresholds) {
            loadThresholdsFromConfig(owner.getConfig());
            this.enabled = configAllowsDetection(owner.getConfig());
        }

        if (this.enabled) {
            startMaintenanceTask();
        }
    }

    /**
     * Detection thresholds grouped in one record. The previous constructors took seven positional
     * numbers, so {@code clockWindowMillis} and {@code clockTriggerCount} could be swapped without
     * a compile error.
     */
    public record DetectorConfig(int chunkWarnScore,
                                 int chunkBlockScore,
                                 long halfLifeMillis,
                                 long windowMillis,
                                 int triggerCount,
                                 long freezeMillis,
                                 int minEvents,
                                 int areaHotBlocks,
                                 double tpsGate,
                                 long maxFreezeMillis) {
        public static DetectorConfig defaults() {
            return new DetectorConfig(DEFAULT_CHUNK_WARN_SCORE, DEFAULT_CHUNK_BLOCK_SCORE,
                    DEFAULT_HALF_LIFE_MILLIS, DEFAULT_CLOCK_WINDOW_MILLIS, DEFAULT_CLOCK_TRIGGER_COUNT,
                    DEFAULT_FREEZE_MILLIS, DEFAULT_MIN_EVENTS, DEFAULT_AREA_HOT_BLOCKS,
                    DEFAULT_TPS_GATE, DEFAULT_MAX_FREEZE_MILLIS);
        }
    }

    /**
     * Single gate for this module. It used to require {@code features.anti-lag-machine} as well,
     * so a server that enabled only the detector never ran it (and vice versa). The detector now
     * has one switch; {@code features.anti-lag-machine} no longer controls it.
     */
    private boolean configAllowsDetection(org.bukkit.configuration.file.FileConfiguration cfg) {
        if (cfg == null || this.foliaServer) {
            return false;
        }
        String key = FeatureFlags.REDSTONE_LAG_DETECTOR;
        boolean configured = cfg.isConfigurationSection(key)
                ? cfg.getBoolean(key + ".enabled", false)
                : cfg.getBoolean(key, false);
        return configured;
    }

    private void applyThresholdValues(DetectorConfig config) {
        this.chunkWarnScore = Math.max(1, config.chunkWarnScore());
        this.chunkBlockScore = Math.max(this.chunkWarnScore + 1, config.chunkBlockScore());
        this.chunkScoreHalfLifeNanos = millisToClampedNanos(config.halfLifeMillis(), 1_000L, 600_000L);

        this.clockWindowNanos = millisToClampedNanos(config.windowMillis(), 250L, 5_000L);
        this.clockTriggerCount = clamp(config.triggerCount(), 4, 32);
        this.baseFreezeNanos = millisToClampedNanos(config.freezeMillis(), 1_000L, 120_000L);
        this.minEventsBeforeWeighing = clamp(config.minEvents(), 3, 32);
        this.areaHotBlocks = clamp(config.areaHotBlocks(), 4, 64);
        double configuredGate = config.tpsGate();
        this.tpsGate = Double.isFinite(configuredGate)
                ? Math.max(0.0D, Math.min(20.0D, configuredGate)) : 0.0D;
        this.maxFreezeNanos = millisToClampedNanos(config.maxFreezeMillis(), 1_000L, 60_000L);

        this.singleBlockRateThreshold = Math.max(24, this.clockTriggerCount * 4);
        this.areaAssistedRateThreshold = Math.max(10, this.clockTriggerCount * 2);
        this.blockWindowCapacity = computeBlockWindowCapacity(
                this.singleBlockRateThreshold, this.clockTriggerCount, this.clockWindowNanos);
    }

    private void loadThresholdsFromConfig(org.bukkit.configuration.file.FileConfiguration cfg) {
        if (cfg == null) {
            return;
        }
        String root = "features.redstone-lag-detector.";
        applyThresholdValues(new DetectorConfig(
                cfg.getInt(root + "chunk-warn-score", DEFAULT_CHUNK_WARN_SCORE),
                cfg.getInt(root + "chunk-block-score", DEFAULT_CHUNK_BLOCK_SCORE),
                cfg.getLong(root + "chunk-half-life-ms", DEFAULT_HALF_LIFE_MILLIS),
                cfg.getLong(root + "clock-window-ms", DEFAULT_CLOCK_WINDOW_MILLIS),
                cfg.getInt(root + "clock-trigger-count", DEFAULT_CLOCK_TRIGGER_COUNT),
                cfg.getLong(root + "freeze-ms", DEFAULT_FREEZE_MILLIS),
                cfg.getInt(root + "min-events", DEFAULT_MIN_EVENTS),
                cfg.getInt(root + "area-hot-blocks", DEFAULT_AREA_HOT_BLOCKS),
                cfg.getDouble(root + "tps-gate", DEFAULT_TPS_GATE),
                cfg.getLong(root + "max-freeze-ms", DEFAULT_MAX_FREEZE_MILLIS)));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        if (event != null && event.getWorld() != null) {
            UUID worldId = event.getWorld().getUID();
            worlds.remove(worldId);
            exemptBlocks.remove(worldId);
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onRedstone(BlockRedstoneEvent event) {
        if (!enabled || shutdown.get() || event == null || event.isAsynchronous()) {
            return;
        }

        try {
            handleRedstone(event);
        } catch (RuntimeException | LinkageError ex) {
            detectorErrors.increment();
            logDetectorError(ex);
        }
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGHEST)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        if (!enabled || shutdown.get() || event == null) {
            return;
        }
        try {
            handlePistonAction(event.getBlock(), true, event);
        } catch (RuntimeException | LinkageError ex) {
            detectorErrors.increment();
            logDetectorError(ex);
        }
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGHEST)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        if (!enabled || shutdown.get() || event == null) {
            return;
        }
        try {
            handlePistonAction(event.getBlock(), false, event);
        } catch (RuntimeException | LinkageError ex) {
            detectorErrors.increment();
            logDetectorError(ex);
        }
    }

    private void handleRedstone(BlockRedstoneEvent event) {
        final Block block = event.getBlock();
        if (block == null) {
            return;
        }

        final int oldCurrent = event.getOldCurrent();
        final int newCurrent = event.getNewCurrent();
        if (oldCurrent == newCurrent) {
            return;
        }

        final Material type = block.getType();
        final int machineWeight = machineWeight(type);
        final boolean suppressible = isRedstoneSuppressible(type);
        if (machineWeight == 0 && !suppressible) {
            return;
        }

        final String suppressionKind = type == Material.REDSTONE_WIRE
                ? "wire" : type.name().toLowerCase(Locale.ROOT);
        processTrackedBlock(block, type, machineWeight, suppressible,
                newCurrent > oldCurrent, Math.abs(newCurrent - oldCurrent) >= 8,
                () -> {
                    event.setNewCurrent(oldCurrent);
                    return event.getNewCurrent() == oldCurrent;
                }, suppressionKind);
    }

    private void handlePistonAction(Block block, boolean extending, Cancellable event) {
        if (block == null) {
            return;
        }

        final Material type = block.getType();
        if (type != Material.PISTON && type != Material.STICKY_PISTON) {
            return;
        }

        processTrackedBlock(block, type, machineWeight(type), true, extending, true, () -> {
            event.setCancelled(true);
            return event.isCancelled();
        }, "piston");
    }

    private void processTrackedBlock(Block block, Material type, int machineWeight, boolean suppressible,
                                     boolean activeEdge, boolean largeEvent,
                                     SuppressionAction suppressionAction, String suppressionKind) {
        final org.bukkit.World world = block.getWorld();
        final UUID worldId = world.getUID();
        if (exemptWorlds.contains(worldId)) {
            return;
        }
        final long blockKey = RedstoneBlockKey.packBlock(block.getX(), block.getY(), block.getZ());
        Set<Long> worldExemptBlocks = exemptBlocks.get(worldId);
        if (worldExemptBlocks != null && worldExemptBlocks.contains(blockKey)) {
            return;
        }

        final WorldState worldState = worlds.computeIfAbsent(worldId, ignored -> new WorldState());
        final long now = System.nanoTime();
        final long chunkKey = RedstoneBlockKey.packChunk(block.getX() >> 4, block.getZ() >> 4);

        ChunkHeat chunkHeat = acquireChunkHeat(worldState, chunkKey, now);
        if (chunkHeat == null) {
            return;
        }
        chunkHeat.record(now, machineWeight, this.chunkScoreHalfLifeNanos);

        observedTransitions.increment();
        long count = observedCounter.incrementAndGet();

        if (!suppressible) {
            if ((count & 1023L) == 0L) {
                maybePruneLazy(worldState, now);
            }
            return;
        }

        BlockHeat blockHeat = acquireBlockHeat(worldState, blockKey, now);
        if (blockHeat == null) {
            return;
        }

        if (blockHeat.isFrozen(now)) {
            blockHeat.lastSeenNanos = now;
            if (suppressionAction.apply()) {
                suppressedTransitions.increment();
            } else {
                ineffectiveSuppressions.increment();
            }
            return;
        }
        // The freeze ended: confirmation strikes go back to zero, so every further freeze has to
        // be earned again from fresh evidence instead of escalating into a permanent loop.
        blockHeat.clearExpiredFreeze(now);

        // Serialised per block: an admin unfreeze must not clear the window while an event is
        // halfway through it. The monitor is uncontended in normal play.
        synchronized (blockHeat) {
            blockHeat.observe(now, activeEdge, largeEvent, this.clockWindowNanos);
            evaluateAndSuppress(block, worldState, blockHeat, chunkHeat, blockKey, now,
                    machineWeight, suppressionAction, suppressionKind);
        }
    }

    private void evaluateAndSuppress(Block block,
                                     WorldState worldState,
                                     BlockHeat blockHeat,
                                     ChunkHeat chunkHeat,
                                     long blockKey,
                                     long now,
                                     int machineWeight,
                                     SuppressionAction suppressionAction,
                                     String suppressionKind) {
        if (blockHeat.sampleCount < minEventsBeforeWeighing) {
            maybePruneLazy(worldState, now);
            return;
        }

        if (blockHeat.nextEvaluationNanos != Long.MIN_VALUE && now - blockHeat.nextEvaluationNanos < 0L) {
            return;
        }
        blockHeat.nextEvaluationNanos = now + 50_000_000L;

        // Only evaluated blocks mark the chunk hot, so the per-event HashSet.add and the Long
        // boxing happen at most every 50 ms per block instead of on every redstone event.
        double quickRatePerSecond = blockHeat.sampleCount * (1_000_000_000.0D / this.clockWindowNanos);
        if (quickRatePerSecond >= areaAssistedRateThreshold) {
            chunkHeat.markHotBlock(now, blockKey);
        }

        final DetectionResult result = evaluate(block, blockHeat, chunkHeat, now, machineWeight);
        if (result.confidence >= 100.0D) {
            if (!isTpsGateOpen()) {
                // A healthy or spiking server must not have legitimate redstone frozen; the
                // evidence stays in the counters for later inspection.
                tpsGateSkips.increment();
                blockHeat.confidence = Math.min(99.0D, result.confidence);
                return;
            }
            if (!suppressionAction.apply()) {
                ineffectiveSuppressions.increment();
                return;
            }
            final long freeze = calculateFreezeNanos(blockHeat, result.areaAssisted);
            blockHeat.freezeUntilNanos = now + freeze;
            blockHeat.confirmationStrikes++;
            blockHeat.confidence = result.confidence;

            confirmedMachines.increment();
            if (result.areaAssisted) {
                areaAssistedSuppressions.increment();
            }
            suppressedTransitions.increment();
            logSuppression(block, result, freeze, suppressionKind);
            return;
        }

        blockHeat.confidence = Math.max(blockHeat.confidence * 0.97D, result.confidence);

        if ((observedCounter.get() & 1023L) == 0L) {
            maybePruneLazy(worldState, now);
        }
    }

    private ChunkHeat acquireChunkHeat(WorldState worldState, long chunkKey, long now) {
        ChunkHeat existing = worldState.chunks.get(chunkKey);
        if (existing != null) {
            return existing;
        }
        if (worldState.chunks.size() >= MAX_TRACKED_CHUNKS_PER_WORLD) {
            worldState.pruneLimited(now);
            if (worldState.chunks.size() >= MAX_TRACKED_CHUNKS_PER_WORLD) {
                return null;
            }
        }
        return worldState.chunks.computeIfAbsent(chunkKey, ignored -> new ChunkHeat());
    }

    private BlockHeat acquireBlockHeat(WorldState worldState, long blockKey, long now) {
        BlockHeat existing = worldState.blocks.get(blockKey);
        if (existing != null) {
            return existing;
        }
        if (worldState.blocks.size() >= MAX_TRACKED_BLOCKS_PER_WORLD) {
            worldState.pruneLimited(now);
            if (worldState.blocks.size() >= MAX_TRACKED_BLOCKS_PER_WORLD) {
                return null;
            }
        }
        return worldState.blocks.computeIfAbsent(blockKey, ignored -> new BlockHeat(this.blockWindowCapacity));
    }

    /**
     * Scores one block from bounded evidence. Weights, in order: block rate 32/18, rapid intervals
     * 18, binary alternations 18, large steps 8, local machine weight 8 (+12 at weight 8), block
     * material weight 5, chunk heat 8/24, sustained heat 5/10, chunk volume 5, area-assisted 25,
     * compact machine 20. A score below 100 never suppresses; 100 needs clock shape, machine
     * context (local weight AND chunk heat), the TPS gate and a hard-confirm signal.
     */
    private DetectionResult evaluate(Block block,
                                     BlockHeat blockHeat,
                                     ChunkHeat chunkHeat,
                                     long now,
                                     int machineWeight) {
        blockHeat.window.updateStats(now, this.clockWindowNanos);
        final int sampleCount = blockHeat.window.size;
        if (sampleCount < minEventsBeforeWeighing) {
            return DetectionResult.NONE;
        }

        if (blockHeat.nextProbeNanos == Long.MIN_VALUE || now - blockHeat.nextProbeNanos >= 0L) {
            long allowedAt = chunkHeat.nextProbeNanos.get();
            if ((allowedAt == Long.MIN_VALUE || now - allowedAt >= 0L)
                    && chunkHeat.nextProbeNanos.compareAndSet(allowedAt, now + 10_000_000L)) {
                blockHeat.localMachineWeight = inspectLocalMachine(block);
                blockHeat.nextProbeNanos = now + PROBE_INTERVAL_NANOS;
            }
        }

        final int localWeight = blockHeat.localMachineWeight;
        final ChunkSnapshot snapshot = chunkHeat.snapshotAndAdvance(now, this.chunkScoreHalfLifeNanos);
        final int weightedChunkEvents = snapshot.weightedEvents;
        final int totalChunkEvents = snapshot.totalEvents;
        final int distinctHotBlocks = snapshot.hotBlocks;
        final double sustainedHeat = snapshot.heatScore;

        double score = 0.0D;
        boolean areaAssisted = false;

        final double ratePerSecond = sampleCount * (1_000_000_000.0D / this.clockWindowNanos);

        if (ratePerSecond >= singleBlockRateThreshold) {
            score += 32.0D;
        } else if (ratePerSecond >= singleBlockRateThreshold * 0.75D) {
            score += 18.0D;
        }

        if (blockHeat.window.rapidIntervals >= Math.max(3, clockTriggerCount / 2)) {
            score += 18.0D;
        }

        if (blockHeat.window.binaryAlternations >= Math.max(4, clockTriggerCount / 2)) {
            score += 18.0D;
        }

        if (blockHeat.window.largeEvents >= Math.max(3, clockTriggerCount / 3)) {
            score += 8.0D;
        }

        if (localWeight >= 4) {
            score += 8.0D;
        }
        if (localWeight >= 8) {
            score += 12.0D;
        }
        if (machineWeight >= 4) {
            score += 5.0D;
        }

        if (weightedChunkEvents >= chunkWarnScore) {
            score += 8.0D;
        }
        if (weightedChunkEvents >= chunkBlockScore) {
            score += 24.0D;
        }
        if (sustainedHeat >= chunkWarnScore * 4.0D) {
            score += 5.0D;
        }
        if (sustainedHeat >= chunkBlockScore * 3.0D) {
            score += 10.0D;
        }
        if (totalChunkEvents >= 40) {
            score += 5.0D;
        }

        if (weightedChunkEvents >= chunkBlockScore
                && distinctHotBlocks >= areaHotBlocks
                && ratePerSecond >= areaAssistedRateThreshold) {
            score += 25.0D;
            areaAssisted = true;
        }

        final boolean compactMachine = ratePerSecond >= singleBlockRateThreshold
                && blockHeat.window.binaryAlternations >= Math.max(8, clockTriggerCount)
                && blockHeat.window.rapidIntervals >= Math.max(6, clockTriggerCount)
                && localWeight >= 12
                && weightedChunkEvents >= Math.max(chunkWarnScore * 3, (chunkBlockScore * 3) / 4);

        if (compactMachine) {
            score += 20.0D;
        }

        final boolean hasClockShape = isClockShape(
                ratePerSecond,
                blockHeat.window.binaryAlternations,
                blockHeat.window.rapidIntervals,
                singleBlockRateThreshold,
                areaAssistedRateThreshold,
                clockTriggerCount,
                areaAssisted
        );
        // Both signals are required: a dense chunk alone is normal (sorting systems, lamps), and
        // a local machine alone is a normal clock. Requiring both stops the false positives that
        // four comparator clocks produced with the old OR.
        final boolean hasMachineContext = localWeight >= 8 && weightedChunkEvents >= chunkBlockScore;

        if (!hasClockShape || !hasMachineContext) {
            return new DetectionResult(Math.min(score, 94.0D), false,
                    ratePerSecond, weightedChunkEvents, distinctHotBlocks);
        }

        final boolean hardConfirmed = areaAssisted || compactMachine;
        if (!hardConfirmed) {
            score = Math.min(score, 99.0D);
        } else {
            score = Math.max(score, 100.0D);
        }

        return new DetectionResult(Math.min(score, 100.0D), areaAssisted,
                ratePerSecond, weightedChunkEvents, distinctHotBlocks);
    }

    static boolean isClockShape(double ratePerSecond,
                                int binaryAlternations,
                                int rapidIntervals,
                                int singleBlockRateThreshold,
                                int areaAssistedRateThreshold,
                                int clockTriggerCount,
                                boolean areaAssisted) {
        final boolean hasSingleClockShape = ratePerSecond >= singleBlockRateThreshold
                && binaryAlternations >= Math.max(8, clockTriggerCount)
                && rapidIntervals >= Math.max(6, clockTriggerCount);
        final boolean hasAreaClockShape = areaAssisted
                && ratePerSecond >= areaAssistedRateThreshold
                && binaryAlternations >= Math.max(4, (clockTriggerCount + 1) / 2)
                && rapidIntervals >= Math.max(3, clockTriggerCount / 2);
        return hasSingleClockShape || hasAreaClockShape;
    }

    /**
     * Freeze length grows with repeated confirmations but is capped by {@code max-freeze-ms}
     * (15 s by default). Strikes reset when the block goes quiet, and the old 30 s ceiling that
     * turned into a permanent freeze loop is gone.
     */
    private long calculateFreezeNanos(BlockHeat state, boolean areaAssisted) {
        final int strike = Math.min(MAX_FREEZE_STRIKES, Math.max(0, state.confirmationStrikes));
        long duration = baseFreezeNanos * (1L << strike);
        if (areaAssisted) {
            duration += baseFreezeNanos / 2L;
        }
        return Math.min(maxFreezeNanos, duration);
    }

    /**
     * Suppression is gated on server health. TPS is read from the server API (the module only has
     * a {@link Plugin} reference) and cached for 500 ms so the 20k-event/s path does not poll it.
     * Unknown TPS fails closed: nothing is frozen when the value cannot be read.
     */
    private boolean isTpsGateOpen() {
        final double gate = this.tpsGate;
        if (gate <= 0.0D) {
            return true;
        }
        final long now = System.nanoTime();
        if (tpsSampleNanos != Long.MIN_VALUE && now - tpsSampleNanos < 500_000_000L) {
            return tpsGateOpen;
        }
        boolean open;
        TPSMonitor monitor = owner instanceof NoLag noLag ? noLag.getTPSMonitor() : null;
        if (monitor != null && monitor.isRunning() && Double.isFinite(monitor.getTPS())) {
            open = monitor.getTPS() <= gate;
            tpsSampleNanos = now;
            tpsGateOpen = open;
            return open;
        }
        try {
            double[] tps = Bukkit.getTPS();
            open = tps != null && tps.length > 0 && Double.isFinite(tps[0]) && tps[0] <= gate;
        } catch (RuntimeException | LinkageError ignored) {
            open = false;
        }
        tpsSampleNanos = now;
        tpsGateOpen = open;
        return open;
    }

    private static final int[][] CARDINAL_OFFSETS = {
            {1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}
    };

    /**
     * Reads the neighbouring materials through the coordinate overload. {@code getRelative()} built
     * 26 {@code Block} objects per probe; at ~100 probes/s per chunk that was thousands of objects
     * per second.
     */
    private int inspectLocalMachine(Block block) {
        int total = 0;
        int machineryCount = 0;
        final org.bukkit.World world = block.getWorld();
        final int originX = block.getX();
        final int originY = block.getY();
        final int originZ = block.getZ();

        for (int[] offset : CARDINAL_OFFSETS) {
            final int weight = machineWeight(LoadedBlockAccess.type(world,
                    originX + offset[0], originY + offset[1], originZ + offset[2]));
            total += weight;
            if (weight >= 2) {
                machineryCount++;
            }
        }

        if (machineryCount == 0 && total == 0) {
            return 0;
        }

        for (int i = 0; i < NEIGHBOUR_OFFSETS.length; i += 3) {
            final int dx = NEIGHBOUR_OFFSETS[i];
            final int dy = NEIGHBOUR_OFFSETS[i + 1];
            final int dz = NEIGHBOUR_OFFSETS[i + 2];

            if ((dx == 0 && dy == 0) || (dx == 0 && dz == 0) || (dy == 0 && dz == 0)) {
                continue;
            }
            final int weight = machineWeight(LoadedBlockAccess.type(world,
                    originX + dx, originY + dy, originZ + dz));
            total += weight;
            if (weight >= 2) {
                machineryCount++;
            }
        }

        if (machineryCount >= 3) {
            total += 2;
        }
        if (machineryCount >= 6) {
            total += 3;
        }
        return Math.min(MAX_LOCAL_MACHINE_WEIGHT, total);
    }

    private void startMaintenanceTask() {
        if (schedulerAdapter != null) {
            SchedulerAdapter.TaskHandle handle = schedulerAdapter.runGlobalTimer(this::maintenance, 100L, 100L);
            maintenanceTask = handle == null || handle.isCancelled() ? null : handle;
            if (maintenanceTask == null) {
                owner.getLogger().warning("[NoLag][Redstone] Maintenance task could not be scheduled; "
                        + "tracked chunks will not be pruned until the next reload.");
            }
            return;
        }

        try {
            maintenanceTask = new BukkitTaskHandleAdapter(
                    Bukkit.getScheduler().runTaskTimer(owner, this::maintenance, 100L, 100L));
        } catch (RuntimeException failure) {
            maintenanceTask = null;
            owner.getLogger().warning("[NoLag][Redstone] Maintenance task could not be scheduled: "
                    + failure.getClass().getSimpleName());
        }
    }

    private void maintenance() {
        if (shutdown.get() || !enabled) {
            return;
        }
        try {
            final long now = System.nanoTime();
            for (Map.Entry<UUID, WorldState> entry : worlds.entrySet()) {
                final WorldState state = entry.getValue();
                state.prune(now);
                if (state.isEmpty()) {
                    worlds.remove(entry.getKey(), state);
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            // A repeating task must survive one bad world state.
            detectorErrors.increment();
            logDetectorError(ex);
        }
    }

    private void maybePruneLazy(WorldState state, long now) {
        if (state.blocks.size() < LAZY_PRUNE_BLOCKS_THRESHOLD
                && state.chunks.size() < LAZY_PRUNE_CHUNKS_THRESHOLD) {
            return;
        }
        state.pruneLimited(now);
    }

    public synchronized void shutdown() {
        if (!shutdown.compareAndSet(false, true)) {
            return;
        }
        enabled = false;

        final SchedulerAdapter.TaskHandle task = maintenanceTask;
        maintenanceTask = null;
        if (task != null && !task.isCancelled()) {
            try {
                task.cancel();
            } catch (RuntimeException ignored) {
            }
        }

        worlds.clear();
        exemptWorlds.clear();
        exemptBlocks.clear();
    }

    public boolean isSuspicious(Block block) {
        if (block == null) return false;
        final WorldState state = worlds.get(block.getWorld().getUID());
        if (state == null) return false;

        final ChunkHeat heat = state.chunks.get(RedstoneBlockKey.packChunk(block.getX() >> 4, block.getZ() >> 4));
        if (heat == null) return false;
        return heat.peekWeightedEvents(System.nanoTime()) >= chunkWarnScore;
    }

    public boolean isActiveClock(Block block) {
        if (block == null) return false;
        final WorldState state = worlds.get(block.getWorld().getUID());
        if (state == null) return false;

        final BlockHeat heat = state.blocks.get(RedstoneBlockKey.packBlock(block.getX(), block.getY(), block.getZ()));
        return heat != null && heat.isFrozen(System.nanoTime());
    }

    public double getConfidence(Block block) {
        if (block == null) return 0.0D;
        final WorldState state = worlds.get(block.getWorld().getUID());
        if (state == null) return 0.0D;
        final BlockHeat heat = state.blocks.get(RedstoneBlockKey.packBlock(block.getX(), block.getY(), block.getZ()));
        return heat == null ? 0.0D : heat.confidence;
    }

    public void clearArea(Block block) {
        if (block == null) return;
        final WorldState state = worlds.get(block.getWorld().getUID());
        if (state == null) return;

        final long chunkKey = RedstoneBlockKey.packChunk(block.getX() >> 4, block.getZ() >> 4);
        state.chunks.remove(chunkKey);

        List<Long> keysToRemove = new ArrayList<>();
        for (Long packed : state.blocks.keySet()) {
            if (RedstoneBlockKey.chunkFromBlockKey(packed) == chunkKey) {
                keysToRemove.add(packed);
            }
        }
        for (Long key : keysToRemove) {
            state.blocks.remove(key);
        }
    }

    public void unfreeze(Block block) {
        if (block == null) return;
        final WorldState state = worlds.get(block.getWorld().getUID());
        if (state == null) return;
        final BlockHeat heat = state.blocks.get(RedstoneBlockKey.packBlock(block.getX(), block.getY(), block.getZ()));
        if (heat != null) {
            synchronized (heat) {
                heat.clearFreeze();
            }
        }
    }

    /** Exempts a world by UUID, so a world rename does not silently drop the exemption. */
    public void exemptWorld(String worldName) {
        if (worldName == null || worldName.isEmpty()) {
            return;
        }
        org.bukkit.World world = Bukkit.getWorld(worldName);
        if (world != null) {
            exemptWorld(world.getUID());
        }
    }

    public void exemptWorld(UUID worldId) {
        if (worldId != null) {
            exemptWorlds.add(worldId);
        }
    }

    public void unexemptWorld(String worldName) {
        if (worldName == null || worldName.isEmpty()) {
            return;
        }
        org.bukkit.World world = Bukkit.getWorld(worldName);
        if (world != null) {
            unexemptWorld(world.getUID());
        }
    }

    public void unexemptWorld(UUID worldId) {
        if (worldId != null) {
            exemptWorlds.remove(worldId);
        }
    }

    public Set<UUID> getExemptWorlds() {
        return Set.copyOf(exemptWorlds);
    }

    /** Drops expired tracked state now; also used by the periodic cache trim. */
    public int trimCaches() {
        if (!enabled) {
            return 0;
        }
        final long now = System.nanoTime();
        int removed = 0;
        for (Map.Entry<UUID, WorldState> entry : worlds.entrySet()) {
            final WorldState state = entry.getValue();
            final int before = state.totalEntries();
            state.pruneLimited(now);
            removed += Math.max(0, before - state.totalEntries());
            if (state.isEmpty()) {
                worlds.remove(entry.getKey(), state);
            }
        }
        return removed;
    }

    public void exemptBlock(Block block) {
        if (block != null) {
            UUID worldId = block.getWorld().getUID();
            long blockKey = RedstoneBlockKey.packBlock(block.getX(), block.getY(), block.getZ());
            exemptBlocks.computeIfAbsent(worldId, ignored -> ConcurrentHashMap.newKeySet()).add(blockKey);
        }
    }

    public void unexemptBlock(Block block) {
        if (block != null) {
            UUID worldId = block.getWorld().getUID();
            long blockKey = RedstoneBlockKey.packBlock(block.getX(), block.getY(), block.getZ());
            exemptBlocks.computeIfPresent(worldId, (ignored, keys) -> {
                keys.remove(blockKey);
                return keys.isEmpty() ? null : keys;
            });
        }
    }

    public long getObservedTransitions() {
        return observedTransitions.sum();
    }

    public long getSuppressedTransitions() {
        return suppressedTransitions.sum();
    }

    public long getIneffectiveSuppressions() {
        return ineffectiveSuppressions.sum();
    }

    public long getConfirmedMachines() {
        return confirmedMachines.sum();
    }

    public long getAreaAssistedSuppressions() {
        return areaAssistedSuppressions.sum();
    }

    public long getDetectorErrors() {
        return detectorErrors.sum();
    }

    /** Confirmations that were skipped because the server TPS was above the gate. */
    public long getTpsGateSkips() {
        return tpsGateSkips.sum();
    }

    public int getChunkBlockScore() {
        return chunkBlockScore;
    }

    public int getAreaHotBlockThreshold() {
        return areaHotBlocks;
    }

    public double getTpsGate() {
        return tpsGate;
    }

    public long getBaseFreezeMillis() {
        return baseFreezeNanos / 1_000_000L;
    }

    public long getMaxFreezeMillis() {
        return maxFreezeNanos / 1_000_000L;
    }

    public int getTrackedWorldCount() {
        return worlds.size();
    }

    public int getTrackedBlockCount() {
        int total = 0;
        for (WorldState state : worlds.values()) {
            total += state.blocks.size();
        }
        return total;
    }

    public int getTrackedChunkCount() {
        int total = 0;
        for (WorldState state : worlds.values()) {
            total += state.chunks.size();
        }
        return total;
    }

    private void logDetectorError(Throwable ex) {
        final long now = System.nanoTime();
        if (lastErrorLogNanos != Long.MIN_VALUE && now - lastErrorLogNanos < LOG_COOLDOWN_NANOS) {
            return;
        }
        lastErrorLogNanos = now;
        final String message = "[NoLag][Redstone] detector failed open: "
                + ex.getClass().getSimpleName() + ": " + String.valueOf(ex.getMessage());
        if (!stackTraceLogged) {
            // The first error carries the stack; later ones stay single-line to avoid log spam.
            stackTraceLogged = true;
            owner.getLogger().log(java.util.logging.Level.WARNING, message, ex);
            return;
        }
        owner.getLogger().warning(message);
    }

    private static int machineWeight(Material material) {
        return RedstoneMaterials.machineWeight(material);
    }

    static boolean isRedstoneSuppressible(Material material) {
        return RedstoneMaterials.isSuppressible(material);
    }

    private void logSuppression(Block block, DetectionResult result, long freezeNanos, String kind) {
        final long now = System.nanoTime();
        if (lastSuppressionLogNanos != Long.MIN_VALUE && now - lastSuppressionLogNanos < LOG_COOLDOWN_NANOS) {
            return;
        }
        lastSuppressionLogNanos = now;

        owner.getLogger().warning(
                "[NoLag][Redstone] suppressed high-confidence machine (" + kind + ") at "
                        + block.getWorld().getName() + ':'
                        + block.getX() + ':' + block.getY() + ':' + block.getZ()
                        + " confidence=" + Math.round(result.confidence)
                        + " blockRate=" + String.format(Locale.ROOT, "%.1f", result.blockRate)
                        + "/s chunkWeighted=" + result.chunkWeightedEvents
                        + " hotBlocks=" + result.hotBlocks
                        + " freeze=" + (freezeNanos / 1_000_000L) + "ms");
    }

    static int computeBlockWindowCapacity(int singleBlockRateThreshold, int clockTriggerCount, long clockWindowNanos) {
        int scaled = (int) Math.ceil(singleBlockRateThreshold * (clockWindowNanos / 1_000_000_000.0D)) + 8;
        int floorCapacity = Math.max(32, clockTriggerCount * 8);
        return Math.min(MAX_BLOCK_SAMPLES, Math.max(floorCapacity, scaled));
    }

    int getBlockWindowCapacity() {
        return blockWindowCapacity;
    }

    private static int clamp(int value, int min, int max) {
        return value < min ? min : (value > max ? max : value);
    }

    private static long millisToClampedNanos(long millis, long minMillis, long maxMillis) {
        long boundedMillis = Math.max(minMillis, Math.min(maxMillis, millis));
        return boundedMillis * 1_000_000L;
    }

    private static int[] buildNeighbourOffsets() {
        final int[] offsets = new int[26 * 3];
        int cursor = 0;
        for (int x = -1; x <= 1; x++) {
            for (int y = -1; y <= 1; y++) {
                for (int z = -1; z <= 1; z++) {
                    if (x == 0 && y == 0 && z == 0) continue;
                    offsets[cursor++] = x;
                    offsets[cursor++] = y;
                    offsets[cursor++] = z;
                }
            }
        }
        return offsets;
    }

    public synchronized void reload() {
        if (shutdown.get()) {
            return;
        }
        if (owner != null && owner.getConfig() != null) {
            final int previousCapacity = this.blockWindowCapacity;
            if (useConfigThresholds) {
                loadThresholdsFromConfig(owner.getConfig());
            }
            if (previousCapacity != this.blockWindowCapacity) {
                // Existing windows keep the old capacity; they would under-count new samples
                // until they expired, so the tracked block state is rebuilt instead.
                for (WorldState state : worlds.values()) {
                    state.blocks.clear();
                }
                owner.getLogger().info("[NoLag][Redstone] Block window capacity changed from "
                        + previousCapacity + " to " + this.blockWindowCapacity
                        + "; tracked block state was reset.");
            }
            this.enabled = configAllowsDetection(owner.getConfig());
        }
        if (!enabled) {
            owner.getLogger().info("[NoLag][Redstone] Detection is off; set "
                    + "features.redstone-lag-detector.enabled to true to enable it.");
            worlds.clear();
            if (maintenanceTask != null) {
                maintenanceTask.cancel();
                maintenanceTask = null;
            }
        } else {
            final long now = System.nanoTime();
            for (WorldState state : worlds.values()) {
                state.prune(now);
            }
            if (maintenanceTask == null || maintenanceTask.isCancelled()) {
                startMaintenanceTask();
            }
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public synchronized void setEnabled(boolean enabled) {
        if (shutdown.get()) {
            return;
        }
        final boolean configAllowed = owner.getConfig() == null || configAllowsDetection(owner.getConfig());
        this.enabled = enabled && !this.foliaServer && configAllowed;
        if (this.enabled && (maintenanceTask == null || maintenanceTask.isCancelled())) {
            startMaintenanceTask();
        } else if (!this.enabled) {
            if (maintenanceTask != null) {
                maintenanceTask.cancel();
                maintenanceTask = null;
            }
            worlds.clear();
        }
    }

    @FunctionalInterface
    private interface SuppressionAction {
        boolean apply();
    }

    static final class WorldState {
        final Map<Long, BlockHeat> blocks = new ConcurrentHashMap<>();
        final Map<Long, ChunkHeat> chunks = new ConcurrentHashMap<>();

        private Iterator<Map.Entry<Long, BlockHeat>> blockCursor;
        private Iterator<Map.Entry<Long, ChunkHeat>> chunkCursor;

        void prune(long now) {
            pruneLimited(now);
        }

        int totalEntries() {
            return blocks.size() + chunks.size();
        }

        /**
         * Prunes a slice of the table per pass: at least {@link #MIN_PRUNE_BUDGET} entries and an
         * eighth of the current size, so a full 50k table drains in seconds instead of minutes.
         */
        synchronized void pruneLimited(long now) {
            int blockBudget = Math.min(Math.max(MIN_PRUNE_BUDGET, blocks.size() / 8), blocks.size());
            for (int i = 0; i < blockBudget; i++) {
                if (blockCursor == null || !blockCursor.hasNext()) {
                    blockCursor = blocks.entrySet().iterator();
                }
                if (!blockCursor.hasNext()) {
                    break;
                }
                var entry = blockCursor.next();
                BlockHeat heat = entry.getValue();
                if (!heat.isFrozen(now) && heat.lastSeenNanos != Long.MIN_VALUE
                        && now - heat.lastSeenNanos > CLEANUP_QUIET_NANOS) {
                    blocks.remove(entry.getKey(), heat);
                }
            }
            int chunkBudget = Math.min(Math.max(MIN_PRUNE_BUDGET / 4, chunks.size() / 8), chunks.size());
            for (int i = 0; i < chunkBudget; i++) {
                if (chunkCursor == null || !chunkCursor.hasNext()) {
                    chunkCursor = chunks.entrySet().iterator();
                }
                if (!chunkCursor.hasNext()) {
                    break;
                }
                var entry = chunkCursor.next();
                ChunkHeat heat = entry.getValue();
                long lastEvent = heat.lastEventNanos();
                if (lastEvent != Long.MIN_VALUE && now - lastEvent > CLEANUP_QUIET_NANOS) {
                    chunks.remove(entry.getKey(), heat);
                }
            }
        }

        boolean isEmpty() {
            return blocks.isEmpty() && chunks.isEmpty();
        }
    }

    private static final class BlockHeat {
        final SlidingWindow window;

        volatile long lastSeenNanos = Long.MIN_VALUE;
        volatile long freezeUntilNanos = Long.MIN_VALUE;

        long nextEvaluationNanos = Long.MIN_VALUE;
        long nextProbeNanos = Long.MIN_VALUE;
        int sampleCount;
        int localMachineWeight;
        int confirmationStrikes;
        volatile double confidence;

        BlockHeat(int sampleCapacity) {
            this.window = new SlidingWindow(
                    Math.min(INITIAL_BLOCK_SAMPLES, sampleCapacity), sampleCapacity);
        }

        void observe(long now, boolean powered, boolean largeEvent, long windowNanos) {
            if (lastSeenNanos != Long.MIN_VALUE && now - lastSeenNanos > CLEANUP_QUIET_NANOS) {
                confirmationStrikes = 0;
                confidence = 0.0D;
            }
            this.window.add(now, powered, largeEvent);
            this.window.expire(now, windowNanos);
            this.sampleCount = this.window.size;
            this.lastSeenNanos = now;
        }

        /**
         * Lifts a freeze and clears the evidence, so the next confirmation starts from zero. Must
         * be called while holding this block's monitor.
         */
        void clearFreeze() {
            freezeUntilNanos = Long.MIN_VALUE;
            confirmationStrikes = 0;
            confidence *= 0.5D;
            window.clear();
        }

        void clearExpiredFreeze(long now) {
            if (freezeUntilNanos != Long.MIN_VALUE && now - freezeUntilNanos >= 0L) {
                freezeUntilNanos = Long.MIN_VALUE;
                confirmationStrikes = 0;
            }
        }

        boolean isFrozen(long now) {
            return freezeUntilNanos != Long.MIN_VALUE && now - freezeUntilNanos < 0L;
        }
    }

    /**
     * Ring buffer of recent transitions. It starts at {@value #INITIAL_BLOCK_SAMPLES} slots and
     * doubles up to the configured window capacity, so only blocks that really fire often allocate
     * the full window.
     */
    private static final class SlidingWindow {
        long[] timestamps;
        byte[] states;
        byte[] amplitudes;
        final int maxLength;
        int head;
        int size;

        int rapidIntervals;
        int binaryAlternations;
        int largeEvents;

        SlidingWindow(int initialCapacity, int maxCapacity) {
            this.maxLength = Math.max(INITIAL_BLOCK_SAMPLES, maxCapacity);
            int length = Math.max(INITIAL_BLOCK_SAMPLES, Math.min(initialCapacity, maxLength));
            timestamps = new long[length];
            states = new byte[length];
            amplitudes = new byte[length];
        }

        void add(long now, boolean powered, boolean largeEvent) {
            if (size == timestamps.length) {
                if (timestamps.length < maxLength) {
                    grow();
                } else {
                    head = (head + 1) % timestamps.length;
                    size--;
                }
            }
            int tail = (head + size) % timestamps.length;
            timestamps[tail] = now;
            states[tail] = (byte) (powered ? 1 : 0);
            amplitudes[tail] = (byte) (largeEvent ? 1 : 0);
            size++;
        }

        private void grow() {
            int nextLength = Math.min(maxLength, Math.max(INITIAL_BLOCK_SAMPLES, timestamps.length * 2));
            if (nextLength <= timestamps.length) {
                return;
            }
            long[] grownTimestamps = new long[nextLength];
            byte[] grownStates = new byte[nextLength];
            byte[] grownAmplitudes = new byte[nextLength];
            for (int i = 0; i < size; i++) {
                int from = (head + i) % timestamps.length;
                grownTimestamps[i] = timestamps[from];
                grownStates[i] = states[from];
                grownAmplitudes[i] = amplitudes[from];
            }
            timestamps = grownTimestamps;
            states = grownStates;
            amplitudes = grownAmplitudes;
            head = 0;
        }

        boolean lastState() {
            if (size == 0) {
                return false;
            }
            int tail = (head + size - 1) % timestamps.length;
            return states[tail] != 0;
        }

        void expire(long now, long windowNanos) {
            while (size > 0 && now - timestamps[head] > windowNanos) {
                head = (head + 1) % timestamps.length;
                size--;
            }
        }

        void updateStats(long now, long windowNanos) {
            expire(now, windowNanos);

            rapidIntervals = 0;
            binaryAlternations = 0;
            largeEvents = 0;

            if (size == 0) {
                return;
            }

            int previousIndex = head;
            byte previousState = states[previousIndex];
            largeEvents = amplitudes[previousIndex];

            for (int i = 1; i < size; i++) {
                int index = (head + i) % timestamps.length;
                long dt = timestamps[index] - timestamps[previousIndex];

                if (dt <= RAPID_INTERVAL_NANOS) {
                    rapidIntervals++;
                }
                if (states[index] != previousState) {
                    binaryAlternations++;
                }
                largeEvents += amplitudes[index];

                previousState = states[index];
                previousIndex = index;
            }
        }

        void clear() {
            head = 0;
            size = 0;
            rapidIntervals = 0;
            binaryAlternations = 0;
            largeEvents = 0;
        }
    }

    private static final class ChunkSnapshot {
        final int weightedEvents;
        final int totalEvents;
        final int hotBlocks;
        final double heatScore;

        ChunkSnapshot(int weightedEvents, int totalEvents, int hotBlocks, double heatScore) {
            this.weightedEvents = weightedEvents;
            this.totalEvents = totalEvents;
            this.hotBlocks = hotBlocks;
            this.heatScore = heatScore;
        }
    }

    private static final class ChunkHeat {
        final int[] totalBuckets = new int[BUCKET_COUNT];
        final int[] weightedBuckets = new int[BUCKET_COUNT];
        final Set<Long> hotBlocks = new HashSet<>(16);
        final AtomicLong nextProbeNanos = new AtomicLong(Long.MIN_VALUE);

        long bucketStartNanos = Long.MIN_VALUE;
        long hotBlockWindowStartNanos = Long.MIN_VALUE;
        volatile long lastEventNanos = Long.MIN_VALUE;
        long lastHeatUpdateNanos = Long.MIN_VALUE;

        int cursor;
        int totalEvents;
        int weightedEvents;
        double heatScore;

        synchronized void record(long now, int machineWeight, long halfLifeNanos) {
            rotate(now);
            decayHeat(now, halfLifeNanos);

            totalBuckets[cursor] = saturatingAdd(totalBuckets[cursor], 1);
            totalEvents = saturatingAdd(totalEvents, 1);

            int weight = Math.max(0, machineWeight);
            if (weight > 0) {
                weightedBuckets[cursor] = saturatingAdd(weightedBuckets[cursor], weight);
                weightedEvents = saturatingAdd(weightedEvents, weight);
                heatScore = Math.min(MAX_SUSTAINED_HEAT, heatScore + weight);
            }

            lastEventNanos = now;
        }

        synchronized void markHotBlock(long now, long blockKey) {
            if (hotBlockWindowStartNanos == Long.MIN_VALUE
                    || now - hotBlockWindowStartNanos >= DISTINCT_BLOCK_WINDOW_NANOS) {
                hotBlocks.clear();
                hotBlockWindowStartNanos = now;
            }

            if (hotBlocks.size() < 256) {
                hotBlocks.add(blockKey);
            }
        }

        synchronized ChunkSnapshot snapshotAndAdvance(long now, long halfLifeNanos) {
            rotate(now);
            decayHeat(now, halfLifeNanos);
            if (hotBlockWindowStartNanos != Long.MIN_VALUE
                    && now - hotBlockWindowStartNanos >= DISTINCT_BLOCK_WINDOW_NANOS) {
                hotBlocks.clear();
                hotBlockWindowStartNanos = now;
            }
            return new ChunkSnapshot(weightedEvents, totalEvents, hotBlocks.size(), heatScore);
        }

        synchronized int peekWeightedEvents(long now) {
            if (bucketStartNanos == Long.MIN_VALUE) {
                return weightedEvents;
            }
            long elapsed = now - bucketStartNanos;
            if (elapsed < BUCKET_NANOS) {
                return weightedEvents;
            }
            long steps = elapsed / BUCKET_NANOS;
            if (steps >= BUCKET_COUNT) {
                return 0;
            }
            int remaining = weightedEvents;
            int tempCursor = cursor;
            for (int i = 0; i < steps; i++) {
                tempCursor = (tempCursor + 1) % BUCKET_COUNT;
                remaining -= weightedBuckets[tempCursor];
            }
            return Math.max(0, remaining);
        }

        long lastEventNanos() {
            return lastEventNanos;
        }

        private void decayHeat(long now, long halfLifeNanos) {
            if (lastHeatUpdateNanos == Long.MIN_VALUE) {
                lastHeatUpdateNanos = now;
                return;
            }
            long elapsed = now - lastHeatUpdateNanos;
            // Decay is skipped for ticks shorter than 20 ms and folded into the next sample, so the
            // expensive pow runs tens of times per second per chunk, not once per redstone event.
            if (elapsed >= HEAT_DECAY_MIN_STEP_NANOS) {
                double factor = Math.exp(-0.6931471805599453D * elapsed / (double) halfLifeNanos);
                heatScore *= factor;
                lastHeatUpdateNanos = now;
            }
        }

        private static int saturatingAdd(int current, int increment) {
            if (increment <= 0) return current;
            return current > Integer.MAX_VALUE - increment ? Integer.MAX_VALUE : current + increment;
        }

        private void rotate(long now) {
            if (bucketStartNanos == Long.MIN_VALUE) {
                bucketStartNanos = now;
                cursor = 0;
                return;
            }

            long elapsed = now - bucketStartNanos;
            if (elapsed < BUCKET_NANOS) {
                return;
            }

            long steps = elapsed / BUCKET_NANOS;
            if (steps >= BUCKET_COUNT) {
                for (int i = 0; i < BUCKET_COUNT; i++) {
                    totalBuckets[i] = 0;
                    weightedBuckets[i] = 0;
                }
                totalEvents = 0;
                weightedEvents = 0;
                cursor = 0;
                bucketStartNanos = now;
                return;
            }

            for (int i = 0; i < steps; i++) {
                cursor = (cursor + 1) % BUCKET_COUNT;
                totalBuckets[cursor] = 0;
                weightedBuckets[cursor] = 0;
            }

            int recomputedTotal = 0;
            int recomputedWeighted = 0;
            for (int i = 0; i < BUCKET_COUNT; i++) {
                recomputedTotal = saturatingAdd(recomputedTotal, totalBuckets[i]);
                recomputedWeighted = saturatingAdd(recomputedWeighted, weightedBuckets[i]);
            }
            totalEvents = recomputedTotal;
            weightedEvents = recomputedWeighted;

            bucketStartNanos += steps * BUCKET_NANOS;
        }
    }

    private record DetectionResult(double confidence,
                                   boolean areaAssisted,
                                   double blockRate,
                                   int chunkWeightedEvents,
                                   int hotBlocks) {
        static final DetectionResult NONE = new DetectionResult(0.0D, false, 0.0D, 0, 0);
    }

    private static final class BukkitTaskHandleAdapter implements SchedulerAdapter.TaskHandle {
        private final org.bukkit.scheduler.BukkitTask task;

        BukkitTaskHandleAdapter(org.bukkit.scheduler.BukkitTask task) {
            if (task == null) {
                throw new IllegalArgumentException("task cannot be null");
            }
            this.task = task;
        }

        @Override
        public void cancel() {
            if (!task.isCancelled()) {
                task.cancel();
            }
        }

        @Override
        public boolean isCancelled() {
            return task.isCancelled();
        }
    }
}
