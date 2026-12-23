package me.nolag.modules.redstone;

import me.nolag.NoLag;
import me.nolag.commands.Chat;
import me.nolag.config.FeatureFlags;
import me.nolag.platform.PlatformDetector;
import me.nolag.platform.SchedulerAdapter;
import me.nolag.text.AdventureText;
import me.nolag.tps.TPSMonitor;
import me.nolag.util.LoadedBlockAccess;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockRedstoneEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.plugin.Plugin;

import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

public final class RedstoneLagDetectorModule implements Listener {

    private static final String CONFIG_ROOT = FeatureFlags.REDSTONE_LAG_DETECTOR + ".";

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
    private static final int DEFAULT_CHUNK_BLOCK_SCORE = 2_000;
    private static final long DEFAULT_HALF_LIFE_MILLIS = 20_000L;
    private static final long DEFAULT_CLOCK_WINDOW_MILLIS = 1_000L;
    private static final int DEFAULT_CLOCK_TRIGGER_COUNT = 6;
    private static final long DEFAULT_FREEZE_MILLIS = 5_000L;
    private static final int DEFAULT_MIN_EVENTS = 5;

    private static final int MAX_TRACKED_BLOCKS_PER_WORLD = 50_000;
    private static final int MAX_TRACKED_CHUNKS_PER_WORLD = 8_000;
    private static final int MAX_EXEMPT_BLOCKS_PER_WORLD = 10_000;
    private static final int MAX_ACTIVE_FREEZES_PER_WORLD = 2_048;
    private static final int RECOVERY_RING_CAPACITY = 512;
    private static final int MAX_RECOVERY_RING_CAPACITY = MAX_ACTIVE_FREEZES_PER_WORLD * 4;
    private static final int RECOVERY_BATCH_PER_WORLD = 128;
    private static final long RECOVERY_TIME_BUDGET_NANOS = 2_000_000L;
    private static final int SHUTDOWN_RECOVERY_MAX_BLOCKS = 256;
    private static final long SHUTDOWN_RECOVERY_BUDGET_NANOS = 5_000_000L;
    private static final int MIN_PRUNE_BUDGET = 768;
    private static final int MAX_FROZEN_EVICTION_SKIP = 16;
    private static final int MAX_INEFFECTIVE_STRIKES = 3;
    private static final long INEFFECTIVE_BACKOFF_NANOS = 500_000_000L;
    private static final long PLAYER_NOTIFY_COOLDOWN_NANOS = 15_000_000_000L;
    private static final double PLAYER_NOTIFY_RADIUS_SQUARED = 48.0D * 48.0D;
    private static final int MAX_NOTIFY_COOLDOWN_ENTRIES = 512;

    private static final int[] DIAGONAL_OFFSETS = buildDiagonalOffsets();
    private static final int[][] CARDINAL_OFFSETS = {
            {1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}
    };

    private final Plugin owner;
    private final SchedulerAdapter schedulerAdapter;
    private final boolean foliaServer;
    private final boolean hasNativeBukkitTps;
    private final boolean hasNativeBukkitMspt;

    private final Map<UUID, WorldState> worlds = new ConcurrentHashMap<>();
    private final Set<UUID> exemptWorlds = ConcurrentHashMap.newKeySet();
    private final Set<String> exemptWorldNames = ConcurrentHashMap.newKeySet();
    private final Map<UUID, LongLruMap<Boolean>> exemptBlocks = new ConcurrentHashMap<>();
    private final Map<UUID, Long> playerNotifyCooldowns = new ConcurrentHashMap<>();

    private volatile DetectorSettings settings;
    private volatile boolean enabled;

    private final LongAdder observedTransitions = new LongAdder();
    private final LongAdder suppressedTransitions = new LongAdder();
    private final LongAdder ineffectiveSuppressions = new LongAdder();
    private final LongAdder recoveredBlocks = new LongAdder();
    private final LongAdder confirmedMachines = new LongAdder();
    private final LongAdder areaAssistedSuppressions = new LongAdder();
    private final LongAdder detectorErrors = new LongAdder();
    private final LongAdder tpsGateSkips = new LongAdder();

    private final AtomicBoolean shutdown = new AtomicBoolean(false);
    private volatile SchedulerAdapter.TaskHandle maintenanceTask;
    private volatile SchedulerAdapter.TaskHandle recoveryDrainTask;

    private final AtomicLong lastErrorLogNanos = new AtomicLong(Long.MIN_VALUE);
    private final AtomicLong lastSuppressionLogNanos = new AtomicLong(Long.MIN_VALUE);
    private final AtomicBoolean stackTraceLogged = new AtomicBoolean();
    private volatile TpsGateSample cachedTpsGate;

    public RedstoneLagDetectorModule(Plugin owner) {
        this(owner, null, DetectorConfig.defaults());
    }

    public RedstoneLagDetectorModule(Plugin owner, SchedulerAdapter schedulerAdapter) {
        this(owner, schedulerAdapter, DetectorConfig.defaults());
    }

    public RedstoneLagDetectorModule(Plugin owner, SchedulerAdapter schedulerAdapter, DetectorConfig config) {
        if (owner == null) {
            throw new IllegalArgumentException("owner cannot be null");
        }

        this.owner = owner;
        this.schedulerAdapter = schedulerAdapter;
        this.foliaServer = schedulerAdapter != null
                ? schedulerAdapter.isFolia()
                : PlatformDetector.detect() == PlatformDetector.Platform.FOLIA;
        this.hasNativeBukkitTps = hasBukkitMethod("getTPS");
        this.hasNativeBukkitMspt = hasBukkitMethod("getAverageTickTime");

        DetectorConfig baseConfig = config == null ? DetectorConfig.defaults() : config;
        FileConfiguration fileConfig = owner.getConfig();
        if (fileConfig != null) {
            this.settings = buildSettings(baseConfig);
            this.enabled = configAllowsDetection(fileConfig);
        } else {
            this.settings = buildSettings(baseConfig);
            this.enabled = false;
        }
    }

    public synchronized void start() {
        if (shutdown.get()) {
            return;
        }
        if (this.enabled && (maintenanceTask == null || maintenanceTask.isCancelled())) {
            startMaintenanceTask();
        }
    }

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

    private record TpsGateSample(long sampledAtNanos, boolean open) {
    }

    private record DetectorSettings(int chunkWarnScore,
                                    int chunkBlockScore,
                                    int worldBudgetScore,
                                    long chunkScoreHalfLifeNanos,
                                    double maxSustainedHeat,
                                    long clockWindowNanos,
                                    int clockTriggerCount,
                                    long baseFreezeNanos,
                                    int minEventsBeforeWeighing,
                                    int singleBlockRateThreshold,
                                    int areaAssistedRateThreshold,
                                    int blockWindowCapacity,
                                    int areaHotBlocks,
                                    double tpsGate,
                                    long maxFreezeNanos) {
    }

    private static boolean hasBukkitMethod(String name) {
        try {
            Bukkit.class.getMethod(name);
            return true;
        } catch (NoSuchMethodException | SecurityException ignored) {
            return false;
        }
    }

    private boolean configAllowsDetection(FileConfiguration cfg) {
        if (cfg == null || this.foliaServer) {
            return false;
        }
        String key = FeatureFlags.REDSTONE_LAG_DETECTOR;
        return cfg.isConfigurationSection(key)
                ? cfg.getBoolean(key + ".enabled", false)
                : cfg.getBoolean(key, false);
    }

    private static DetectorSettings buildSettings(DetectorConfig config) {
        int chunkWarnScore = Math.max(1, config.chunkWarnScore());
        int chunkBlockScore = Math.max(chunkWarnScore + 1, config.chunkBlockScore());
        int worldBudgetScore = Math.max(chunkBlockScore * 2, chunkBlockScore + 1_000);
        long chunkScoreHalfLifeNanos = millisToClampedNanos(config.halfLifeMillis(), 1_000L, 600_000L);
        double maxSustainedHeat = Math.max(MAX_SUSTAINED_HEAT, chunkBlockScore * 4.0D);

        long clockWindowNanos = millisToClampedNanos(config.windowMillis(), 250L, 5_000L);
        int clockTriggerCount = clamp(config.triggerCount(), 4, 32);
        long baseFreezeNanos = millisToClampedNanos(config.freezeMillis(), 1_000L, 120_000L);
        int minEventsBeforeWeighing = clamp(config.minEvents(), 3, 32);
        int areaHotBlocks = clamp(config.areaHotBlocks(), 4, 64);
        double configuredGate = config.tpsGate();
        double tpsGate = Double.isFinite(configuredGate)
                ? Math.max(0.0D, Math.min(20.0D, configuredGate)) : 0.0D;
        long maxFreezeNanos = millisToClampedNanos(config.maxFreezeMillis(), 1_000L, 60_000L);

        int singleBlockRateThreshold = Math.max(24, clockTriggerCount * 4);
        int areaAssistedRateThreshold = Math.max(10, clockTriggerCount * 2);
        int blockWindowCapacity = computeBlockWindowCapacity(
                singleBlockRateThreshold, clockTriggerCount, clockWindowNanos);

        return new DetectorSettings(
                chunkWarnScore,
                chunkBlockScore,
                worldBudgetScore,
                chunkScoreHalfLifeNanos,
                maxSustainedHeat,
                clockWindowNanos,
                clockTriggerCount,
                baseFreezeNanos,
                minEventsBeforeWeighing,
                singleBlockRateThreshold,
                areaAssistedRateThreshold,
                blockWindowCapacity,
                areaHotBlocks,
                tpsGate,
                maxFreezeNanos
        );
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        UUID worldId = event.getWorld().getUID();
        worlds.remove(worldId);
        exemptBlocks.remove(worldId);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        if (shutdown.get()) {
            return;
        }
        Block block = event.getBlock();
        UUID worldId = block.getWorld().getUID();
        long blockKey = RedstoneBlockKey.packBlock(block.getX(), block.getY(), block.getZ());
        exemptBlocks.computeIfPresent(worldId, (ignored, worldExempt) -> {
            synchronized (worldExempt) {
                worldExempt.remove(blockKey);
                return worldExempt.isEmpty() ? null : worldExempt;
            }
        });
        WorldState state = worlds.get(worldId);
        if (state != null) {
            synchronized (state) {
                state.blocks.remove(blockKey);
                state.activeFreezes.remove(blockKey);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onRedstone(BlockRedstoneEvent event) {
        if (!enabled || shutdown.get() || event.isAsynchronous()) {
            return;
        }
        try {
            handleRedstone(event);
        } catch (RuntimeException | LinkageError ex) {
            detectorErrors.increment();
            logDetectorError(ex);
        }
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        if (!enabled || shutdown.get()) {
            return;
        }
        try {
            handlePistonAction(event.getBlock(), true);
        } catch (RuntimeException | LinkageError ex) {
            detectorErrors.increment();
            logDetectorError(ex);
        }
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        if (!enabled || shutdown.get()) {
            return;
        }
        try {
            handlePistonAction(event.getBlock(), false);
        } catch (RuntimeException | LinkageError ex) {
            detectorErrors.increment();
            logDetectorError(ex);
        }
    }

    private void handleRedstone(BlockRedstoneEvent event) {
        final int oldCurrent = event.getOldCurrent();
        final int newCurrent = event.getNewCurrent();
        if (oldCurrent == newCurrent) {
            return;
        }

        final Block block = event.getBlock();
        final Material type = block.getType();
        final int machineWeight = RedstoneMaterials.machineWeight(type);
        final boolean suppressible = RedstoneMaterials.isSuppressible(type);
        if (machineWeight == 0 && !suppressible) {
            return;
        }

        processTrackedBlock(block, type, machineWeight, suppressible,
                newCurrent > oldCurrent, Math.abs(newCurrent - oldCurrent) >= 8,
                event, oldCurrent);
    }

    private void handlePistonAction(Block block, boolean extending) {
        final Material type = block.getType();
        final boolean suppressible = RedstoneMaterials.isSuppressible(type);
        if (!suppressible || (type != Material.PISTON && type != Material.STICKY_PISTON)) {
            return;
        }

        processTrackedBlock(block, type, RedstoneMaterials.machineWeight(type), true,
                extending, true, null, 0);
    }

    private void processTrackedBlock(Block block,
                                     Material type,
                                     int machineWeight,
                                     boolean suppressible,
                                     boolean activeEdge,
                                     boolean largeEvent,
                                     BlockRedstoneEvent redstoneEvent,
                                     int oldCurrent) {
        final World world = block.getWorld();
        if (isWorldExempt(world)) {
            return;
        }
        final UUID worldId = world.getUID();
        final long blockKey = RedstoneBlockKey.packBlock(block.getX(), block.getY(), block.getZ());
        final LongLruMap<Boolean> worldExemptBlocks = exemptBlocks.get(worldId);
        if (worldExemptBlocks != null) {
            boolean isExempt;
            synchronized (worldExemptBlocks) {
                isExempt = worldExemptBlocks.peek(blockKey) != null;
            }
            if (isExempt) {
                return;
            }
        }

        final DetectorSettings currentSettings = this.settings;
        final WorldState worldState = worlds.computeIfAbsent(worldId, ignored -> new WorldState());
        final long now = System.nanoTime();
        final boolean canSuppressSignal = suppressible && redstoneEvent != null;

        boolean shouldNotify = false;
        double notifyConfidence = 0.0D;
        double notifyBlockRate = 0.0D;
        int notifyRegionWeighted = 0;
        int notifyHotBlocks = 0;
        long notifyFreezeNanos = 0L;

        synchronized (worldState) {
            BlockHeat blockHeat = null;
            if (suppressible) {
                blockHeat = acquireBlockHeat(worldState, blockKey, world.getName(), currentSettings, now);
                if (canSuppressSignal && blockHeat.isFrozen(now)) {
                    blockHeat.lastSeenNanos = now;
                    if (applySuppression(redstoneEvent, oldCurrent)) {
                        blockHeat.ineffectiveStrikes = 0;
                        suppressedTransitions.increment();
                    } else {
                        ineffectiveSuppressions.increment();
                        blockHeat.ineffectiveStrikes++;
                        if (blockHeat.ineffectiveStrikes >= MAX_INEFFECTIVE_STRIKES) {
                            blockHeat.clearFreeze();
                            worldState.activeFreezes.remove(blockKey);
                            worldState.enqueueRecovery(blockKey);
                            blockHeat.nextEvaluationNanos = now + INEFFECTIVE_BACKOFF_NANOS;
                        }
                    }
                    return;
                }
                if (blockHeat.clearExpiredFreeze(now)) {
                    worldState.activeFreezes.remove(blockKey);
                    worldState.enqueueRecovery(blockKey);
                }
            }

            final int chunkX = block.getX() >> 4;
            final int chunkZ = block.getZ() >> 4;
            final long chunkKey = RedstoneBlockKey.packChunk(chunkX, chunkZ);
            final ChunkHeat chunkHeat = acquireChunkHeat(worldState, chunkKey, world.getName(), now);
            chunkHeat.record(now, machineWeight, currentSettings.chunkScoreHalfLifeNanos, currentSettings.maxSustainedHeat);
            worldState.worldHeat.record(now, machineWeight,
                    currentSettings.chunkScoreHalfLifeNanos, currentSettings.maxSustainedHeat * 4.0D);

            observedTransitions.increment();

            if (!suppressible) {
                return;
            }

            blockHeat.observe(now, activeEdge, largeEvent, currentSettings.clockWindowNanos);
            if (!canSuppressSignal) {
                double quickRate = blockHeat.sampleCount * (1_000_000_000.0D / currentSettings.clockWindowNanos);
                if (quickRate >= currentSettings.areaAssistedRateThreshold) {
                    chunkHeat.markHotBlock(now, blockKey);
                }
                return;
            }

            if (evaluateAndSuppressLocked(block, machineWeight, worldState, blockHeat, chunkHeat,
                    chunkX, chunkZ, blockKey, now, currentSettings, redstoneEvent, oldCurrent)) {
                shouldNotify = true;
                notifyConfidence = worldState.evalScratch.confidence;
                notifyBlockRate = worldState.evalScratch.blockRate;
                notifyRegionWeighted = worldState.evalScratch.regionWeightedEvents;
                notifyHotBlocks = worldState.evalScratch.regionHotBlocks;
                notifyFreezeNanos = worldState.evalScratch.freezeNanos;
            }
        }

        if (shouldNotify) {
            logSuppression(block, type, notifyConfidence, notifyBlockRate,
                    notifyRegionWeighted, notifyHotBlocks, notifyFreezeNanos);
            notifyNearbyPlayers(block, notifyFreezeNanos, now);
        }
    }

    private static boolean applySuppression(BlockRedstoneEvent redstoneEvent, int oldCurrent) {
        if (redstoneEvent != null) {
            redstoneEvent.setNewCurrent(oldCurrent);
            return redstoneEvent.getNewCurrent() == oldCurrent;
        }
        return false;
    }

    private boolean evaluateAndSuppressLocked(Block block,
                                              int machineWeight,
                                              WorldState worldState,
                                              BlockHeat blockHeat,
                                              ChunkHeat chunkHeat,
                                              int chunkX,
                                              int chunkZ,
                                              long blockKey,
                                              long now,
                                              DetectorSettings currentSettings,
                                              BlockRedstoneEvent redstoneEvent,
                                              int oldCurrent) {
        if (blockHeat.sampleCount < currentSettings.minEventsBeforeWeighing) {
            return false;
        }

        if (blockHeat.nextEvaluationNanos != Long.MIN_VALUE && now - blockHeat.nextEvaluationNanos < 0L) {
            return false;
        }
        blockHeat.nextEvaluationNanos = now + 50_000_000L;

        double quickRatePerSecond = blockHeat.sampleCount * (1_000_000_000.0D / currentSettings.clockWindowNanos);
        if (quickRatePerSecond >= currentSettings.areaAssistedRateThreshold) {
            chunkHeat.markHotBlock(now, blockKey);
        }

        final EvaluationScratch scratch = worldState.evalScratch;
        evaluate(block, worldState, blockHeat, chunkHeat, chunkX, chunkZ,
                now, machineWeight, currentSettings, scratch);
        final double confidence = scratch.confidence;
        if (confidence >= 100.0D) {
            if (!isTpsGateOpen(currentSettings.tpsGate)) {
                tpsGateSkips.increment();
                blockHeat.confidence = Math.min(99.0D, confidence);
                return false;
            }
            if (!applySuppression(redstoneEvent, oldCurrent)) {
                ineffectiveSuppressions.increment();
                blockHeat.nextEvaluationNanos = now + INEFFECTIVE_BACKOFF_NANOS;
                return false;
            }
            final long freeze = calculateFreezeNanos(blockHeat, currentSettings, scratch.areaAssisted);
            final long freezeUntil = now + freeze;
            blockHeat.freezeUntilNanos = freezeUntil;
            blockHeat.ineffectiveStrikes = 0;
            blockHeat.confirmationStrikes++;
            blockHeat.confidence = confidence;
            worldState.recordFreeze(blockKey, freezeUntil);
            scratch.freezeNanos = freeze;

            confirmedMachines.increment();
            if (scratch.areaAssisted) {
                areaAssistedSuppressions.increment();
            }
            suppressedTransitions.increment();
            return true;
        }

        blockHeat.confidence = Math.max(blockHeat.confidence * 0.97D, confidence);
        return false;
    }

    private ChunkHeat acquireChunkHeat(WorldState worldState, long chunkKey, String worldName, long now) {
        ChunkHeat existing = worldState.chunks.get(chunkKey);
        if (existing != null) {
            return existing;
        }
        if (worldState.chunks.size() >= MAX_TRACKED_CHUNKS_PER_WORLD) {
            warnChunkCapacityOnce(worldState, worldName, MAX_TRACKED_CHUNKS_PER_WORLD);
            evictColdestIdleChunk(worldState.chunks, now);
        }
        ChunkHeat created = new ChunkHeat();
        worldState.chunks.put(chunkKey, created);
        return created;
    }

    private static void evictColdestIdleChunk(LongLruMap<ChunkHeat> chunks, long now) {
        int slot = chunks.tailSlot();
        int checked = 0;
        while (slot != LongLruMap.EMPTY && checked < MAX_FROZEN_EVICTION_SKIP) {
            ChunkHeat candidate = chunks.valueAtSlot(slot);
            if (candidate == null || candidate.hotBlockCount(now) == 0) {
                chunks.removeSlot(slot);
                return;
            }
            slot = chunks.prevSlot(slot);
            checked++;
        }
        int tail = chunks.tailSlot();
        if (tail != LongLruMap.EMPTY) {
            chunks.removeSlot(tail);
        }
    }

    private BlockHeat acquireBlockHeat(WorldState worldState,
                                       long blockKey,
                                       String worldName,
                                       DetectorSettings currentSettings,
                                       long now) {
        BlockHeat existing = worldState.blocks.get(blockKey);
        if (existing != null) {
            return existing;
        }
        if (worldState.blocks.size() >= MAX_TRACKED_BLOCKS_PER_WORLD) {
            warnBlockCapacityOnce(worldState, worldName, MAX_TRACKED_BLOCKS_PER_WORLD);
            evictColdestNonFrozenBlock(worldState.blocks, now);
        }
        BlockHeat created = new BlockHeat(currentSettings.blockWindowCapacity);
        worldState.blocks.put(blockKey, created);
        return created;
    }

    private static void evictColdestNonFrozenBlock(LongLruMap<BlockHeat> blocks, long now) {
        int slot = blocks.tailSlot();
        int checked = 0;
        while (slot != LongLruMap.EMPTY && checked < MAX_FROZEN_EVICTION_SKIP) {
            BlockHeat candidate = blocks.valueAtSlot(slot);
            if (candidate == null || !candidate.isFrozen(now)) {
                blocks.removeSlot(slot);
                return;
            }
            slot = blocks.prevSlot(slot);
            checked++;
        }
        int tail = blocks.tailSlot();
        if (tail != LongLruMap.EMPTY) {
            blocks.removeSlot(tail);
        }
    }

    private void warnBlockCapacityOnce(WorldState state, String worldName, int limit) {
        if (!state.blockCapacityWarningLogged) {
            state.blockCapacityWarningLogged = true;
            owner.getLogger().warning("[NoLag][Redstone] Tracked blocks cache reached capacity ("
                    + limit + ") in world '" + worldName + "'; evicting coldest entries via LRU.");
        }
    }

    private void warnChunkCapacityOnce(WorldState state, String worldName, int limit) {
        if (!state.chunkCapacityWarningLogged) {
            state.chunkCapacityWarningLogged = true;
            owner.getLogger().warning("[NoLag][Redstone] Tracked chunks cache reached capacity ("
                    + limit + ") in world '" + worldName + "'; evicting coldest entries via LRU.");
        }
    }

    private void evaluate(Block block,
                          WorldState worldState,
                          BlockHeat blockHeat,
                          ChunkHeat chunkHeat,
                          int chunkX,
                          int chunkZ,
                          long now,
                          int machineWeight,
                          DetectorSettings currentSettings,
                          EvaluationScratch out) {
        blockHeat.window.updateStats(now, currentSettings.clockWindowNanos);
        final int sampleCount = blockHeat.window.size;
        if (sampleCount < currentSettings.minEventsBeforeWeighing) {
            out.reset();
            return;
        }

        if (blockHeat.nextProbeNanos == Long.MIN_VALUE || now - blockHeat.nextProbeNanos >= 0L) {
            if (chunkHeat.nextProbeNanos == Long.MIN_VALUE || now - chunkHeat.nextProbeNanos >= 0L) {
                chunkHeat.nextProbeNanos = now + 10_000_000L;
                blockHeat.localMachineWeight = inspectLocalMachine(block);
                blockHeat.nextProbeNanos = now + PROBE_INTERVAL_NANOS;
            }
        }

        final int localWeight = blockHeat.localMachineWeight;
        chunkHeat.advance(now, currentSettings.chunkScoreHalfLifeNanos, currentSettings.maxSustainedHeat);

        int regionWeightedEvents = 0;
        int regionTotalEvents = 0;
        int regionHotBlocks = 0;
        double regionSustainedHeat = 0.0D;

        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                ChunkHeat regionChunk = (dx == 0 && dz == 0)
                        ? chunkHeat
                        : worldState.chunks.peek(RedstoneBlockKey.packChunk(chunkX + dx, chunkZ + dz));
                if (regionChunk == null) {
                    continue;
                }
                if (regionChunk != chunkHeat) {
                    regionChunk.advance(now, currentSettings.chunkScoreHalfLifeNanos, currentSettings.maxSustainedHeat);
                }
                regionWeightedEvents = ChunkHeat.saturatingAdd(regionWeightedEvents, regionChunk.weightedEvents);
                regionTotalEvents = ChunkHeat.saturatingAdd(regionTotalEvents, regionChunk.totalEvents);
                regionHotBlocks = ChunkHeat.saturatingAdd(regionHotBlocks, regionChunk.hotBlockCount(now));
                regionSustainedHeat += regionChunk.heatScore;
            }
        }

        worldState.worldHeat.advance(now, currentSettings.chunkScoreHalfLifeNanos,
                currentSettings.maxSustainedHeat * 4.0D);
        final int worldWeightedEvents = worldState.worldHeat.weightedEvents;

        final double ratePerSecond = sampleCount * (1_000_000_000.0D / currentSettings.clockWindowNanos);
        final boolean areaAssisted = regionWeightedEvents >= currentSettings.chunkBlockScore
                && regionHotBlocks >= currentSettings.areaHotBlocks
                && ratePerSecond >= currentSettings.areaAssistedRateThreshold;
        final boolean worldPressure = worldWeightedEvents >= currentSettings.worldBudgetScore;

        double score = 0.0D;

        if (ratePerSecond >= currentSettings.singleBlockRateThreshold) {
            score += 28.0D;
        } else if (ratePerSecond >= currentSettings.areaAssistedRateThreshold) {
            score += 16.0D;
        }

        if (blockHeat.window.rapidIntervals >= Math.max(6, currentSettings.clockTriggerCount)) {
            score += 16.0D;
        } else if (blockHeat.window.rapidIntervals >= Math.max(3, currentSettings.clockTriggerCount / 2)) {
            score += 10.0D;
        }

        if (blockHeat.window.binaryAlternations >= Math.max(8, currentSettings.clockTriggerCount)) {
            score += 16.0D;
        } else if (blockHeat.window.binaryAlternations >= Math.max(4, (currentSettings.clockTriggerCount + 1) / 2)) {
            score += 10.0D;
        }

        if (blockHeat.window.largeEvents >= Math.max(3, currentSettings.clockTriggerCount / 3)) {
            score += 6.0D;
        }

        if (localWeight >= 12) {
            score += 16.0D;
        } else if (localWeight >= 8) {
            score += 14.0D;
        } else if (localWeight >= 4) {
            score += 6.0D;
        }

        if (machineWeight >= 4) {
            score += 4.0D;
        }

        if (regionWeightedEvents >= currentSettings.chunkBlockScore) {
            score += 20.0D;
        } else if (regionWeightedEvents >= Math.max(currentSettings.chunkWarnScore * 3,
                (currentSettings.chunkBlockScore * 3) / 4)) {
            score += 14.0D;
        } else if (regionWeightedEvents >= currentSettings.chunkWarnScore) {
            score += 6.0D;
        }

        if (areaAssisted) {
            score += 20.0D;
        }
        if (worldPressure) {
            score += 16.0D;
        }
        if (regionSustainedHeat >= currentSettings.chunkBlockScore * 3.0D) {
            score += 8.0D;
        } else if (regionSustainedHeat >= currentSettings.chunkWarnScore * 4.0D) {
            score += 4.0D;
        }
        if (regionTotalEvents >= 40) {
            score += 4.0D;
        }

        final boolean hasClockShape = isClockShape(
                ratePerSecond,
                blockHeat.window.binaryAlternations,
                blockHeat.window.rapidIntervals,
                currentSettings.singleBlockRateThreshold,
                currentSettings.areaAssistedRateThreshold,
                currentSettings.clockTriggerCount,
                areaAssisted || worldPressure
        );

        double finalConfidence = (!hasClockShape || localWeight < 4)
                ? Math.min(score, 94.0D)
                : Math.min(score, 100.0D);
        out.confidence = finalConfidence;
        out.areaAssisted = areaAssisted;
        out.blockRate = ratePerSecond;
        out.regionWeightedEvents = regionWeightedEvents;
        out.regionHotBlocks = regionHotBlocks;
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

    private static long calculateFreezeNanos(BlockHeat state, DetectorSettings currentSettings, boolean areaAssisted) {
        final int strike = Math.min(MAX_FREEZE_STRIKES, Math.max(0, state.confirmationStrikes));
        long duration = currentSettings.baseFreezeNanos * (1L << strike);
        if (areaAssisted) {
            duration += currentSettings.baseFreezeNanos / 2L;
        }
        return Math.min(currentSettings.maxFreezeNanos, duration);
    }

    private boolean isTpsGateOpen(double gate) {
        if (gate <= 0.0D) {
            return true;
        }
        final long now = System.nanoTime();
        TpsGateSample cached = cachedTpsGate;
        if (cached != null && now - cached.sampledAtNanos() < 500_000_000L) {
            return cached.open();
        }
        boolean open;
        TPSMonitor monitor = owner instanceof NoLag noLag ? noLag.getTPSMonitor() : null;
        if (monitor != null && monitor.isRunning()) {
            double tps = monitor.getTPS();
            double mspt = monitor.getMSPT();
            boolean msptPressure = Double.isFinite(mspt) && mspt > 0.0D
                    && (1_000.0D / Math.max(50.0D, mspt)) <= gate;
            if (Double.isFinite(tps)) {
                open = tps <= gate || msptPressure;
            } else if (Double.isFinite(mspt) && mspt > 0.0D) {
                open = msptPressure;
            } else {
                open = true;
            }
            cachedTpsGate = new TpsGateSample(now, open);
            return open;
        }
        if (hasNativeBukkitMspt) {
            double mspt = Bukkit.getAverageTickTime();
            if (Double.isFinite(mspt) && mspt > 0.0D) {
                open = (1_000.0D / Math.max(50.0D, mspt)) <= gate;
                if (!open && hasNativeBukkitTps) {
                    double[] tps = Bukkit.getTPS();
                    if (tps != null && tps.length > 0 && Double.isFinite(tps[0])) {
                        open = tps[0] <= gate;
                    }
                }
                cachedTpsGate = new TpsGateSample(now, open);
                return open;
            }
        }
        if (hasNativeBukkitTps) {
            double[] tps = Bukkit.getTPS();
            open = tps == null || tps.length == 0 || !Double.isFinite(tps[0]) || tps[0] <= gate;
        } else {
            open = true;
        }
        cachedTpsGate = new TpsGateSample(now, open);
        return open;
    }

    private int inspectLocalMachine(Block block) {
        int total = 0;
        int machineryCount = 0;
        final World world = block.getWorld();
        final int originX = block.getX();
        final int originY = block.getY();
        final int originZ = block.getZ();

        for (int[] offset : CARDINAL_OFFSETS) {
            final int weight = RedstoneMaterials.machineWeight(LoadedBlockAccess.type(world,
                    originX + offset[0], originY + offset[1], originZ + offset[2]));
            total += weight;
            if (weight >= 2) {
                machineryCount++;
            }
        }

        if (total == 0) {
            return 0;
        }

        for (int i = 0; i < DIAGONAL_OFFSETS.length; i += 3) {
            final int dx = DIAGONAL_OFFSETS[i];
            final int dy = DIAGONAL_OFFSETS[i + 1];
            final int dz = DIAGONAL_OFFSETS[i + 2];

            final int weight = RedstoneMaterials.machineWeight(LoadedBlockAccess.type(world,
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

        if (foliaServer || PlatformDetector.isFolia(schedulerAdapter)) {
            maintenanceTask = null;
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
            pruneExpiredNotifyCooldowns(now);
            for (Map.Entry<UUID, WorldState> entry : worlds.entrySet()) {
                UUID worldId = entry.getKey();
                WorldState state = entry.getValue();
                boolean empty;
                synchronized (state) {
                    state.collectExpiredFreezes(now);
                    state.pruneLimited(now);
                    empty = state.isEmpty();
                }
                flushRecoveryForWorld(worldId, state, RECOVERY_BATCH_PER_WORLD);
                if (empty) {
                    synchronized (state) {
                        if (state.isEmpty()) {
                            worlds.remove(worldId, state);
                        }
                    }
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            detectorErrors.increment();
            logDetectorError(ex);
        }
    }

    public synchronized void shutdown() {
        if (!shutdown.compareAndSet(false, true)) {
            return;
        }
        enabled = false;
        HandlerList.unregisterAll(this);

        final SchedulerAdapter.TaskHandle task = maintenanceTask;
        maintenanceTask = null;
        if (task != null && !task.isCancelled()) {
            try {
                task.cancel();
            } catch (RuntimeException ignored) {
            }
        }

        cancelRecoveryDrainTask();

        int remaining = recoverAllTrackedWorldsBounded(SHUTDOWN_RECOVERY_MAX_BLOCKS, SHUTDOWN_RECOVERY_BUDGET_NANOS);
        if (remaining > 0) {
            owner.getLogger().warning("[NoLag][Redstone] Shutdown recovery budget reached with "
                    + remaining + " frozen block(s) deferred.");
        }
        worlds.clear();
        exemptWorlds.clear();
        exemptWorldNames.clear();
        exemptBlocks.clear();
        playerNotifyCooldowns.clear();
    }

    public boolean isSuspicious(Block block) {
        if (block == null) return false;
        final WorldState state = worlds.get(block.getWorld().getUID());
        if (state == null) return false;

        final long chunkKey = RedstoneBlockKey.packChunk(block.getX() >> 4, block.getZ() >> 4);
        synchronized (state) {
            final ChunkHeat heat = state.chunks.peek(chunkKey);
            if (heat == null) return false;
            return heat.peekWeightedEvents(System.nanoTime()) >= this.settings.chunkWarnScore;
        }
    }

    public boolean isActiveClock(Block block) {
        if (block == null) return false;
        final WorldState state = worlds.get(block.getWorld().getUID());
        if (state == null) return false;

        final long blockKey = RedstoneBlockKey.packBlock(block.getX(), block.getY(), block.getZ());
        synchronized (state) {
            final BlockHeat heat = state.blocks.peek(blockKey);
            return heat != null && heat.isFrozen(System.nanoTime());
        }
    }

    public double getConfidence(Block block) {
        if (block == null) return 0.0D;
        final WorldState state = worlds.get(block.getWorld().getUID());
        if (state == null) return 0.0D;
        final long blockKey = RedstoneBlockKey.packBlock(block.getX(), block.getY(), block.getZ());
        synchronized (state) {
            final BlockHeat heat = state.blocks.peek(blockKey);
            return heat == null ? 0.0D : heat.confidence;
        }
    }

    public void clearArea(Block block) {
        if (block == null) return;
        final World world = block.getWorld();
        final WorldState state = worlds.get(world.getUID());
        if (state == null) return;

        final long chunkKey = RedstoneBlockKey.packChunk(block.getX() >> 4, block.getZ() >> 4);
        synchronized (state) {
            state.chunks.remove(chunkKey);
            state.blocks.removeMatchingKeys(packed -> RedstoneBlockKey.chunkFromBlockKey(packed) == chunkKey);
            state.activeFreezes.removeMatchingKeys(packed -> {
                if (RedstoneBlockKey.chunkFromBlockKey(packed) == chunkKey) {
                    state.enqueueRecovery(packed);
                    return true;
                }
                return false;
            });
        }
        flushRecoveryForWorld(world.getUID(), state, RECOVERY_BATCH_PER_WORLD);
    }

    public void unfreeze(Block block) {
        if (block == null) return;
        final World world = block.getWorld();
        final WorldState state = worlds.get(world.getUID());
        if (state != null) {
            final long blockKey = RedstoneBlockKey.packBlock(block.getX(), block.getY(), block.getZ());
            synchronized (state) {
                final BlockHeat heat = state.blocks.peek(blockKey);
                if (heat != null) {
                    heat.clearFreeze();
                }
                state.activeFreezes.remove(blockKey);
            }
        }
        if (Bukkit.isPrimaryThread()) {
            triggerBlockPhysics(world, block.getX(), block.getY(), block.getZ());
        } else if (schedulerAdapter != null && !foliaServer) {
            schedulerAdapter.runGlobal(() -> triggerBlockPhysics(world, block.getX(), block.getY(), block.getZ()));
        }
    }

    private boolean isWorldExempt(World world) {
        UUID worldId = world.getUID();
        if (exemptWorlds.contains(worldId)) {
            return true;
        }
        if (!exemptWorldNames.isEmpty()
                && exemptWorldNames.contains(world.getName().toLowerCase(Locale.ROOT))) {
            exemptWorlds.add(worldId);
            return true;
        }
        return false;
    }

    public void exemptWorld(String worldName) {
        if (worldName == null || worldName.isEmpty()) {
            return;
        }
        exemptWorldNames.add(worldName.toLowerCase(Locale.ROOT));
        World world = Bukkit.getWorld(worldName);
        if (world != null) {
            exemptWorlds.add(world.getUID());
        }
    }

    public void exemptWorld(UUID worldId) {
        if (worldId != null) {
            exemptWorlds.add(worldId);
            World world = Bukkit.getWorld(worldId);
            if (world != null) {
                exemptWorldNames.add(world.getName().toLowerCase(Locale.ROOT));
            }
        }
    }

    public void unexemptWorld(String worldName) {
        if (worldName == null || worldName.isEmpty()) {
            return;
        }
        exemptWorldNames.remove(worldName.toLowerCase(Locale.ROOT));
        World world = Bukkit.getWorld(worldName);
        if (world != null) {
            exemptWorlds.remove(world.getUID());
        }
    }

    public void unexemptWorld(UUID worldId) {
        if (worldId != null) {
            exemptWorlds.remove(worldId);
            World world = Bukkit.getWorld(worldId);
            if (world != null) {
                exemptWorldNames.remove(world.getName().toLowerCase(Locale.ROOT));
            }
        }
    }

    public Set<UUID> getExemptWorlds() {
        return Set.copyOf(exemptWorlds);
    }

    public int trimCaches() {
        if (!enabled || shutdown.get()) {
            return 0;
        }
        final long now = System.nanoTime();
        int removed = 0;
        for (Map.Entry<UUID, WorldState> entry : worlds.entrySet()) {
            final UUID worldId = entry.getKey();
            final WorldState state = entry.getValue();
            final boolean empty;
            synchronized (state) {
                final int before = state.totalEntries();
                state.pruneLimited(now);
                removed += Math.max(0, before - state.totalEntries());
                empty = state.isEmpty();
            }
            if (empty) {
                synchronized (state) {
                    if (state.isEmpty()) {
                        worlds.remove(worldId, state);
                    }
                }
            }
        }
        return removed;
    }

    public void exemptBlock(Block block) {
        if (block != null) {
            UUID worldId = block.getWorld().getUID();
            long blockKey = RedstoneBlockKey.packBlock(block.getX(), block.getY(), block.getZ());
            exemptBlocks.compute(worldId, (ignored, worldExempt) -> {
                LongLruMap<Boolean> target = worldExempt != null
                        ? worldExempt
                        : new LongLruMap<>(MAX_EXEMPT_BLOCKS_PER_WORLD);
                synchronized (target) {
                    target.put(blockKey, Boolean.TRUE);
                }
                return target;
            });
        }
    }

    public void unexemptBlock(Block block) {
        if (block != null) {
            UUID worldId = block.getWorld().getUID();
            long blockKey = RedstoneBlockKey.packBlock(block.getX(), block.getY(), block.getZ());
            exemptBlocks.computeIfPresent(worldId, (ignored, worldExempt) -> {
                synchronized (worldExempt) {
                    worldExempt.remove(blockKey);
                    return worldExempt.isEmpty() ? null : worldExempt;
                }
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

    public long getRecoveredBlocks() {
        return recoveredBlocks.sum();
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

    public long getTpsGateSkips() {
        return tpsGateSkips.sum();
    }

    public int getChunkBlockScore() {
        return this.settings.chunkBlockScore;
    }

    public int getAreaHotBlockThreshold() {
        return this.settings.areaHotBlocks;
    }

    public double getTpsGate() {
        return this.settings.tpsGate;
    }

    public long getBaseFreezeMillis() {
        return this.settings.baseFreezeNanos / 1_000_000L;
    }

    public long getMaxFreezeMillis() {
        return this.settings.maxFreezeNanos / 1_000_000L;
    }

    public int getTrackedWorldCount() {
        return worlds.size();
    }

    public int getTrackedBlockCount() {
        int total = 0;
        for (WorldState state : worlds.values()) {
            synchronized (state) {
                total += state.blocks.size();
            }
        }
        return total;
    }

    public int getTrackedChunkCount() {
        int total = 0;
        for (WorldState state : worlds.values()) {
            synchronized (state) {
                total += state.chunks.size();
            }
        }
        return total;
    }

    private void logDetectorError(Throwable ex) {
        final long now = System.nanoTime();
        final long previous = lastErrorLogNanos.get();
        if (previous != Long.MIN_VALUE && now - previous < LOG_COOLDOWN_NANOS) {
            return;
        }
        if (!lastErrorLogNanos.compareAndSet(previous, now)) {
            return;
        }
        final String message = "[NoLag][Redstone] detector failed open: "
                + ex.getClass().getSimpleName() + ": " + ex.getMessage();
        if (stackTraceLogged.compareAndSet(false, true)) {
            owner.getLogger().log(java.util.logging.Level.WARNING, message, ex);
            return;
        }
        owner.getLogger().warning(message);
    }

    static boolean isRedstoneSuppressible(Material material) {
        return RedstoneMaterials.isSuppressible(material);
    }

    private void logSuppression(Block block,
                                Material type,
                                double confidence,
                                double blockRate,
                                int regionWeightedEvents,
                                int hotBlocks,
                                long freezeNanos) {
        final long now = System.nanoTime();
        final long previous = lastSuppressionLogNanos.get();
        if (previous != Long.MIN_VALUE && now - previous < LOG_COOLDOWN_NANOS) {
            return;
        }
        if (!lastSuppressionLogNanos.compareAndSet(previous, now)) {
            return;
        }

        final String kind;
        if (type == Material.REDSTONE_WIRE) {
            kind = "wire";
        } else if (type == Material.PISTON || type == Material.STICKY_PISTON) {
            kind = "piston";
        } else {
            kind = type.name().toLowerCase(Locale.ROOT);
        }

        owner.getLogger().warning(
                "[NoLag][Redstone] suppressed high-confidence machine (" + kind + ") at "
                        + block.getWorld().getName() + ':'
                        + block.getX() + ':' + block.getY() + ':' + block.getZ()
                        + " confidence=" + Math.round(confidence)
                        + " blockRate=" + String.format(Locale.ROOT, "%.1f", blockRate)
                        + "/s regionWeighted=" + regionWeightedEvents
                        + " hotBlocks=" + hotBlocks
                        + " freeze=" + (freezeNanos / 1_000_000L) + "ms");
    }

    private void notifyNearbyPlayers(Block block, long freezeNanos, long now) {
        if (foliaServer || Bukkit.getServer() == null) {
            return;
        }
        final World world = block.getWorld();
        if (world == null) {
            return;
        }
        final Location center = block.getLocation();
        final long seconds = Math.max(1L, Math.round(freezeNanos / 1_000_000_000.0D));
        final String prefix = owner instanceof NoLag nl && nl.getMessageSettings() != null
                ? nl.getMessageSettings().prefix()
                : Chat.DEFAULT_PREFIX;
        Component notice = null;
        for (Player player : world.getPlayers()) {
            if (!player.isOnline()) {
                continue;
            }
            if (player.getLocation().distanceSquared(center) > PLAYER_NOTIFY_RADIUS_SQUARED) {
                continue;
            }
            UUID playerId = player.getUniqueId();
            Long lastSent = playerNotifyCooldowns.get(playerId);
            if (lastSent != null && now - lastSent < PLAYER_NOTIFY_COOLDOWN_NANOS) {
                continue;
            }
            if (playerNotifyCooldowns.size() >= MAX_NOTIFY_COOLDOWN_ENTRIES) {
                pruneExpiredNotifyCooldowns(now);
                if (playerNotifyCooldowns.size() >= MAX_NOTIFY_COOLDOWN_ENTRIES) {
                    continue;
                }
            }
            if (notice == null) {
                notice = AdventureText.prefixed(prefix,
                        "&eRapid redstone circuit at &f"
                                + block.getX() + ", " + block.getY() + ", " + block.getZ()
                                + " &7was paused for &e" + seconds + "s &7to protect server TPS.");
            }
            playerNotifyCooldowns.put(playerId, now);
            player.sendMessage(notice);
        }
    }

    private void pruneExpiredNotifyCooldowns(long now) {
        if (playerNotifyCooldowns.isEmpty()) {
            return;
        }
        playerNotifyCooldowns.entrySet().removeIf(entry ->
                entry.getValue() == null || now - entry.getValue() >= PLAYER_NOTIFY_COOLDOWN_NANOS);
    }

    private int recoverAllTrackedWorldsBounded(int maxTotalBlocks, long budgetNanos) {
        if (Bukkit.getServer() == null) {
            return 0;
        }
        final long startNanos = System.nanoTime();
        int remainingBudget = Math.max(0, maxTotalBlocks);
        int deferredTotal = 0;
        for (Map.Entry<UUID, WorldState> entry : worlds.entrySet()) {
            WorldState state = entry.getValue();
            synchronized (state) {
                state.collectAllActiveFreezes();
            }
            long elapsed = System.nanoTime() - startNanos;
            if (remainingBudget <= 0 || elapsed >= budgetNanos) {
                deferredTotal += state.recoveryQueue.size();
                continue;
            }
            long remainingTime = budgetNanos - elapsed;
            int processed = flushRecoveryForWorld(entry.getKey(), state, remainingBudget, remainingTime);
            remainingBudget = Math.max(0, remainingBudget - processed);
            deferredTotal += state.recoveryQueue.size();
        }
        return deferredTotal;
    }

    private void scheduleBoundedRecoveryDrain() {
        boolean hasPending = false;
        for (Map.Entry<UUID, WorldState> entry : worlds.entrySet()) {
            WorldState state = entry.getValue();
            synchronized (state) {
                state.collectAllActiveFreezes();
                state.blocks.clear();
                state.chunks.clear();
                if (state.recoveryQueue.size() > 0) {
                    hasPending = true;
                } else {
                    worlds.remove(entry.getKey(), state);
                }
            }
        }
        if (!hasPending || Bukkit.getServer() == null) {
            cancelRecoveryDrainTask();
            return;
        }
        if (recoveryDrainTask != null && !recoveryDrainTask.isCancelled()) {
            return;
        }
        if (schedulerAdapter != null) {
            SchedulerAdapter.TaskHandle handle = schedulerAdapter.runGlobalTimer(this::drainRecoverySlice, 1L, 1L);
            recoveryDrainTask = handle == null || handle.isCancelled() ? null : handle;
            if (recoveryDrainTask == null) {
                owner.getLogger().warning("[NoLag][Redstone] Recovery drain task could not be scheduled; "
                        + "running bounded immediate recovery.");
                recoverAllTrackedWorldsBounded(SHUTDOWN_RECOVERY_MAX_BLOCKS, SHUTDOWN_RECOVERY_BUDGET_NANOS);
                worlds.clear();
            }
            return;
        }
        if (foliaServer || PlatformDetector.isFolia(schedulerAdapter)) {
            return;
        }
        try {
            recoveryDrainTask = new BukkitTaskHandleAdapter(
                    Bukkit.getScheduler().runTaskTimer(owner, this::drainRecoverySlice, 1L, 1L));
        } catch (RuntimeException failure) {
            recoveryDrainTask = null;
            recoverAllTrackedWorldsBounded(SHUTDOWN_RECOVERY_MAX_BLOCKS, SHUTDOWN_RECOVERY_BUDGET_NANOS);
            worlds.clear();
        }
    }

    private void drainRecoverySlice() {
        if (shutdown.get()) {
            cancelRecoveryDrainTask();
            return;
        }
        final long startNanos = System.nanoTime();
        boolean anyPending = false;
        for (Map.Entry<UUID, WorldState> entry : worlds.entrySet()) {
            UUID worldId = entry.getKey();
            WorldState state = entry.getValue();
            long elapsed = System.nanoTime() - startNanos;
            if (elapsed < RECOVERY_TIME_BUDGET_NANOS) {
                flushRecoveryForWorld(worldId, state, RECOVERY_BATCH_PER_WORLD,
                        RECOVERY_TIME_BUDGET_NANOS - elapsed);
            }
            synchronized (state) {
                if (state.isEmpty()) {
                    worlds.remove(worldId, state);
                } else if (state.recoveryQueue.size() > 0) {
                    anyPending = true;
                }
            }
        }
        if (!anyPending) {
            cancelRecoveryDrainTask();
        }
    }

    private void cancelRecoveryDrainTask() {
        final SchedulerAdapter.TaskHandle task = recoveryDrainTask;
        recoveryDrainTask = null;
        if (task != null && !task.isCancelled()) {
            try {
                task.cancel();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private int flushRecoveryForWorld(UUID worldId, WorldState state, int maxBlocks) {
        return flushRecoveryForWorld(worldId, state, maxBlocks, RECOVERY_TIME_BUDGET_NANOS);
    }

    private int flushRecoveryForWorld(UUID worldId, WorldState state, int maxBlocks, long budgetNanos) {
        if (state == null || state.recoveryQueue.size() == 0 || maxBlocks <= 0 || Bukkit.getServer() == null) {
            return 0;
        }
        World world = Bukkit.getWorld(worldId);
        if (world == null) {
            state.recoveryQueue.clear();
            return 0;
        }
        long[] batch = state.recoveryQueue.drain(maxBlocks);
        if (batch.length == 0) {
            return 0;
        }
        final int minY = world.getMinHeight();
        final int maxY = world.getMaxHeight();
        if (Bukkit.isPrimaryThread()) {
            return processRecoveryBatch(world, state, batch, minY, maxY, maxBlocks, budgetNanos);
        }
        if (schedulerAdapter != null && !foliaServer) {
            schedulerAdapter.runGlobal(() ->
                    processRecoveryBatch(world, state, batch, minY, maxY, maxBlocks, budgetNanos));
        } else {
            requeueRecoveryBatch(state, batch, 0);
        }
        return batch.length;
    }

    private int processRecoveryBatch(World world, WorldState state, long[] batch,
                                     int minY, int maxY, int maxBlocks, long budgetNanos) {
        final long startNanos = System.nanoTime();
        int processed = 0;
        for (int i = 0; i < batch.length; i++) {
            if (i > 0 && !shouldContinueRecoverySlice(processed, maxBlocks,
                    System.nanoTime() - startNanos, budgetNanos)) {
                requeueRecoveryBatch(state, batch, i);
                break;
            }
            long packed = batch[i];
            int y = RedstoneBlockKey.blockY(packed);
            if (y < minY || y >= maxY) {
                continue;
            }
            triggerBlockPhysics(world, RedstoneBlockKey.blockX(packed), y, RedstoneBlockKey.blockZ(packed));
            processed++;
        }
        return processed;
    }

    private static void requeueRecoveryBatch(WorldState state, long[] batch, int startIndex) {
        for (int i = startIndex; i < batch.length; i++) {
            state.recoveryQueue.add(batch[i]);
        }
    }

    static boolean shouldContinueRecoverySlice(int processed, int maxBlocks, long elapsedNanos, long budgetNanos) {
        return processed < maxBlocks && elapsedNanos < budgetNanos;
    }

    private void triggerBlockPhysics(World world, int x, int y, int z) {
        if (world == null || !world.isChunkLoaded(x >> 4, z >> 4)) {
            return;
        }
        try {
            Block block = world.getBlockAt(x, y, z);
            if (block.getType() != Material.AIR) {
                block.getState().update(true, true);
                recoveredBlocks.increment();
            }
        } catch (RuntimeException ignored) {
        }
    }

    static int computeBlockWindowCapacity(int singleBlockRateThreshold, int clockTriggerCount, long clockWindowNanos) {
        int scaled = (int) Math.ceil(singleBlockRateThreshold * (clockWindowNanos / 1_000_000_000.0D)) + 8;
        int floorCapacity = Math.max(32, clockTriggerCount * 8);
        return Math.min(MAX_BLOCK_SAMPLES, Math.max(floorCapacity, scaled));
    }

    private static int clamp(int value, int min, int max) {
        return value < min ? min : (value > max ? max : value);
    }

    private static long millisToClampedNanos(long millis, long minMillis, long maxMillis) {
        long boundedMillis = Math.max(minMillis, Math.min(maxMillis, millis));
        return boundedMillis * 1_000_000L;
    }

    private static int[] buildDiagonalOffsets() {
        final int[] offsets = new int[20 * 3];
        int cursor = 0;
        for (int x = -1; x <= 1; x++) {
            for (int y = -1; y <= 1; y++) {
                for (int z = -1; z <= 1; z++) {
                    if ((x == 0 && y == 0) || (x == 0 && z == 0) || (y == 0 && z == 0)) {
                        continue;
                    }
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
        if (owner.getConfig() != null) {
            final int previousCapacity = this.settings.blockWindowCapacity;
            this.settings = buildSettings(DetectorConfig.defaults());
            final int nextCapacity = this.settings.blockWindowCapacity;
            if (previousCapacity != nextCapacity) {
                final long now = System.nanoTime();
                for (WorldState state : worlds.values()) {
                    synchronized (state) {
                        state.adjustBlockWindowCapacity(nextCapacity, now);
                    }
                }
                owner.getLogger().info("[NoLag][Redstone] Block window capacity changed from "
                        + previousCapacity + " to " + nextCapacity
                        + "; active freezes preserved.");
            }
            this.enabled = configAllowsDetection(owner.getConfig());
        }
        if (!enabled) {
            if (foliaServer) {
                owner.getLogger().info("[NoLag][Redstone] Disabled on Folia because cross-region redstone "
                        + "tracking requires global thread ownership.");
            } else {
                owner.getLogger().info("[NoLag][Redstone] Detection is off; set "
                        + CONFIG_ROOT + "enabled to true to enable it.");
            }
            scheduleBoundedRecoveryDrain();
            if (maintenanceTask != null) {
                maintenanceTask.cancel();
                maintenanceTask = null;
            }
        } else {
            cancelRecoveryDrainTask();
            final long now = System.nanoTime();
            for (WorldState state : worlds.values()) {
                synchronized (state) {
                    state.pruneLimited(now);
                }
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
            cancelRecoveryDrainTask();
            startMaintenanceTask();
        } else if (!this.enabled) {
            if (maintenanceTask != null) {
                maintenanceTask.cancel();
                maintenanceTask = null;
            }
            scheduleBoundedRecoveryDrain();
        }
    }

    @FunctionalInterface
    private interface LongPredicate {
        boolean test(long value);
    }

    static final class EvaluationScratch {
        double confidence;
        boolean areaAssisted;
        double blockRate;
        int regionWeightedEvents;
        int regionHotBlocks;
        long freezeNanos;

        void reset() {
            confidence = 0.0D;
            areaAssisted = false;
            blockRate = 0.0D;
            regionWeightedEvents = 0;
            regionHotBlocks = 0;
            freezeNanos = 0L;
        }
    }

    static final class WorldState {
        final LongLruMap<BlockHeat> blocks = new LongLruMap<>(MAX_TRACKED_BLOCKS_PER_WORLD);
        final LongLruMap<ChunkHeat> chunks = new LongLruMap<>(MAX_TRACKED_CHUNKS_PER_WORLD);
        final LongLongLruMap activeFreezes = new LongLongLruMap(MAX_ACTIVE_FREEZES_PER_WORLD);
        final RecoveryRing recoveryQueue = new RecoveryRing(RECOVERY_RING_CAPACITY);
        final ChunkHeat worldHeat = new ChunkHeat();
        final EvaluationScratch evalScratch = new EvaluationScratch();
        boolean blockCapacityWarningLogged;
        boolean chunkCapacityWarningLogged;

        int totalEntries() {
            return blocks.size() + chunks.size();
        }

        void recordFreeze(long blockKey, long freezeUntilNanos) {
            activeFreezes.put(blockKey, freezeUntilNanos);
        }

        void enqueueRecovery(long blockKey) {
            recoveryQueue.add(blockKey);
        }

        void collectExpiredFreezes(long now) {
            if (activeFreezes.isEmpty()) {
                return;
            }
            activeFreezes.pruneAll((slot, freezeUntil) -> {
                if (now - freezeUntil >= 0L) {
                    long blockKey = activeFreezes.keyAtSlot(slot);
                    recoveryQueue.add(blockKey);
                    BlockHeat heat = blocks.peek(blockKey);
                    if (heat != null) {
                        heat.clearExpiredFreeze(now);
                    }
                    return true;
                }
                return false;
            });
        }

        void collectAllActiveFreezes() {
            if (activeFreezes.isEmpty()) {
                return;
            }
            activeFreezes.pruneAll((slot, freezeUntil) -> {
                long blockKey = activeFreezes.keyAtSlot(slot);
                recoveryQueue.add(blockKey);
                BlockHeat heat = blocks.peek(blockKey);
                if (heat != null) {
                    heat.clearFreeze();
                }
                return true;
            });
        }

        void adjustBlockWindowCapacity(int nextCapacity, long now) {
            blocks.pruneAll((slot, heat) -> {
                if (!heat.isFrozen(now)) {
                    return true;
                }
                heat.window.resize(nextCapacity);
                return false;
            });
        }

        void pruneLimited(long now) {
            int blockBudget = Math.min(Math.max(MIN_PRUNE_BUDGET, blocks.size() / 8), blocks.size());
            if (blockBudget > 0) {
                blocks.pruneFromTail(blockBudget, (slot, heat) ->
                        !heat.isFrozen(now) && heat.lastSeenNanos != Long.MIN_VALUE
                                && now - heat.lastSeenNanos > CLEANUP_QUIET_NANOS);
            }
            int chunkBudget = Math.min(Math.max(MIN_PRUNE_BUDGET / 4, chunks.size() / 8), chunks.size());
            if (chunkBudget > 0) {
                chunks.pruneFromTail(chunkBudget, (slot, heat) ->
                        heat.lastEventNanos != Long.MIN_VALUE
                                && now - heat.lastEventNanos > CLEANUP_QUIET_NANOS);
            }
        }

        boolean isEmpty() {
            return blocks.isEmpty() && chunks.isEmpty()
                    && activeFreezes.isEmpty() && recoveryQueue.size() == 0;
        }
    }

    private static final class BlockHeat {
        final SlidingWindow window;

        long lastSeenNanos = Long.MIN_VALUE;
        long freezeUntilNanos = Long.MIN_VALUE;
        long nextEvaluationNanos = Long.MIN_VALUE;
        long nextProbeNanos = Long.MIN_VALUE;
        int sampleCount;
        int localMachineWeight;
        int confirmationStrikes;
        int ineffectiveStrikes;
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

        void clearFreeze() {
            freezeUntilNanos = Long.MIN_VALUE;
            confirmationStrikes = 0;
            ineffectiveStrikes = 0;
            confidence *= 0.5D;
            window.clear();
        }

        boolean clearExpiredFreeze(long now) {
            if (freezeUntilNanos != Long.MIN_VALUE && now - freezeUntilNanos >= 0L) {
                freezeUntilNanos = Long.MIN_VALUE;
                ineffectiveStrikes = 0;
                return true;
            }
            return false;
        }

        boolean isFrozen(long now) {
            return freezeUntilNanos != Long.MIN_VALUE && now - freezeUntilNanos < 0L;
        }
    }

    private static final class SlidingWindow {
        long[] timestamps;
        byte[] states;
        byte[] amplitudes;
        int maxLength;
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

        void resize(int nextMaxCapacity) {
            int normalizedMax = Math.max(INITIAL_BLOCK_SAMPLES, nextMaxCapacity);
            this.maxLength = normalizedMax;
            if (timestamps.length <= normalizedMax && size <= normalizedMax) {
                return;
            }
            int kept = Math.min(size, normalizedMax);
            int skip = size - kept;
            int newLength = Math.max(INITIAL_BLOCK_SAMPLES, kept);
            long[] nextTimestamps = new long[newLength];
            byte[] nextStates = new byte[newLength];
            byte[] nextAmplitudes = new byte[newLength];
            for (int i = 0; i < kept; i++) {
                int from = (head + skip + i) % timestamps.length;
                nextTimestamps[i] = timestamps[from];
                nextStates[i] = states[from];
                nextAmplitudes[i] = amplitudes[from];
            }
            timestamps = nextTimestamps;
            states = nextStates;
            amplitudes = nextAmplitudes;
            head = 0;
            size = kept;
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

    private static final class ChunkHeat {
        final int[] totalBuckets = new int[BUCKET_COUNT];
        final int[] weightedBuckets = new int[BUCKET_COUNT];
        final LongHashSet hotBlocks = new LongHashSet(16, 256);

        long nextProbeNanos = Long.MIN_VALUE;
        long bucketStartNanos = Long.MIN_VALUE;
        long hotBlockWindowStartNanos = Long.MIN_VALUE;
        long lastEventNanos = Long.MIN_VALUE;
        long lastHeatUpdateNanos = Long.MIN_VALUE;

        int cursor;
        int totalEvents;
        int weightedEvents;
        double heatScore;

        void record(long now, int machineWeight, long halfLifeNanos, double maxHeat) {
            rotate(now);
            decayHeat(now, halfLifeNanos);

            totalBuckets[cursor] = saturatingAdd(totalBuckets[cursor], 1);
            totalEvents = saturatingAdd(totalEvents, 1);

            int weight = Math.max(0, machineWeight);
            if (weight > 0) {
                weightedBuckets[cursor] = saturatingAdd(weightedBuckets[cursor], weight);
                weightedEvents = saturatingAdd(weightedEvents, weight);
                heatScore = Math.min(maxHeat, heatScore + weight);
            }

            lastEventNanos = now;
        }

        void markHotBlock(long now, long blockKey) {
            if (hotBlockWindowStartNanos == Long.MIN_VALUE
                    || now - hotBlockWindowStartNanos >= DISTINCT_BLOCK_WINDOW_NANOS) {
                hotBlocks.clear();
                hotBlockWindowStartNanos = now;
            }
            hotBlocks.add(blockKey);
        }

        void advance(long now, long halfLifeNanos, double maxHeat) {
            rotate(now);
            decayHeat(now, halfLifeNanos);
            if (heatScore > maxHeat) {
                heatScore = maxHeat;
            }
            if (hotBlockWindowStartNanos != Long.MIN_VALUE
                    && now - hotBlockWindowStartNanos >= DISTINCT_BLOCK_WINDOW_NANOS) {
                hotBlocks.clear();
                hotBlockWindowStartNanos = now;
            }
        }

        int hotBlockCount(long now) {
            if (hotBlockWindowStartNanos != Long.MIN_VALUE
                    && now - hotBlockWindowStartNanos >= DISTINCT_BLOCK_WINDOW_NANOS) {
                return 0;
            }
            return hotBlocks.size();
        }

        int peekWeightedEvents(long now) {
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

        private void decayHeat(long now, long halfLifeNanos) {
            if (lastHeatUpdateNanos == Long.MIN_VALUE) {
                lastHeatUpdateNanos = now;
                return;
            }
            long elapsed = now - lastHeatUpdateNanos;
            if (elapsed >= HEAT_DECAY_MIN_STEP_NANOS) {
                double factor = Math.exp(-0.6931471805599453D * elapsed / (double) halfLifeNanos);
                heatScore *= factor;
                lastHeatUpdateNanos = now;
            }
        }

        static int saturatingAdd(int current, int increment) {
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

    static final class LongHashSet {
        private final long[] keys;
        private final boolean[] occupied;
        private final int maxSize;
        private int size;

        LongHashSet(int initialCapacity, int maxSize) {
            this.maxSize = maxSize;
            int tableSize = 1;
            int target = Math.max(16, maxSize * 2);
            while (tableSize < target) {
                tableSize <<= 1;
            }
            this.keys = new long[tableSize];
            this.occupied = new boolean[tableSize];
        }

        boolean add(long key) {
            if (size >= maxSize) {
                return false;
            }
            int mask = keys.length - 1;
            int idx = hash(key) & mask;
            while (occupied[idx]) {
                if (keys[idx] == key) {
                    return false;
                }
                idx = (idx + 1) & mask;
            }
            occupied[idx] = true;
            keys[idx] = key;
            size++;
            return true;
        }

        void clear() {
            if (size == 0) {
                return;
            }
            Arrays.fill(occupied, false);
            size = 0;
        }

        int size() {
            return size;
        }

        private static int hash(long k) {
            k ^= (k >>> 33);
            k *= 0xff51afd7ed558ccdL;
            k ^= (k >>> 33);
            return (int) k;
        }
    }

    static final class LongLruMap<V> {
        static final int EMPTY = -1;

        @FunctionalInterface
        interface SlotPredicate<V> {
            boolean shouldRemove(int slot, V value);
        }

        private final int maxCapacity;
        private int[] buckets;
        private long[] keys;
        private Object[] values;
        private int[] hashNext;
        private int[] lruPrev;
        private int[] lruNext;
        private int lruHead = EMPTY;
        private int lruTail = EMPTY;
        private int freeHead = EMPTY;
        private int allocated;
        private int size;

        LongLruMap(int maxCapacity) {
            this.maxCapacity = Math.max(1, maxCapacity);
            int initialSlots = Math.min(32, this.maxCapacity);
            this.buckets = new int[64];
            Arrays.fill(this.buckets, EMPTY);
            this.keys = new long[initialSlots];
            this.values = new Object[initialSlots];
            this.hashNext = new int[initialSlots];
            this.lruPrev = new int[initialSlots];
            this.lruNext = new int[initialSlots];
            Arrays.fill(this.hashNext, EMPTY);
            Arrays.fill(this.lruPrev, EMPTY);
            Arrays.fill(this.lruNext, EMPTY);
        }

        @SuppressWarnings("unchecked")
        V get(long key) {
            int slot = findSlot(key);
            if (slot == EMPTY) {
                return null;
            }
            moveToHead(slot);
            return (V) values[slot];
        }

        @SuppressWarnings("unchecked")
        V peek(long key) {
            int slot = findSlot(key);
            return slot == EMPTY ? null : (V) values[slot];
        }

        void put(long key, V value) {
            if (value == null) {
                remove(key);
                return;
            }
            int slot = findSlot(key);
            if (slot != EMPTY) {
                values[slot] = value;
                moveToHead(slot);
                return;
            }
            if (size >= maxCapacity && lruTail != EMPTY) {
                removeSlot(lruTail);
            }
            int targetSlot = allocateSlot();
            if (size + 1 > (buckets.length * 3) / 4) {
                rehash(buckets.length * 2);
            }
            int b = hashIndex(key, buckets.length - 1);
            keys[targetSlot] = key;
            values[targetSlot] = value;
            hashNext[targetSlot] = buckets[b];
            buckets[b] = targetSlot;
            linkAsHead(targetSlot);
            size++;
        }

        @SuppressWarnings("unchecked")
        V remove(long key) {
            int b = hashIndex(key, buckets.length - 1);
            int cur = buckets[b];
            int prevHash = EMPTY;
            while (cur != EMPTY) {
                if (keys[cur] == key) {
                    V removed = (V) values[cur];
                    if (prevHash == EMPTY) {
                        buckets[b] = hashNext[cur];
                    } else {
                        hashNext[prevHash] = hashNext[cur];
                    }
                    unlinkLru(cur);
                    releaseSlot(cur);
                    size--;
                    return removed;
                }
                prevHash = cur;
                cur = hashNext[cur];
            }
            return null;
        }

        void removeSlot(int slot) {
            long key = keys[slot];
            int b = hashIndex(key, buckets.length - 1);
            int cur = buckets[b];
            int prevHash = EMPTY;
            while (cur != EMPTY) {
                if (cur == slot) {
                    if (prevHash == EMPTY) {
                        buckets[b] = hashNext[cur];
                    } else {
                        hashNext[prevHash] = hashNext[cur];
                    }
                    unlinkLru(slot);
                    releaseSlot(slot);
                    size--;
                    return;
                }
                prevHash = cur;
                cur = hashNext[cur];
            }
        }

        void removeMatchingKeys(LongPredicate predicate) {
            for (int i = 0; i < allocated; i++) {
                if (values[i] != null && predicate.test(keys[i])) {
                    removeSlot(i);
                }
            }
        }

        @SuppressWarnings("unchecked")
        void pruneFromTail(int budget, SlotPredicate<V> predicate) {
            if (size == 0 || budget <= 0) {
                return;
            }
            int cur = lruTail;
            int checked = 0;
            while (cur != EMPTY && checked < budget) {
                int prev = lruPrev[cur];
                V value = (V) values[cur];
                if (value != null && predicate.shouldRemove(cur, value)) {
                    removeSlot(cur);
                }
                cur = prev;
                checked++;
            }
        }

        void pruneAll(SlotPredicate<V> predicate) {
            pruneFromTail(size, predicate);
        }

        int tailSlot() {
            return lruTail;
        }

        int prevSlot(int slot) {
            return lruPrev[slot];
        }

        @SuppressWarnings("unchecked")
        V valueAtSlot(int slot) {
            return (V) values[slot];
        }

        long keyAtSlot(int slot) {
            return keys[slot];
        }

        int size() {
            return size;
        }

        public void clear() {
            if (allocated == 0) {
                return;
            }
            Arrays.fill(buckets, EMPTY);
            Arrays.fill(keys, 0, allocated, 0L);
            Arrays.fill(values, 0, allocated, null);
            Arrays.fill(hashNext, 0, allocated, EMPTY);
            Arrays.fill(lruPrev, 0, allocated, EMPTY);
            Arrays.fill(lruNext, 0, allocated, EMPTY);
            lruHead = EMPTY;
            lruTail = EMPTY;
            freeHead = EMPTY;
            allocated = 0;
            size = 0;
        }

        boolean isEmpty() {
            return size == 0;
        }

        private int findSlot(long key) {
            int b = hashIndex(key, buckets.length - 1);
            int slot = buckets[b];
            while (slot != EMPTY) {
                if (keys[slot] == key) {
                    return slot;
                }
                slot = hashNext[slot];
            }
            return EMPTY;
        }

        private int allocateSlot() {
            if (freeHead != EMPTY) {
                int slot = freeHead;
                freeHead = hashNext[slot];
                hashNext[slot] = EMPTY;
                return slot;
            }
            if (allocated == keys.length) {
                growSlots();
            }
            return allocated++;
        }

        private void releaseSlot(int slot) {
            values[slot] = null;
            keys[slot] = 0L;
            hashNext[slot] = freeHead;
            freeHead = slot;
        }

        private void growSlots() {
            int nextLength = Math.min(maxCapacity, keys.length * 2);
            if (nextLength <= keys.length) {
                nextLength = keys.length + 1;
            }
            int oldLength = keys.length;
            keys = Arrays.copyOf(keys, nextLength);
            values = Arrays.copyOf(values, nextLength);
            hashNext = Arrays.copyOf(hashNext, nextLength);
            lruPrev = Arrays.copyOf(lruPrev, nextLength);
            lruNext = Arrays.copyOf(lruNext, nextLength);
            Arrays.fill(hashNext, oldLength, nextLength, EMPTY);
            Arrays.fill(lruPrev, oldLength, nextLength, EMPTY);
            Arrays.fill(lruNext, oldLength, nextLength, EMPTY);
        }

        private void rehash(int nextBucketCount) {
            int[] nextBuckets = new int[nextBucketCount];
            Arrays.fill(nextBuckets, EMPTY);
            int mask = nextBucketCount - 1;
            for (int slot = 0; slot < allocated; slot++) {
                if (values[slot] != null) {
                    int b = hashIndex(keys[slot], mask);
                    hashNext[slot] = nextBuckets[b];
                    nextBuckets[b] = slot;
                }
            }
            buckets = nextBuckets;
        }

        private void moveToHead(int slot) {
            if (slot == lruHead) {
                return;
            }
            unlinkLru(slot);
            linkAsHead(slot);
        }

        private void linkAsHead(int slot) {
            lruPrev[slot] = EMPTY;
            lruNext[slot] = lruHead;
            if (lruHead != EMPTY) {
                lruPrev[lruHead] = slot;
            }
            lruHead = slot;
            if (lruTail == EMPTY) {
                lruTail = slot;
            }
        }

        private void unlinkLru(int slot) {
            int p = lruPrev[slot];
            int n = lruNext[slot];
            if (p != EMPTY) {
                lruNext[p] = n;
            } else {
                lruHead = n;
            }
            if (n != EMPTY) {
                lruPrev[n] = p;
            } else {
                lruTail = p;
            }
            lruPrev[slot] = EMPTY;
            lruNext[slot] = EMPTY;
        }

        private static int hashIndex(long k, int mask) {
            k ^= (k >>> 33);
            k *= 0xff51afd7ed558ccdL;
            k ^= (k >>> 33);
            return ((int) k) & mask;
        }
    }

    static final class LongLongLruMap {
        static final int EMPTY = -1;

        @FunctionalInterface
        interface SlotPredicate {
            boolean shouldRemove(int slot, long value);
        }

        private final int maxCapacity;
        private int[] buckets;
        private long[] keys;
        private long[] values;
        private boolean[] occupied;
        private int[] hashNext;
        private int[] lruPrev;
        private int[] lruNext;
        private int lruHead = EMPTY;
        private int lruTail = EMPTY;
        private int freeHead = EMPTY;
        private int allocated;
        private int size;

        LongLongLruMap(int maxCapacity) {
            this.maxCapacity = Math.max(1, maxCapacity);
            int initialSlots = Math.min(32, this.maxCapacity);
            this.buckets = new int[64];
            Arrays.fill(this.buckets, EMPTY);
            this.keys = new long[initialSlots];
            this.values = new long[initialSlots];
            this.occupied = new boolean[initialSlots];
            this.hashNext = new int[initialSlots];
            this.lruPrev = new int[initialSlots];
            this.lruNext = new int[initialSlots];
            Arrays.fill(this.hashNext, EMPTY);
            Arrays.fill(this.lruPrev, EMPTY);
            Arrays.fill(this.lruNext, EMPTY);
        }

        long peekOrDefault(long key, long fallback) {
            int slot = findSlot(key);
            return slot == EMPTY ? fallback : values[slot];
        }

        void put(long key, long value) {
            int slot = findSlot(key);
            if (slot != EMPTY) {
                values[slot] = value;
                moveToHead(slot);
                return;
            }
            if (size >= maxCapacity && lruTail != EMPTY) {
                removeSlot(lruTail);
            }
            int targetSlot = allocateSlot();
            if (size + 1 > (buckets.length * 3) / 4) {
                rehash(buckets.length * 2);
            }
            int b = hashIndex(key, buckets.length - 1);
            keys[targetSlot] = key;
            values[targetSlot] = value;
            occupied[targetSlot] = true;
            hashNext[targetSlot] = buckets[b];
            buckets[b] = targetSlot;
            linkAsHead(targetSlot);
            size++;
        }

        boolean remove(long key) {
            int b = hashIndex(key, buckets.length - 1);
            int cur = buckets[b];
            int prevHash = EMPTY;
            while (cur != EMPTY) {
                if (keys[cur] == key) {
                    if (prevHash == EMPTY) {
                        buckets[b] = hashNext[cur];
                    } else {
                        hashNext[prevHash] = hashNext[cur];
                    }
                    unlinkLru(cur);
                    releaseSlot(cur);
                    size--;
                    return true;
                }
                prevHash = cur;
                cur = hashNext[cur];
            }
            return false;
        }

        void removeSlot(int slot) {
            long key = keys[slot];
            int b = hashIndex(key, buckets.length - 1);
            int cur = buckets[b];
            int prevHash = EMPTY;
            while (cur != EMPTY) {
                if (cur == slot) {
                    if (prevHash == EMPTY) {
                        buckets[b] = hashNext[cur];
                    } else {
                        hashNext[prevHash] = hashNext[cur];
                    }
                    unlinkLru(slot);
                    releaseSlot(slot);
                    size--;
                    return;
                }
                prevHash = cur;
                cur = hashNext[cur];
            }
        }

        void removeMatchingKeys(LongPredicate predicate) {
            for (int i = 0; i < allocated; i++) {
                if (occupied[i] && predicate.test(keys[i])) {
                    removeSlot(i);
                }
            }
        }

        void pruneFromTail(int budget, SlotPredicate predicate) {
            if (size == 0 || budget <= 0) {
                return;
            }
            int cur = lruTail;
            int checked = 0;
            while (cur != EMPTY && checked < budget) {
                int prev = lruPrev[cur];
                if (occupied[cur] && predicate.shouldRemove(cur, values[cur])) {
                    removeSlot(cur);
                }
                cur = prev;
                checked++;
            }
        }

        void pruneAll(SlotPredicate predicate) {
            pruneFromTail(size, predicate);
        }

        long keyAtSlot(int slot) {
            return keys[slot];
        }

        int size() {
            return size;
        }

        boolean isEmpty() {
            return size == 0;
        }

        private int findSlot(long key) {
            int b = hashIndex(key, buckets.length - 1);
            int slot = buckets[b];
            while (slot != EMPTY) {
                if (keys[slot] == key) {
                    return slot;
                }
                slot = hashNext[slot];
            }
            return EMPTY;
        }

        private int allocateSlot() {
            if (freeHead != EMPTY) {
                int slot = freeHead;
                freeHead = hashNext[slot];
                hashNext[slot] = EMPTY;
                return slot;
            }
            if (allocated == keys.length) {
                growSlots();
            }
            return allocated++;
        }

        private void releaseSlot(int slot) {
            occupied[slot] = false;
            values[slot] = 0L;
            keys[slot] = 0L;
            hashNext[slot] = freeHead;
            freeHead = slot;
        }

        private void growSlots() {
            int nextLength = Math.min(maxCapacity, keys.length * 2);
            if (nextLength <= keys.length) {
                nextLength = keys.length + 1;
            }
            int oldLength = keys.length;
            keys = Arrays.copyOf(keys, nextLength);
            values = Arrays.copyOf(values, nextLength);
            occupied = Arrays.copyOf(occupied, nextLength);
            hashNext = Arrays.copyOf(hashNext, nextLength);
            lruPrev = Arrays.copyOf(lruPrev, nextLength);
            lruNext = Arrays.copyOf(lruNext, nextLength);
            Arrays.fill(hashNext, oldLength, nextLength, EMPTY);
            Arrays.fill(lruPrev, oldLength, nextLength, EMPTY);
            Arrays.fill(lruNext, oldLength, nextLength, EMPTY);
        }

        private void rehash(int nextBucketCount) {
            int[] nextBuckets = new int[nextBucketCount];
            Arrays.fill(nextBuckets, EMPTY);
            int mask = nextBucketCount - 1;
            for (int slot = 0; slot < allocated; slot++) {
                if (occupied[slot]) {
                    int b = hashIndex(keys[slot], mask);
                    hashNext[slot] = nextBuckets[b];
                    nextBuckets[b] = slot;
                }
            }
            buckets = nextBuckets;
        }

        private void moveToHead(int slot) {
            if (slot == lruHead) {
                return;
            }
            unlinkLru(slot);
            linkAsHead(slot);
        }

        private void linkAsHead(int slot) {
            lruPrev[slot] = EMPTY;
            lruNext[slot] = lruHead;
            if (lruHead != EMPTY) {
                lruPrev[lruHead] = slot;
            }
            lruHead = slot;
            if (lruTail == EMPTY) {
                lruTail = slot;
            }
        }

        private void unlinkLru(int slot) {
            int p = lruPrev[slot];
            int n = lruNext[slot];
            if (p != EMPTY) {
                lruNext[p] = n;
            } else {
                lruHead = n;
            }
            if (n != EMPTY) {
                lruPrev[n] = p;
            } else {
                lruTail = p;
            }
            lruPrev[slot] = EMPTY;
            lruNext[slot] = EMPTY;
        }

        private static int hashIndex(long k, int mask) {
            k ^= (k >>> 33);
            k *= 0xff51afd7ed558ccdL;
            k ^= (k >>> 33);
            return ((int) k) & mask;
        }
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

    static final class RecoveryRing {
        private final int maxCapacity;
        private long[] keys;
        private int head;
        private int count;

        RecoveryRing(int capacity) {
            this(capacity, MAX_RECOVERY_RING_CAPACITY);
        }

        RecoveryRing(int initialCapacity, int maxCapacity) {
            int startCap = Math.max(16, initialCapacity);
            this.maxCapacity = Math.max(startCap, maxCapacity);
            this.keys = new long[startCap];
        }

        synchronized void add(long key) {
            for (int i = 0; i < count; i++) {
                if (keys[(head + i) % keys.length] == key) {
                    return;
                }
            }
            if (count == keys.length) {
                if (keys.length < maxCapacity) {
                    grow();
                } else {
                    head = (head + 1) % keys.length;
                    count--;
                }
            }
            keys[(head + count) % keys.length] = key;
            count++;
        }

        private void grow() {
            int nextLength = Math.min(maxCapacity, keys.length * 2);
            if (nextLength <= keys.length) {
                return;
            }
            long[] grown = new long[nextLength];
            for (int i = 0; i < count; i++) {
                grown[i] = keys[(head + i) % keys.length];
            }
            keys = grown;
            head = 0;
        }

        synchronized long[] drain(int maxCount) {
            int take = Math.min(count, Math.max(0, maxCount));
            if (take == 0) {
                return new long[0];
            }
            long[] out = new long[take];
            for (int i = 0; i < take; i++) {
                out[i] = keys[head];
                head = (head + 1) % keys.length;
            }
            count -= take;
            return out;
        }

        synchronized void clear() {
            head = 0;
            count = 0;
        }

        synchronized int size() {
            return count;
        }

        synchronized int capacity() {
            return keys.length;
        }
    }
}
