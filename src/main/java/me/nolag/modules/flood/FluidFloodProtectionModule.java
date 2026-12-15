package me.nolag.modules.flood;

import me.nolag.NoLag;
import me.nolag.commands.Chat;
import me.nolag.platform.PlatformDetector;
import me.nolag.platform.SchedulerAdapter.TaskHandle;
import me.nolag.text.AdventureText;
import me.nolag.util.LoadedBlockAccess;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Directional;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockDispenseEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.WorldUnloadEvent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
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

public final class FluidFloodProtectionModule implements Listener {

    private static final long MAINTENANCE_TICKS = 100L;
    private static final long NANO_PER_MILLI = 1_000_000L;
    private static final long BYPASS_GRACE_NANOS = 2_000_000_000L;
    private static final long OWNER_BYPASS_CACHE_NANOS = 1_500_000_000L;
    private static final int MAX_PISTON_INSPECTIONS_PER_WORLD = 2048;
    private static final boolean HAS_GET_CURRENT_TICK = detectGetCurrentTick();
    private static final AtomicLong NEXT_TRACK_ID = new AtomicLong();
    private static final BlockFace[] CARDINAL_FACES = {
            BlockFace.NORTH,
            BlockFace.SOUTH,
            BlockFace.EAST,
            BlockFace.WEST,
            BlockFace.UP,
            BlockFace.DOWN
    };
    private static final BlockFace[] HORIZONTAL_FACES = {
            BlockFace.NORTH,
            BlockFace.SOUTH,
            BlockFace.EAST,
            BlockFace.WEST
    };

    private static final Set<Material> FLUIDS = EnumSet.of(Material.WATER, Material.LAVA);
    private static final Set<Material> ICE_MATERIALS = EnumSet.of(
            Material.ICE,
            Material.PACKED_ICE,
            Material.BLUE_ICE,
            Material.FROSTED_ICE
    );
    private static final Set<Material> CARRIAGE_BLOCKS = EnumSet.of(
            Material.SLIME_BLOCK,
            Material.HONEY_BLOCK
    );
    private static final boolean[] REDSTONE_COMPONENTS = buildRedstoneComponentsTable();

    private static final long INSPECTION_SLICE_NANOS = 150_000L;
    private static final int MAX_BOUNDED_INSPECTION_BLOCKS = 32;
    private static final int SIG_STICKY = 1;
    private static final int SIG_SLIME = 1 << 1;
    private static final int SIG_FLUID = 1 << 2;
    private static final int SIG_ICE = 1 << 3;
    private static final int SIG_DISPENSER = 1 << 4;
    private static final int SIG_OBSERVER = 1 << 5;
    private static final int SIG_HINT_MASK =
            SIG_STICKY | SIG_SLIME | SIG_FLUID | SIG_ICE | SIG_DISPENSER | SIG_OBSERVER;
    private static final ThreadLocal<InspectionAccumulator> REUSABLE_INSPECTION =
            ThreadLocal.withInitial(() -> new InspectionAccumulator(MAX_BOUNDED_INSPECTION_BLOCKS));

    private final NoLag plugin;
    private final Map<UUID, PlayerState> players = new ConcurrentHashMap<>();
    private final Map<UUID, WorldState> worlds = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> whitelistedWorldCache = new ConcurrentHashMap<>();
    private final AtomicBoolean legacyWarningLogged = new AtomicBoolean();
    private final AtomicBoolean foliaWarningLogged = new AtomicBoolean();
    private final LongAdder cancelledFlows = new LongAdder();
    private final LongAdder suppressedMachines = new LongAdder();
    private final LongAdder blockedDispensers = new LongAdder();
    private final LongAdder blockedSources = new LongAdder();
    private final LongAdder deepInspections = new LongAdder();
    private final AtomicBoolean maintenanceWarningLogged = new AtomicBoolean();

    private long lastInspectionTick = Long.MIN_VALUE;
    private int inspectionsInCurrentTick;

    private volatile TaskHandle maintenanceTask;
    private volatile Settings settings;
    private volatile boolean runtimeDisabled = true;
    private volatile boolean stopped = true;

    public FluidFloodProtectionModule(NoLag plugin) {
        this.plugin = plugin;
    }

    private static boolean detectGetCurrentTick() {
        try {
            Bukkit.class.getMethod("getCurrentTick");
            return true;
        } catch (NoSuchMethodException | LinkageError ignored) {
            return false;
        }
    }

    private static boolean isPrimaryServerThread() {
        return Bukkit.getServer() == null || Bukkit.isPrimaryThread();
    }

    public synchronized void start() {
        reload();
    }

    public void reload() {
        var scheduler = plugin.getSchedulerAdapter();
        if (PlatformDetector.isFolia(scheduler)) {
            applyFoliaDisable(scheduler);
            return;
        }
        if (isPrimaryServerThread()) {
            applySettings(Settings.load(plugin));
            return;
        }
        if (scheduler != null) {
            var handle = scheduler.runGlobal(() -> applySettings(Settings.load(plugin)));
            if (handle != null && !handle.isCancelled()) {
                return;
            }
        }
        plugin.getLogger().warning("[NoLag] FluidFloodProtection reload could not be scheduled via SchedulerAdapter; keeping current settings.");
    }

    private void applyFoliaDisable(me.nolag.platform.SchedulerAdapter scheduler) {
        if (scheduler == null || !scheduler.isFoliaSchedulerReady()) {
            runtimeDisabled = true;
            stopped = true;
            stopThreadSafeFallback();
            return;
        }
        var handle = scheduler.runGlobal(() -> {
            Settings next = Settings.load(plugin);
            applyFoliaSettings(next);
        });
        if (handle == null || handle.isCancelled()) {
            runtimeDisabled = true;
            stopped = true;
            stopThreadSafeFallback();
        }
    }

    private synchronized void applyFoliaSettings(Settings next) {
        this.settings = next;
        this.runtimeDisabled = true;
        this.stopped = true;
        stopMaintenanceTask();
        clearAllState();
        if (next.enabled && foliaWarningLogged.compareAndSet(false, true)) {
            plugin.getLogger().warning("[NoLag] FluidFloodProtection is disabled on Folia because its flood correlation state is global.");
        }
    }

    private synchronized void applySettings(Settings next) {
        this.settings = next;
        whitelistedWorldCache.clear();
        var activeScheduler = plugin.getSchedulerAdapter();
        this.runtimeDisabled = PlatformDetector.isFolia(activeScheduler);
        if (activeScheduler == null && next.enabled && !runtimeDisabled) {
            plugin.getLogger().warning("[NoLag] FluidFloodProtection scheduler adapter is unavailable; "
                    + "event-based protection stays active without the background maintenance task.");
        }

        var config = plugin.getConfig();
        if ((config.getBoolean("features.fluid-flood-protection.break-machine-components", false)
                || config.getBoolean("features.fluid-flood-protection.neutralize-fluid", false)
                || config.getBoolean("features.fluid-flood-protection.neutralize-ice", false))
                && legacyWarningLogged.compareAndSet(false, true)) {
            plugin.getLogger().warning("[NoLag] Fluid flood legacy block-edit options are ignored; protection only cancels future events and never deletes existing blocks.");
        }

        if (runtimeDisabled && next.enabled && foliaWarningLogged.compareAndSet(false, true)) {
            plugin.getLogger().warning("[NoLag] FluidFloodProtection is disabled on Folia because its flood correlation state is global.");
        }

        if (!next.enabled || runtimeDisabled) {
            this.stopped = true;
            stopMaintenanceTask();
            clearAllState();
            return;
        }

        this.stopped = false;
        long now = System.nanoTime();
        for (WorldState state : worlds.values()) {
            state.trim(now, next, true);
        }
        startMaintenanceTaskIfNeeded();
    }

    public void stop() {
        this.stopped = true;
        var scheduler = plugin.getSchedulerAdapter();
        if (PlatformDetector.isFolia(scheduler)) {
            stopThreadSafeFallback();
            return;
        }
        if (isPrimaryServerThread()) {
            stopNow();
            return;
        }
        if (scheduler != null) {
            var handle = scheduler.runGlobal(this::stopNow);
            if (handle != null && !handle.isCancelled()) {
                return;
            }
        }
        stopThreadSafeFallback();
    }

    private synchronized void stopNow() {
        this.stopped = true;
        this.runtimeDisabled = true;
        stopMaintenanceTask();
        clearAllState();
    }

    private synchronized void stopThreadSafeFallback() {
        this.stopped = true;
        this.runtimeDisabled = true;
        stopMaintenanceTask();
        clearAllState();
    }

    private void clearAllState() {
        players.clear();
        worlds.clear();
        whitelistedWorldCache.clear();
    }

    private void startMaintenanceTaskIfNeeded() {
        TaskHandle current = maintenanceTask;
        if (current != null && !current.isCancelled()) {
            return;
        }
        var scheduler = plugin.getSchedulerAdapter();
        if (scheduler == null) {
            return;
        }
        maintenanceTask = scheduler.runGlobalTimer(this::maintenance, 20L, MAINTENANCE_TICKS);
    }

    private void stopMaintenanceTask() {
        TaskHandle current = maintenanceTask;
        maintenanceTask = null;
        if (current != null && !current.isCancelled()) {
            current.cancel();
        }
    }

    public boolean isEnabled() {
        Settings current = settings;
        return current != null && current.enabled && !runtimeDisabled && !stopped;
    }

    public long getBlockedFlowCount() {
        return cancelledFlows.sum();
    }

    public long getSuppressedMachineCount() {
        return suppressedMachines.sum();
    }

    public long getBlockedDispenserCount() {
        return blockedDispensers.sum();
    }

    public long getBlockedSourceCount() {
        return blockedSources.sum();
    }

    public long getDeepInspectionCount() {
        return deepInspections.sum();
    }

    public int getTrackedWorldCount() {
        return worlds.size();
    }

    public int getLiveZoneCount() {
        if (stopped || runtimeDisabled || worlds.isEmpty()) {
            return 0;
        }
        boolean primaryThread = isPrimaryServerThread();
        long now = primaryThread ? System.nanoTime() : 0L;
        int total = 0;
        for (WorldState state : worlds.values()) {
            if (primaryThread) {
                int live = state.liveZonesFast(now);
                state.cachedLiveZones = live;
                state.liveZoneHint = live;
                total += live;
            } else {
                total += Math.max(0, state.cachedLiveZones);
            }
        }
        return total;
    }

    public void resetStatistics() {
        cancelledFlows.reset();
        suppressedMachines.reset();
        blockedDispensers.reset();
        blockedSources.reset();
        deepInspections.reset();
    }

    public record TrimOutcome(boolean executed, boolean scheduled, int removedEntries) {
    }

    public TrimOutcome requestCacheTrim() {
        Settings cfg = settings;
        if (stopped || runtimeDisabled || cfg == null || !cfg.enabled) {
            return new TrimOutcome(false, false, 0);
        }
        var scheduler = plugin.getSchedulerAdapter();
        if (PlatformDetector.isFolia(scheduler)) {
            return new TrimOutcome(false, false, 0);
        }
        if (!isPrimaryServerThread()) {
            boolean scheduled = false;
            if (scheduler != null) {
                var handle = scheduler.runGlobal(this::trimCaches);
                scheduled = handle != null && !handle.isCancelled();
            }
            return new TrimOutcome(false, scheduled, 0);
        }
        long now = System.nanoTime();
        int before = cacheEntries(now);
        maintenanceFull();
        int after = cacheEntries(System.nanoTime());
        return new TrimOutcome(true, false, Math.max(0, before - after));
    }

    public int trimCaches() {
        return requestCacheTrim().removedEntries();
    }

    private int cacheEntries(long now) {
        int total = players.size() + worlds.size();
        for (WorldState state : worlds.values()) {
            total += state.entryCount(now);
        }
        return total;
    }

    boolean tryConsumeInspectionBudget(long nowNanos, int maxPerTick) {
        long tick = (HAS_GET_CURRENT_TICK && Bukkit.getServer() != null)
                ? Bukkit.getCurrentTick()
                : Math.floorDiv(nowNanos, 50_000_000L);
        return tryConsumeInspectionTick(tick, maxPerTick);
    }

    boolean tryConsumeInspectionTick(long tick, int maxPerTick) {
        if (tick != lastInspectionTick) {
            lastInspectionTick = tick;
            inspectionsInCurrentTick = 0;
        }
        if (inspectionsInCurrentTick >= maxPerTick) {
            return false;
        }
        inspectionsInCurrentTick++;
        return true;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onFluidFlow(BlockFromToEvent event) {
        Settings cfg = settings;
        if (cfg == null || stopped || runtimeDisabled || !cfg.enabled || !cfg.protectFlow) {
            return;
        }

        if (worlds.isEmpty()) {
            return;
        }

        Block source = event.getBlock();
        World world = source.getWorld();
        WorldState state = lookupWorldState(world);
        if (state == null || state.liveZoneHint == 0 || isWorldWhitelisted(world, cfg)) {
            return;
        }

        Material sourceType = source.getType();
        if (!FLUIDS.contains(sourceType)) {
            return;
        }

        Block target = event.getToBlock();
        long now = System.nanoTime();
        ZoneState zones = state.checkZones(
                source.getX(), source.getY(), source.getZ(),
                target.getX(), target.getY(), target.getZ(),
                now);
        if (zones == ZoneState.NONE) {
            return;
        }
        if (zones == ZoneState.EMERGENCY) {
            if (tryCancelFluidFlow(event, source, target, "emergency cluster throttle")) {
                cancelledFlows.increment();
            }
            return;
        }

        int targetChunkX = target.getX() >> 4;
        int targetChunkZ = target.getZ() >> 4;
        FluidFlowCellTable.FlowCell cell = state.getFlowCell(
                packChunk(targetChunkX, targetChunkZ), cfg.maxFlowCellsPerWorld);
        cell.record(now);
        if (cell.nextAnalysisNanos != Long.MIN_VALUE
                && now - cell.nextAnalysisNanos < 0L) {
            return;
        }

        cell.nextAnalysisNanos = now + cfg.flowAnalysisIntervalNanos;
        boolean netherLava = world.getEnvironment() == World.Environment.NETHER
                && sourceType == Material.LAVA;
        int effectiveBurstThreshold = effectiveFlowBurstThreshold(netherLava, cfg.flowBurstThreshold);
        int effectiveCriticalThreshold = effectiveCriticalFlowBurstThreshold(
                netherLava, effectiveBurstThreshold, cfg.criticalFlowBurstThreshold);
        int burst = cell.burstCount(now, cfg.flowWindowNanos);
        if (burst < effectiveBurstThreshold) {
            return;
        }

        MachineTrack machine = state.findNearestMachine(target.getX(), target.getY(), target.getZ(),
                cfg.machineTrackRadiusBlocks, now, cfg.machineTrackTtlNanos);
        if (machine != null) {
            if (isTrackBypassed(machine, now, cfg)) {
                return;
            }
            if (machine.moving || burst >= effectiveCriticalThreshold || machine.dispenserSignals > 0) {
                machine.noteFlowBurst(now);
            }
            if (machine.isConfirmedForSuppression(cfg)) {
                if (tryCancelFluidFlow(event, source, target, "confirmed fluid flood machine")) {
                    cancelledFlows.increment();
                    suppressMachineActivity(world, state, machine, target, now, "confirmed fluid flow burst", cfg);
                }
                return;
            }
        }

        if (burst >= effectiveCriticalThreshold
                && cell.sourceSignals(now, cfg.sourceWindowNanos) >= cfg.minimumSourceSignals) {
            if (tryCancelFluidFlow(event, source, target, "critical fluid source burst")) {
                state.addEmergencyCluster(target.getX(), target.getY(), target.getZ(),
                        cfg.emergencyChunkRadius, now, now + cfg.emergencyThrottleNanos);
                cancelledFlows.increment();
            }
        }
    }

    static int effectiveFlowBurstThreshold(boolean netherLava, int baseThreshold) {
        return netherLava ? Math.max(baseThreshold, baseThreshold * 2) : baseThreshold;
    }

    static int effectiveCriticalFlowBurstThreshold(boolean netherLava,
                                                   int effectiveBurstThreshold,
                                                   int baseCriticalThreshold) {
        int scaled = netherLava ? Math.max(baseCriticalThreshold, baseCriticalThreshold * 2) : baseCriticalThreshold;
        return Math.max(effectiveBurstThreshold, scaled);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        Settings cfg = settings;
        if (cfg == null || stopped || runtimeDisabled || !cfg.enabled || !cfg.protectFlyingMachineFlood) {
            return;
        }
        handlePiston(event.getBlock(), event.getDirection(), event.getBlocks(), event, cfg);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        Settings cfg = settings;
        if (cfg == null || stopped || runtimeDisabled || !cfg.enabled || !cfg.protectFlyingMachineFlood) {
            return;
        }
        handlePiston(event.getBlock(), event.getDirection(), event.getBlocks(), event, cfg);
    }

    private static BlockFace resolvePistonFacing(Block piston, BlockFace fallback) {
        if (piston.getBlockData() instanceof Directional directional) {
            return directional.getFacing();
        }
        return fallback;
    }

    private void handlePiston(Block piston, BlockFace moveDir, List<Block> movedBlocks,
                              Cancellable event, Settings cfg) {
        World world = piston.getWorld();
        if (isWorldWhitelisted(world, cfg)) {
            return;
        }

        Material pistonType = piston.getType();
        boolean stickyPiston = pistonType == Material.STICKY_PISTON;
        boolean carriage = containsCarriage(movedBlocks);
        if (!stickyPiston && !carriage) {
            return;
        }

        long now = System.nanoTime();
        long signature = quickInspectMachineSignature(piston, stickyPiston, carriage, movedBlocks);
        if (!hasMachineHint(signature)) {
            return;
        }

        WorldState state = getOrCreateWorldState(world, cfg);
        state.addWatchSquare(piston.getX() >> 4, piston.getZ() >> 4, 1, now, now + cfg.watchWindowNanos);

        int sigMask = signatureMask(signature, carriage);
        MachineTrack track = state.findOrCreateTrack(
                piston.getX(), piston.getY(), piston.getZ(), moveDir, sigMask, movedBlocks,
                now, cfg.machineTrackRadiusBlocks, cfg.machineTrackTtlNanos, cfg.maxMachineTracks);

        if (isTrackBypassed(track, now, cfg)) {
            track.observe(piston.getX(), piston.getY(), piston.getZ(), moveDir, sigMask,
                    signature, carriage, now, cfg.machinePulseWindowNanos);
            return;
        }

        if (track.shouldInspect(now)
                && !state.shouldSkipTrackInspection(track.id, now, cfg.pistonInspectionCooldownNanos)
                && tryConsumeInspectionBudget(now, cfg.maxDeepInspectionsPerTick)) {
            deepInspections.increment();
            BlockFace facing = resolvePistonFacing(piston, moveDir);
            signature = inspectMachineSignature(piston, stickyPiston, facing, movedBlocks,
                    cfg.machineInspectionRadius, cfg.maxInspectionBlocks);
            sigMask = signatureMask(signature, carriage);
            track.nextInspectionNanos = now + cfg.pistonInspectionCooldownNanos;
            state.recordTrackInspection(track.id, now, cfg.pistonInspectionCooldownNanos);
        }

        track.observe(piston.getX(), piston.getY(), piston.getZ(), moveDir, sigMask,
                signature, carriage, now, cfg.machinePulseWindowNanos);

        if (track.isConfirmedForSuppression(cfg)) {
            event.setCancelled(true);
            suppressMachineActivity(world, state, track, piston, now, "high-confidence moving fluid machine", cfg);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockDispense(BlockDispenseEvent event) {
        Settings cfg = settings;
        if (cfg == null || stopped || runtimeDisabled || !cfg.enabled || !cfg.protectDispenserFlood) {
            return;
        }

        Material type = event.getItem().getType();
        if (type != Material.WATER_BUCKET && type != Material.LAVA_BUCKET) {
            return;
        }

        Block dispenser = event.getBlock();
        World world = dispenser.getWorld();
        if (isWorldWhitelisted(world, cfg)) {
            return;
        }

        long now = System.nanoTime();
        WorldState state = getOrCreateWorldState(world, cfg);
        state.addWatchSquare(dispenser.getX() >> 4, dispenser.getZ() >> 4, 1, now, now + cfg.watchWindowNanos);

        long key = packBlock(dispenser.getX(), dispenser.getY(), dispenser.getZ());
        DispenserTrack tracker = state.getOrCreateDispenserTrack(
                key, now, cfg.maxDispenserTracks, cfg.dispenserTtlNanos);
        tracker.record(now);

        if (tracker.pulses(now, cfg.dispenserWindowNanos) < cfg.dispenserMaxPulses) {
            return;
        }

        MachineTrack nearbyTrack = state.findNearestMachine(
                dispenser.getX(), dispenser.getY(), dispenser.getZ(),
                cfg.machineTrackRadiusBlocks, now, cfg.machineTrackTtlNanos);
        if (nearbyTrack != null && isTrackBypassed(nearbyTrack, now, cfg)) {
            return;
        }

        if (tracker.lastTriggeredNanos != Long.MIN_VALUE
                && now - tracker.lastTriggeredNanos < cfg.machineNeutralizeCooldownNanos) {
            if (tracker.confirmed) {
                event.setCancelled(true);
                blockedDispensers.increment();
            }
            return;
        }
        if (tracker.nextInspectionNanos != Long.MIN_VALUE
                && now - tracker.nextInspectionNanos < 0L) {
            return;
        }
        if (!tryConsumeInspectionBudget(now, cfg.maxDeepInspectionsPerTick)) {
            return;
        }
        deepInspections.increment();
        tracker.nextInspectionNanos = now + cfg.machineInspectionCooldownNanos;
        long signature = inspectLocalMachineSignature(
                dispenser, cfg.machineInspectionRadius, cfg.maxInspectionBlocks);
        if (signatureRedstoneSignals(signature) < cfg.minimumDispenserRedstoneSignals) {
            tracker.confirmed = false;
            return;
        }

        event.setCancelled(true);
        blockedDispensers.increment();
        state.addEmergencyCluster(dispenser.getX(), dispenser.getY(), dispenser.getZ(),
                cfg.emergencyChunkRadius, now, now + cfg.emergencyThrottleNanos);
        tracker.lastTriggeredNanos = now;
        tracker.confirmed = true;

        if (cfg.logViolations) {
            plugin.getLogger().warning("[FloodProtection] Blocked a rapid dispenser fluid clock at "
                    + world.getName() + " (" + dispenser.getX() + ", " + dispenser.getY() + ", " + dispenser.getZ() + ")");
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBucketEmpty(PlayerBucketEmptyEvent event) {
        Settings cfg = settings;
        if (cfg == null || stopped || runtimeDisabled || !cfg.enabled) {
            return;
        }

        Material bucket = event.getBucket();
        if (bucket != Material.WATER_BUCKET && bucket != Material.LAVA_BUCKET) {
            return;
        }

        Block placement = event.getBlock();
        World world = placement.getWorld();
        if (isWorldWhitelisted(world, cfg)) {
            return;
        }

        Player player = event.getPlayer();
        if (!player.getWorld().getUID().equals(world.getUID())) {
            return;
        }

        long now = System.nanoTime();
        if (player.hasPermission(cfg.bypassPermission)) {
            WorldState existingWorld = lookupWorldState(world);
            if (existingWorld != null) {
                MachineTrack nearby = existingWorld.findNearestMachine(
                        placement.getX(), placement.getY(), placement.getZ(),
                        cfg.machineTrackRadiusBlocks, now, cfg.machineTrackTtlNanos);
                if (nearby != null && isDirectProximity(nearby, placement)) {
                    nearby.bypassUntilNanos = now + BYPASS_GRACE_NANOS;
                }
            }
            return;
        }

        PlayerState playerState = players.computeIfAbsent(player.getUniqueId(),
                ignored -> new PlayerState());
        playerState.touch(now, placement.getX(), placement.getY(), placement.getZ());

        WorldState worldState = getOrCreateWorldState(world, cfg);
        worldState.addWatchSquare(placement.getX() >> 4, placement.getZ() >> 4, 1, now,
                now + cfg.watchWindowNanos);
        worldState.getFlowCell(packChunk(placement.getX() >> 4, placement.getZ() >> 4),
                cfg.maxFlowCellsPerWorld).recordSource(now);

        int sources = playerState.sources(now, cfg.sourceWindowNanos);
        if (sources < cfg.playerSourceBurstThreshold) {
            return;
        }

        MachineTrack machine = worldState.findNearestMachine(
                placement.getX(), placement.getY(), placement.getZ(),
                cfg.machineTrackRadiusBlocks, now, cfg.machineTrackTtlNanos);
        if (machine != null && machine.hasFluidEvidence) {
            if (machine.ownerId == null && isSameChunkOrClose(machine, placement)) {
                machine.assignOwner(player.getUniqueId());
            }
            machine.notePlayerSourceBurst(now);
            if (machine.isConfirmedForSuppression(cfg)) {
                event.setCancelled(true);
                blockedSources.increment();
                suppressMachineActivity(world, worldState, machine, placement, now,
                        "confirmed player-driven flood machine", cfg);
                return;
            }
        }

        if (playerState.compactSources(now, cfg.sourceWindowNanos, cfg.sourceCompactRadiusBlocks) >= cfg.compactSourceThreshold
                && sources >= cfg.criticalSourceBurstThreshold) {
            event.setCancelled(true);
            blockedSources.increment();
            worldState.addEmergencyCluster(placement.getX(), placement.getY(), placement.getZ(),
                    cfg.emergencyChunkRadius, now, now + cfg.emergencyThrottleNanos);
            sendMessageWithCooldown(player, playerState, now, cfg, cfg.severeViolationComponent);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onIcePlace(BlockPlaceEvent event) {
        Settings cfg = settings;
        if (cfg == null || stopped || runtimeDisabled || !cfg.enabled || !cfg.protectIce) {
            return;
        }

        Block block = event.getBlockPlaced();
        Material placedType = block.getType();
        if (placedType != Material.ICE && placedType != Material.FROSTED_ICE) {
            return;
        }

        World world = block.getWorld();
        if (isWorldWhitelisted(world, cfg)) {
            return;
        }

        Player player = event.getPlayer();
        long now = System.nanoTime();
        if (player.hasPermission(cfg.bypassPermission)) {
            WorldState existingWorld = lookupWorldState(world);
            if (existingWorld != null) {
                MachineTrack nearby = existingWorld.findNearestMachine(
                        block.getX(), block.getY(), block.getZ(),
                        cfg.machineTrackRadiusBlocks, now, cfg.machineTrackTtlNanos);
                if (nearby != null && isDirectProximity(nearby, block)) {
                    nearby.bypassUntilNanos = now + BYPASS_GRACE_NANOS;
                }
            }
            return;
        }

        WorldState state = getOrCreateWorldState(world, cfg);
        state.addWatchSquare(block.getX() >> 4, block.getZ() >> 4, 1, now, now + cfg.watchWindowNanos);
        state.getFlowCell(packChunk(block.getX() >> 4, block.getZ() >> 4),
                cfg.maxFlowCellsPerWorld).recordSource(now);

        PlayerState playerState = players.computeIfAbsent(player.getUniqueId(),
                ignored -> new PlayerState());
        playerState.touch(now, block.getX(), block.getY(), block.getZ());
        int sources = playerState.sources(now, cfg.sourceWindowNanos);

        MachineTrack machine = state.findNearestMachine(block.getX(), block.getY(), block.getZ(),
                cfg.machineTrackRadiusBlocks, now, cfg.machineTrackTtlNanos);
        if (machine != null) {
            if (machine.ownerId == null && sources >= 3 && isSameChunkOrClose(machine, block)) {
                machine.assignOwner(player.getUniqueId());
            }
            machine.noteIceSource(now);
            if (sources >= cfg.playerSourceBurstThreshold) {
                machine.notePlayerSourceBurst(now);
            }
            if (machine.isConfirmedForSuppression(cfg)) {
                event.setCancelled(true);
                blockedSources.increment();
                suppressMachineActivity(world, state, machine, block, now,
                        "confirmed ice flood machine", cfg);
                return;
            }
        }

        if (sources >= cfg.playerSourceBurstThreshold
                && playerState.compactSources(now, cfg.sourceWindowNanos, cfg.sourceCompactRadiusBlocks) >= cfg.compactSourceThreshold
                && sources >= cfg.criticalSourceBurstThreshold) {
            event.setCancelled(true);
            blockedSources.increment();
            state.addEmergencyCluster(block.getX(), block.getY(), block.getZ(),
                    cfg.emergencyChunkRadius, now, now + cfg.emergencyThrottleNanos);
            sendMessageWithCooldown(player, playerState, now, cfg, cfg.severeViolationComponent);
            if (cfg.logViolations) {
                plugin.getLogger().warning("[FloodProtection] Blocked rapid non-machine ice flood burst by "
                        + player.getName() + " at " + world.getName()
                        + " (" + block.getX() + ", " + block.getY() + ", " + block.getZ() + ")");
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        players.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        UUID worldId = event.getWorld().getUID();
        worlds.remove(worldId);
        whitelistedWorldCache.remove(worldId);
    }

    private WorldState lookupWorldState(World world) {
        return worlds.get(world.getUID());
    }

    private WorldState getOrCreateWorldState(World world, Settings cfg) {
        return worlds.computeIfAbsent(world.getUID(), ignored -> new WorldState(cfg));
    }

    private boolean isWorldWhitelisted(World world, Settings cfg) {
        if (cfg.whitelistedWorlds.isEmpty()) {
            return false;
        }
        UUID worldId = world.getUID();
        Boolean cached = whitelistedWorldCache.get(worldId);
        if (cached != null) {
            return cached;
        }
        boolean whitelisted = cfg.whitelistedWorlds.contains(world.getName().toLowerCase(Locale.ROOT));
        whitelistedWorldCache.put(worldId, whitelisted);
        return whitelisted;
    }

    boolean isTrackBypassed(MachineTrack track, long now, Settings cfg) {
        if (track.bypassUntilNanos != Long.MIN_VALUE) {
            if (now - track.bypassUntilNanos < 0L) {
                return true;
            }
            track.bypassUntilNanos = Long.MIN_VALUE;
        }
        if (track.ownerId == null) {
            return false;
        }
        if (track.ownerBypassCheckedAtNanos != Long.MIN_VALUE
                && now - track.ownerBypassCheckedAtNanos < OWNER_BYPASS_CACHE_NANOS) {
            return track.cachedOwnerBypass;
        }
        Player owner = plugin.getServer().getPlayer(track.ownerId);
        boolean permitted = owner != null && owner.isOnline() && owner.hasPermission(cfg.bypassPermission);
        track.ownerBypassCheckedAtNanos = now;
        track.cachedOwnerBypass = permitted;
        return permitted;
    }

    private static boolean isSameChunkOrClose(MachineTrack track, Block block) {
        if ((track.x >> 4) == (block.getX() >> 4) && (track.z >> 4) == (block.getZ() >> 4)) {
            return true;
        }
        return track.distanceSquared(block.getX(), block.getY(), block.getZ()) <= 25.0D;
    }

    private static boolean isDirectProximity(MachineTrack track, Block block) {
        return track.distanceSquared(block.getX(), block.getY(), block.getZ()) <= 25.0D;
    }

    private static boolean tryCancelFluidFlow(BlockFromToEvent event, Block source, Block target, String reason) {
        if (NoLagFluidBlockedEvent.getHandlerList().getRegisteredListeners().length > 0) {
            NoLagFluidBlockedEvent blockedEvent = new NoLagFluidBlockedEvent(source, target, reason);
            Bukkit.getPluginManager().callEvent(blockedEvent);
            if (blockedEvent.isCancelled()) {
                return false;
            }
        }
        event.setCancelled(true);
        return true;
    }

    private void suppressMachineActivity(World world, WorldState state, MachineTrack machine,
                                         Block center, long now, String reason, Settings cfg) {
        suppressedMachines.increment();

        if (isNotificationOnCooldown(machine.lastSuppressionNanos, now, cfg.machineNeutralizeCooldownNanos)) {
            return;
        }
        machine.lastSuppressionNanos = now;

        state.addEmergencyCluster(center.getX(), center.getY(), center.getZ(), cfg.emergencyChunkRadius,
                now, now + cfg.emergencyThrottleNanos);

        sendMessageByTrack(machine, now, cfg, cfg.machineNeutralizedComponent);

        if (cfg.logViolations) {
            plugin.getLogger().warning("[FloodProtection] Throttled " + reason + " (existing blocks were not modified)"
                    + " | world=" + world.getName()
                    + " | x=" + center.getX()
                    + " y=" + center.getY()
                    + " z=" + center.getZ()
                    + " | confidence=" + machine.confidence(cfg));
        }
    }

    static boolean isNotificationOnCooldown(long lastSuppressionNanos, long nowNanos, long cooldownNanos) {
        return lastSuppressionNanos != Long.MIN_VALUE && nowNanos - lastSuppressionNanos < cooldownNanos;
    }

    static boolean shouldSkipCachedInspection(long lastInspectedNanos, long nowNanos, long cooldownNanos) {
        return lastInspectedNanos != Long.MIN_VALUE
                && nowNanos - lastInspectedNanos >= 0L
                && nowNanos - lastInspectedNanos < cooldownNanos;
    }

    private long quickInspectMachineSignature(Block piston, boolean sticky, boolean slime,
                                              List<Block> movedBlocks) {
        boolean fluid = false;
        boolean ice = false;
        boolean dispenser = false;
        boolean observer = false;
        int redstone = 0;

        for (Block block : movedBlocks) {
            Material type = block.getType();
            slime |= CARRIAGE_BLOCKS.contains(type);
            fluid |= FLUIDS.contains(type);
            ice |= ICE_MATERIALS.contains(type);
            dispenser |= type == Material.DISPENSER || type == Material.DROPPER;
            observer |= type == Material.OBSERVER;
            if (isRedstoneComponent(type)) {
                redstone++;
            }
        }

        if (sticky || slime) {
            World world = piston.getWorld();
            int baseX = piston.getX();
            int baseY = piston.getY();
            int baseZ = piston.getZ();
            for (BlockFace face : CARDINAL_FACES) {
                Material type = LoadedBlockAccess.typeOrNull(world,
                        baseX + face.getModX(), baseY + face.getModY(), baseZ + face.getModZ());
                slime |= CARRIAGE_BLOCKS.contains(type);
                fluid |= FLUIDS.contains(type);
                ice |= ICE_MATERIALS.contains(type);
                dispenser |= type == Material.DISPENSER || type == Material.DROPPER;
                observer |= type == Material.OBSERVER;
                if (isRedstoneComponent(type)) {
                    redstone++;
                }
            }
        }

        return packSignature(sticky, slime, fluid, ice, dispenser, observer, redstone);
    }

    private long inspectMachineSignature(Block piston, boolean initialStickyPiston, BlockFace direction,
                                         List<Block> movedBlocks, int radius, int maxInspectionBlocks) {
        World world = piston.getWorld();
        int minHeight = world.getMinHeight();
        int maxHeight = world.getMaxHeight() - 1;

        int visitCap = Math.max(16, Math.min(MAX_BOUNDED_INSPECTION_BLOCKS, maxInspectionBlocks));
        InspectionAccumulator acc = REUSABLE_INSPECTION.get();
        acc.reset(visitCap);
        acc.stickyPiston = initialStickyPiston;
        long deadline = System.nanoTime() + INSPECTION_SLICE_NANOS;

        int pistonX = piston.getX();
        int pistonY = piston.getY();
        int pistonZ = piston.getZ();
        acc.markVisited(packBlock(pistonX, pistonY, pistonZ));

        for (BlockFace face : CARDINAL_FACES) {
            if (!acc.hasVisitCapacity()) {
                break;
            }
            int nx = pistonX + face.getModX();
            int ny = pistonY + face.getModY();
            int nz = pistonZ + face.getModZ();
            if (ny >= minHeight && ny <= maxHeight) {
                acc.visitWorldBlock(world, nx, ny, nz);
            }
        }

        int steps = Math.max(2, Math.min(3, radius + 1));
        int cx = pistonX;
        int cy = pistonY;
        int cz = pistonZ;
        for (int i = 0; i < steps && acc.hasVisitCapacity(); i++) {
            cx += direction.getModX();
            cy += direction.getModY();
            cz += direction.getModZ();
            if (cy < minHeight || cy > maxHeight) {
                break;
            }
            acc.visitWorldBlock(world, cx, cy, cz);
        }

        for (Block moved : movedBlocks) {
            if (!acc.hasVisitCapacity() || System.nanoTime() >= deadline) {
                break;
            }
            acc.visitLoadedBlock(moved);
        }

        if (!movedBlocks.isEmpty() && acc.hasVisitCapacity() && System.nanoTime() < deadline) {
            Block endpoint = movedBlocks.get(movedBlocks.size() - 1);
            int bx = endpoint.getX();
            int by = endpoint.getY();
            int bz = endpoint.getZ();
            for (BlockFace face : CARDINAL_FACES) {
                if (!acc.hasVisitCapacity() || System.nanoTime() >= deadline) {
                    break;
                }
                int nx = bx + face.getModX();
                int ny = by + face.getModY();
                int nz = bz + face.getModZ();
                if (ny >= minHeight && ny <= maxHeight) {
                    acc.visitWorldBlock(world, nx, ny, nz);
                }
            }
        }

        return acc.toPackedSignature();
    }

    private long inspectLocalMachineSignature(Block center, int radius, int maxInspectionBlocks) {
        World world = center.getWorld();
        int minHeight = world.getMinHeight();
        int maxHeight = world.getMaxHeight() - 1;
        int centerX = center.getX();
        int centerY = center.getY();
        int centerZ = center.getZ();

        int visitCap = Math.max(16, Math.min(24, maxInspectionBlocks));
        InspectionAccumulator acc = REUSABLE_INSPECTION.get();
        acc.reset(visitCap);
        acc.markVisited(packBlock(centerX, centerY, centerZ));

        for (BlockFace face : CARDINAL_FACES) {
            if (!acc.hasVisitCapacity()) {
                break;
            }
            int nx = centerX + face.getModX();
            int ny = centerY + face.getModY();
            int nz = centerZ + face.getModZ();
            if (ny >= minHeight && ny <= maxHeight) {
                acc.visitWorldBlock(world, nx, ny, nz);
            }
        }

        int qcY = centerY + 1;
        if (qcY >= minHeight && qcY <= maxHeight) {
            for (BlockFace face : HORIZONTAL_FACES) {
                if (!acc.hasVisitCapacity()) {
                    break;
                }
                acc.visitWorldBlock(world, centerX + face.getModX(), qcY, centerZ + face.getModZ());
            }
            int qcTopY = qcY + 1;
            if (qcTopY <= maxHeight && acc.hasVisitCapacity()) {
                acc.visitWorldBlock(world, centerX, qcTopY, centerZ);
            }
        }

        return acc.toPackedSignature();
    }

    static final class InspectionAccumulator {
        private long[] visitedCoords;
        private boolean[] occupied;
        private int mask;
        private int visitLimit;
        private int visitedCount;
        boolean stickyPiston;
        boolean slimeOrHoney;
        boolean fluid;
        boolean ice;
        boolean dispenser;
        boolean observer;
        int redstoneSignals;

        InspectionAccumulator(int maxVisited) {
            reset(maxVisited);
        }

        void reset(int maxVisited) {
            int boundedLimit = Math.max(16, maxVisited);
            int targetCapacity = Math.max(32, boundedLimit * 2);
            if (visitedCoords == null || visitedCoords.length < targetCapacity) {
                int capacity = 32;
                while (capacity < targetCapacity) {
                    capacity <<= 1;
                }
                this.visitedCoords = new long[capacity];
                this.occupied = new boolean[capacity];
                this.mask = capacity - 1;
            } else {
                Arrays.fill(this.occupied, false);
            }
            this.visitLimit = boundedLimit;
            this.visitedCount = 0;
            this.stickyPiston = false;
            this.slimeOrHoney = false;
            this.fluid = false;
            this.ice = false;
            this.dispenser = false;
            this.observer = false;
            this.redstoneSignals = 0;
        }

        boolean hasVisitCapacity() {
            return visitedCount < visitLimit;
        }

        boolean markVisited(long packedCoord) {
            if (!hasVisitCapacity()) {
                return false;
            }
            int index = mix64ToInt(packedCoord) & mask;
            while (occupied[index]) {
                if (visitedCoords[index] == packedCoord) {
                    return false;
                }
                index = (index + 1) & mask;
            }
            occupied[index] = true;
            visitedCoords[index] = packedCoord;
            visitedCount++;
            return true;
        }

        void visitWorldBlock(World world, int x, int y, int z) {
            if (!markVisited(packBlock(x, y, z))) {
                return;
            }
            recordType(LoadedBlockAccess.typeOrNull(world, x, y, z));
        }

        void visitLoadedBlock(Block block) {
            if (!markVisited(packBlock(block.getX(), block.getY(), block.getZ()))) {
                return;
            }
            recordType(block.getType());
        }

        private void recordType(Material type) {
            if (type == null || type.isAir()) {
                return;
            }
            stickyPiston |= type == Material.STICKY_PISTON;
            slimeOrHoney |= CARRIAGE_BLOCKS.contains(type);
            fluid |= FLUIDS.contains(type);
            ice |= ICE_MATERIALS.contains(type);
            dispenser |= type == Material.DISPENSER || type == Material.DROPPER;
            observer |= type == Material.OBSERVER;
            if (isRedstoneComponent(type)) {
                redstoneSignals++;
            }
        }

        long toPackedSignature() {
            return packSignature(stickyPiston, slimeOrHoney, fluid, ice,
                    dispenser, observer, redstoneSignals);
        }
    }

    static boolean isRedstoneComponent(Material material) {
        return material != null && REDSTONE_COMPONENTS[material.ordinal()];
    }

    private static boolean[] buildRedstoneComponentsTable() {
        boolean[] table = new boolean[Material.values().length];
        EnumSet<Material> components = EnumSet.of(
                Material.REDSTONE_BLOCK,
                Material.REDSTONE_TORCH,
                Material.REDSTONE_WALL_TORCH,
                Material.REDSTONE_WIRE,
                Material.REPEATER,
                Material.COMPARATOR,
                Material.OBSERVER,
                Material.PISTON,
                Material.STICKY_PISTON,
                Material.PISTON_HEAD,
                Material.MOVING_PISTON,
                Material.DISPENSER,
                Material.DROPPER,
                Material.HOPPER,
                Material.NOTE_BLOCK,
                Material.TARGET,
                Material.SCULK_SENSOR,
                Material.DAYLIGHT_DETECTOR,
                Material.LEVER,
                Material.TRIPWIRE_HOOK,
                Material.TRIPWIRE,
                Material.REDSTONE_LAMP,
                Material.LECTERN,
                Material.POWERED_RAIL,
                Material.DETECTOR_RAIL,
                Material.ACTIVATOR_RAIL,
                Material.LIGHT_WEIGHTED_PRESSURE_PLATE,
                Material.HEAVY_WEIGHTED_PRESSURE_PLATE
        );
        addMatchedMaterial(components, "CRAFTER");
        addMatchedMaterial(components, "CALIBRATED_SCULK_SENSOR");
        addMatchedMaterial(components, "SCULK_SHRIEKER");

        if (Bukkit.getServer() != null) {
            try {
                components.addAll(Tag.BUTTONS.getValues());
                components.addAll(Tag.PRESSURE_PLATES.getValues());
            } catch (RuntimeException | LinkageError ignored) {
            }
        }

        for (Material material : Material.values()) {
            String name = material.name();
            if (name.endsWith("_BUTTON")
                    || name.endsWith("_PRESSURE_PLATE")
                    || name.contains("COPPER_BULB")) {
                components.add(material);
            }
        }

        for (Material material : components) {
            table[material.ordinal()] = true;
        }
        return table;
    }

    private static void addMatchedMaterial(Set<Material> target, String name) {
        Material matched = Material.matchMaterial(name);
        if (matched != null) {
            target.add(matched);
        }
    }

    static long packSignature(boolean stickyPiston, boolean slimeOrHoney, boolean fluid,
                              boolean ice, boolean dispenserOrDropper, boolean observer,
                              int redstoneSignals) {
        long flags = 0L;
        if (stickyPiston) flags |= SIG_STICKY;
        if (slimeOrHoney) flags |= SIG_SLIME;
        if (fluid) flags |= SIG_FLUID;
        if (ice) flags |= SIG_ICE;
        if (dispenserOrDropper) flags |= SIG_DISPENSER;
        if (observer) flags |= SIG_OBSERVER;
        return flags | (((long) Math.max(0, redstoneSignals)) << 32);
    }

    static int signatureRedstoneSignals(long packedSignature) {
        return (int) (packedSignature >>> 32);
    }

    static int signatureMask(long packedSignature, boolean carriage) {
        int mask = 0;
        if ((packedSignature & SIG_STICKY) != 0L) mask |= 1;
        if ((packedSignature & SIG_OBSERVER) != 0L) mask |= 2;
        if ((packedSignature & SIG_SLIME) != 0L || carriage) mask |= 4;
        if ((packedSignature & SIG_FLUID) != 0L) mask |= 8;
        if ((packedSignature & SIG_ICE) != 0L) mask |= 16;
        if ((packedSignature & SIG_DISPENSER) != 0L) mask |= 32;
        return mask;
    }

    static boolean hasMachineHint(long packedSignature) {
        return (packedSignature & SIG_HINT_MASK) != 0L || signatureRedstoneSignals(packedSignature) > 0;
    }

    private static boolean containsCarriage(List<Block> blocks) {
        for (Block block : blocks) {
            if (CARRIAGE_BLOCKS.contains(block.getType())) {
                return true;
            }
        }
        return false;
    }

    private void maintenance() {
        runMaintenance(false);
    }

    private void maintenanceFull() {
        runMaintenance(true);
    }

    private void runMaintenance(boolean fullSweep) {
        var scheduler = plugin.getSchedulerAdapter();
        if (scheduler != null && scheduler.isFolia()) {
            return;
        }
        if (!isPrimaryServerThread()) {
            return;
        }
        try {
            Settings cfg = settings;
            if (cfg == null || stopped || runtimeDisabled || !cfg.enabled) {
                return;
            }
            long now = System.nanoTime();

            Iterator<Map.Entry<UUID, PlayerState>> playersIterator = players.entrySet().iterator();
            while (playersIterator.hasNext()) {
                PlayerState state = playersIterator.next().getValue();
                state.trim(now, cfg.playerStateTtlNanos);
                if (now - state.lastActionNanos > cfg.playerStateTtlNanos) {
                    playersIterator.remove();
                }
            }

            Iterator<Map.Entry<UUID, WorldState>> worldIterator = worlds.entrySet().iterator();
            while (worldIterator.hasNext()) {
                Map.Entry<UUID, WorldState> entry = worldIterator.next();
                WorldState state = entry.getValue();
                state.trim(now, cfg, fullSweep);
                if (state.isEmpty(now, fullSweep)) {
                    worldIterator.remove();
                }
            }
        } catch (RuntimeException failure) {
            if (maintenanceWarningLogged.compareAndSet(false, true)) {
                plugin.getLogger().warning("[NoLag] Fluid flood maintenance sweep failed: "
                        + failure.getClass().getSimpleName() + ": " + failure.getMessage());
            }
        }
    }

    private void sendMessageWithCooldown(Player player, PlayerState playerState, long now,
                                         Settings cfg, Component message) {
        if (!cfg.playerMessages) {
            return;
        }
        if (isNotificationOnCooldown(playerState.lastMessageNanos, now, cfg.machineNeutralizeCooldownNanos)) {
            return;
        }
        playerState.lastMessageNanos = now;
        player.sendMessage(message);
    }

    private void sendMessageByTrack(MachineTrack machine, long now, Settings cfg, Component message) {
        if (!cfg.playerMessages || machine.ownerId == null) {
            return;
        }
        Player player = plugin.getServer().getPlayer(machine.ownerId);
        if (player == null) {
            return;
        }
        PlayerState playerState = players.computeIfAbsent(machine.ownerId, ignored -> new PlayerState());
        sendMessageWithCooldown(player, playerState, now, cfg, message);
    }

    private static long packChunk(int x, int z) {
        return ((long) x << 32) ^ (z & 0xFFFFFFFFL);
    }

    private static long packBlock(int x, int y, int z) {
        long px = ((long) x & 0x3FFFFFFL) << 38;
        long pz = ((long) z & 0x3FFFFFFL) << 12;
        long py = (y + 2048L) & 0xFFFL;
        return px | pz | py;
    }

    private static long packCluster(int x, int y, int z) {
        return packBlock(x >> 3, y >> 3, z >> 3);
    }

    private static int mix64ToInt(long value) {
        value ^= value >>> 33;
        value *= 0xff51afd7ed558ccdL;
        value ^= value >>> 33;
        value *= 0xc4ceb9fe1a85ec53L;
        value ^= value >>> 33;
        return (int) value;
    }

    private enum ZoneState {
        NONE,
        WATCHED,
        EMERGENCY
    }

    static final class LongTimestampTable {
        private final long[] keys;
        private final long[] values;
        private final boolean[] used;
        private final int mask;
        private final int maxEntries;
        private int size;
        private int insertCounter;

        LongTimestampTable(int maxEntries) {
            this.maxEntries = Math.max(16, maxEntries);
            int target = this.maxEntries * 2;
            int capacity = 64;
            while (capacity < target) {
                capacity <<= 1;
            }
            this.keys = new long[capacity];
            this.values = new long[capacity];
            this.used = new boolean[capacity];
            this.mask = capacity - 1;
        }

        long getOrDefault(long key, long defaultValue) {
            int slot = findSlot(key);
            return used[slot] ? values[slot] : defaultValue;
        }

        void put(long key, long timestampNanos, long nowNanos, long cooldownNanos) {
            int slot = findSlot(key);
            if (used[slot]) {
                values[slot] = timestampNanos;
                return;
            }
            if (size >= maxEntries) {
                if ((++insertCounter & 31) == 0) {
                    removeExpired(nowNanos, cooldownNanos);
                }
                if (size >= maxEntries) {
                    evictOldest();
                }
                slot = findSlot(key);
            }
            used[slot] = true;
            keys[slot] = key;
            values[slot] = timestampNanos;
            size++;
        }

        void removeExpired(long nowNanos, long cooldownNanos) {
            if (size == 0) {
                return;
            }
            int i = 0;
            while (i < keys.length) {
                if (!used[i]) {
                    i++;
                    continue;
                }
                if (nowNanos - values[i] >= cooldownNanos) {
                    removeAt(i);
                    if (!used[i]) {
                        i++;
                    }
                } else {
                    i++;
                }
            }
        }

        int size() {
            return size;
        }

        boolean isEmpty() {
            return size == 0;
        }

        private void evictOldest() {
            int oldestSlot = -1;
            long oldestVal = Long.MAX_VALUE;
            int start = (insertCounter * 17) & mask;
            int samples = 0;
            for (int i = 0; i < keys.length && samples < 16; i++) {
                int slot = (start + i) & mask;
                if (!used[slot]) {
                    continue;
                }
                samples++;
                if (values[slot] < oldestVal) {
                    oldestVal = values[slot];
                    oldestSlot = slot;
                }
            }
            if (oldestSlot >= 0) {
                removeAt(oldestSlot);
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
                    values[hole] = values[next];
                    hole = next;
                }
                next = (next + 1) & mask;
            }
            used[hole] = false;
            size--;
        }
    }

    static final class LongDispenserTable {
        private static final int INITIAL_CAPACITY = 32;
        private static final int MAX_TABLE_CAPACITY = 1 << 16;

        private long[] keys = new long[INITIAL_CAPACITY];
        private DispenserTrack[] values = new DispenserTrack[INITIAL_CAPACITY];
        private boolean[] used = new boolean[INITIAL_CAPACITY];
        private int mask = INITIAL_CAPACITY - 1;
        private int size;

        DispenserTrack getOrCreate(long key, long nowNanos, int maxEntries, long ttlNanos) {
            int boundedMax = Math.max(16, maxEntries);
            int slot = findSlot(key);
            if (used[slot]) {
                DispenserTrack existing = values[slot];
                existing.lastAccessNanos = nowNanos;
                return existing;
            }
            if (size >= boundedMax) {
                removeExpired(nowNanos, ttlNanos);
                slot = findSlot(key);
            }
            DispenserTrack reusable = null;
            if (size >= boundedMax) {
                reusable = evictOldestAccess();
                if (reusable != null) {
                    reusable.reset(nowNanos);
                }
                slot = findSlot(key);
            }
            if ((size + 1) * 10 >= keys.length * 7 && keys.length < MAX_TABLE_CAPACITY) {
                resize(keys.length << 1);
                slot = findSlot(key);
            }
            DispenserTrack created = reusable != null ? reusable : new DispenserTrack(nowNanos);
            used[slot] = true;
            keys[slot] = key;
            values[slot] = created;
            size++;
            return created;
        }

        DispenserTrack getIfPresent(long key) {
            int slot = findSlot(key);
            return used[slot] ? values[slot] : null;
        }

        void removeExpired(long nowNanos, long ttlNanos) {
            if (size == 0) {
                return;
            }
            int i = 0;
            while (i < keys.length) {
                if (!used[i]) {
                    i++;
                    continue;
                }
                if (nowNanos - values[i].lastAccessNanos > ttlNanos) {
                    removeAt(i);
                    if (!used[i]) {
                        i++;
                    }
                } else {
                    i++;
                }
            }
        }

        void trimTo(int maxEntries) {
            int bounded = Math.max(16, maxEntries);
            while (size > bounded) {
                if (evictOldestAccess() == null) {
                    break;
                }
            }
        }

        int size() {
            return size;
        }

        boolean isEmpty() {
            return size == 0;
        }

        private DispenserTrack evictOldestAccess() {
            int oldestSlot = -1;
            long oldestAccess = Long.MAX_VALUE;
            for (int i = 0; i < keys.length; i++) {
                if (!used[i]) {
                    continue;
                }
                long access = values[i].lastAccessNanos;
                if (access < oldestAccess) {
                    oldestAccess = access;
                    oldestSlot = i;
                }
            }
            if (oldestSlot < 0) {
                return null;
            }
            DispenserTrack evicted = values[oldestSlot];
            removeAt(oldestSlot);
            return evicted;
        }

        private void resize(int newCapacity) {
            long[] oldKeys = keys;
            DispenserTrack[] oldValues = values;
            boolean[] oldUsed = used;

            keys = new long[newCapacity];
            values = new DispenserTrack[newCapacity];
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
                values[slot] = oldValues[i];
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
                    values[hole] = values[next];
                    hole = next;
                }
                next = (next + 1) & mask;
            }
            used[hole] = false;
            values[hole] = null;
            size--;
        }
    }

    static final class WorldState {
        private final LongDispenserTable dispenserTracks = new LongDispenserTable();
        private final LongTimestampTable trackInspectionTimestamps = new LongTimestampTable(MAX_PISTON_INSPECTIONS_PER_WORLD);
        private final List<MachineTrack> machineTracks = new ArrayList<>(8);
        private ChunkExpirySet emergencies;
        private ChunkExpirySet watches;
        private int flowCellLimit;
        private FluidFlowCellTable flowCells;
        volatile int liveZoneHint;
        volatile int cachedLiveZones;

        WorldState(Settings cfg) {
            this(cfg.maxEmergencyZoneChunks, cfg.emergencyMaxLifetimeNanos,
                    cfg.maxWatchZoneChunks, cfg.watchWindowNanos, cfg.maxFlowCellsPerWorld);
        }

        WorldState(int maxEmergencyZoneChunks, long emergencyMaxLifetimeNanos,
                   int maxWatchZoneChunks, long watchWindowNanos, int maxFlowCellsPerWorld) {
            this.emergencies = new ChunkExpirySet(maxEmergencyZoneChunks, emergencyMaxLifetimeNanos, true);
            this.watches = new ChunkExpirySet(maxWatchZoneChunks, watchWindowNanos, false);
            this.flowCellLimit = maxFlowCellsPerWorld;
        }

        FluidFlowCellTable.FlowCell getFlowCell(long key, int maxCells) {
            if (flowCells == null) {
                flowCells = new FluidFlowCellTable(Math.max(flowCellLimit, maxCells));
            }
            return flowCells.getOrCreate(key, maxCells);
        }

        DispenserTrack getOrCreateDispenserTrack(long key, long nowNanos, int maxEntries, long ttlNanos) {
            return dispenserTracks.getOrCreate(key, nowNanos, maxEntries, ttlNanos);
        }

        boolean shouldSkipTrackInspection(long trackId, long nowNanos, long cooldownNanos) {
            long last = trackInspectionTimestamps.getOrDefault(trackId, Long.MIN_VALUE);
            return shouldSkipCachedInspection(last, nowNanos, cooldownNanos);
        }

        void recordTrackInspection(long trackId, long nowNanos, long cooldownNanos) {
            trackInspectionTimestamps.put(trackId, nowNanos, nowNanos, cooldownNanos);
        }

        MachineTrack findOrCreateTrack(int x, int y, int z, BlockFace direction, int sigMask,
                                       long now, int radiusBlocks, long trackTtlNanos, int maxTracks) {
            return findOrCreateTrack(x, y, z, direction, sigMask, null,
                    now, radiusBlocks, trackTtlNanos, maxTracks);
        }

        MachineTrack findOrCreateTrack(int x, int y, int z, BlockFace direction, int sigMask,
                                       List<Block> movedBlocks, long now, int radiusBlocks,
                                       long trackTtlNanos, int maxTracks) {
            MachineTrack best = null;
            double bestDistance = Double.MAX_VALUE;
            int bestTiePenalty = Integer.MAX_VALUE;
            double maxDistance = (double) radiusBlocks * radiusBlocks;
            for (MachineTrack track : machineTracks) {
                if (now - track.lastActivityNanos() > trackTtlNanos) {
                    continue;
                }
                if (track.x == x && track.y == y && track.z == z) {
                    return track;
                }
                double distance = track.distanceSquared(x, y, z);
                if (distance > maxDistance) {
                    continue;
                }
                if (!isCompatibleTrackCandidate(track, x, y, z, direction, sigMask, movedBlocks)) {
                    continue;
                }
                int tiePenalty = (track.lastDirection == direction ? 0 : 1)
                        + ((track.recentSignatureMask() & sigMask) == sigMask ? 0 : 1);
                if (distance < bestDistance - 1e-6D
                        || (Math.abs(distance - bestDistance) <= 1e-6D && tiePenalty < bestTiePenalty)) {
                    bestDistance = distance;
                    bestTiePenalty = tiePenalty;
                    best = track;
                }
            }
            if (best != null) {
                return best;
            }

            if (machineTracks.size() >= maxTracks) {
                MachineTrack oldest = machineTracks.get(0);
                for (MachineTrack track : machineTracks) {
                    if (track.lastActivityNanos() < oldest.lastActivityNanos()) {
                        oldest = track;
                    }
                }
                machineTracks.remove(oldest);
            }

            MachineTrack track = new MachineTrack(x, y, z, direction, sigMask, now);
            machineTracks.add(track);
            return track;
        }

        private static boolean isCompatibleTrackCandidate(MachineTrack track, int x, int y, int z,
                                                            BlockFace direction, int sigMask,
                                                            List<Block> movedBlocks) {
            if (direction != track.lastDirection && direction != track.lastDirection.getOppositeFace()) {
                return false;
            }
            int recentSig = track.recentSignatureMask();
            if (recentSig != 0 && sigMask != 0 && (recentSig & sigMask) == 0) {
                return false;
            }
            int dx = x - track.x;
            int dy = y - track.y;
            int dz = z - track.z;
            int perpendicularDistSq;
            if (direction.getModX() != 0) {
                perpendicularDistSq = dy * dy + dz * dz;
            } else if (direction.getModZ() != 0) {
                perpendicularDistSq = dx * dx + dy * dy;
            } else {
                perpendicularDistSq = dx * dx + dz * dz;
            }
            if (perpendicularDistSq <= 4) {
                return true;
            }
            if (movedBlocks != null) {
                for (Block moved : movedBlocks) {
                    if (track.distanceSquared(moved.getX(), moved.getY(), moved.getZ()) <= 9.0D) {
                        return true;
                    }
                }
            }
            return false;
        }

        MachineTrack findNearestMachine(int x, int y, int z, int radiusBlocks, long now, long ttlNanos) {
            MachineTrack best = null;
            double bestDistance = Double.MAX_VALUE;
            double maxDistance = (double) radiusBlocks * radiusBlocks;
            for (MachineTrack track : machineTracks) {
                if (now - track.lastActivityNanos() > ttlNanos) {
                    continue;
                }
                double distance = track.distanceSquared(x, y, z);
                if (distance <= maxDistance && distance < bestDistance) {
                    best = track;
                    bestDistance = distance;
                }
            }
            return best;
        }

        void addWatchSquare(int chunkX, int chunkZ, int radius, long now, long untilNanos) {
            int safeRadius = Math.max(0, Math.min(radius, 8));
            for (int dx = -safeRadius; dx <= safeRadius; dx++) {
                for (int dz = -safeRadius; dz <= safeRadius; dz++) {
                    watches.put(packChunk(chunkX + dx, chunkZ + dz), now, untilNanos);
                }
            }
            refreshZoneCountersFast(now);
        }

        void addEmergencyCluster(int blockX, int blockY, int blockZ, int radius, long now, long untilNanos) {
            int safeRadius = Math.max(0, Math.min(radius, 4));
            int verticalRadius = Math.min(1, safeRadius);
            int cx = blockX >> 3;
            int cy = blockY >> 3;
            int cz = blockZ >> 3;
            for (int dx = -safeRadius; dx <= safeRadius; dx++) {
                for (int dy = -verticalRadius; dy <= verticalRadius; dy++) {
                    for (int dz = -safeRadius; dz <= safeRadius; dz++) {
                        emergencies.put(packBlock(cx + dx, cy + dy, cz + dz), now, untilNanos);
                    }
                }
            }
            refreshZoneCountersFast(now);
        }

        ZoneState checkZones(int sourceX, int sourceY, int sourceZ,
                             int targetX, int targetY, int targetZ, long now) {
            if (liveZoneHint == 0) {
                return ZoneState.NONE;
            }
            if (liveZonesFast(now) == 0) {
                cachedLiveZones = 0;
                liveZoneHint = 0;
                return ZoneState.NONE;
            }
            long sourceCluster = packCluster(sourceX, sourceY, sourceZ);
            long targetCluster = packCluster(targetX, targetY, targetZ);
            if (emergencies.contains(sourceCluster, now)
                    || (targetCluster != sourceCluster && emergencies.contains(targetCluster, now))) {
                return ZoneState.EMERGENCY;
            }
            long sourceChunk = packChunk(sourceX >> 4, sourceZ >> 4);
            long targetChunk = packChunk(targetX >> 4, targetZ >> 4);
            if (watches.contains(sourceChunk, now)
                    || (targetChunk != sourceChunk && watches.contains(targetChunk, now))) {
                return ZoneState.WATCHED;
            }
            return ZoneState.NONE;
        }

        int liveZonesFast(long now) {
            return emergencies.liveCountFast(now) + watches.liveCountFast(now);
        }

        private void refreshZoneCountersFast(long now) {
            int total = liveZonesFast(now);
            cachedLiveZones = total;
            liveZoneHint = total;
        }

        int entryCount(long now) {
            int liveZones = emergencies.liveCount(now) + watches.liveCount(now);
            cachedLiveZones = liveZones;
            liveZoneHint = liveZones;
            int total = liveZones
                    + dispenserTracks.size()
                    + trackInspectionTimestamps.size()
                    + machineTracks.size();
            if (flowCells != null) {
                total += flowCells.size;
            }
            return total;
        }

        void trim(long now, Settings cfg, boolean fullSweep) {
            emergencies = emergencies.reconfigure(cfg.maxEmergencyZoneChunks, cfg.emergencyMaxLifetimeNanos, now);
            watches = watches.reconfigure(cfg.maxWatchZoneChunks, cfg.watchWindowNanos, now);
            if (fullSweep) {
                emergencies.sweepExpiredStep(now, emergencies.capacity());
                watches.sweepExpiredStep(now, watches.capacity());
            } else {
                emergencies.sweepExpiredStep(now, Math.max(16, (emergencies.capacity() + 3) / 4));
                watches.sweepExpiredStep(now, Math.max(16, (watches.capacity() + 3) / 4));
            }
            refreshZoneCountersFast(now);

            if (flowCells != null) {
                if (fullSweep) {
                    flowCells.trimExpired(now, cfg.flowCellTtlNanos);
                } else {
                    flowCells.trimExpiredStep(now, cfg.flowCellTtlNanos, Math.max(16, (flowCells.capacity() + 3) / 4));
                }
                if (cfg.maxFlowCellsPerWorld != flowCellLimit) {
                    flowCells = flowCells.resized(cfg.maxFlowCellsPerWorld);
                    flowCellLimit = cfg.maxFlowCellsPerWorld;
                } else {
                    flowCells.trimTo(cfg.maxFlowCellsPerWorld);
                }
            } else {
                flowCellLimit = cfg.maxFlowCellsPerWorld;
            }

            dispenserTracks.removeExpired(now, cfg.dispenserTtlNanos);
            dispenserTracks.trimTo(cfg.maxDispenserTracks);
            trackInspectionTimestamps.removeExpired(now, cfg.pistonInspectionCooldownNanos);
            machineTracks.removeIf(track -> now - track.lastActivityNanos() > cfg.machineTrackTtlNanos);
        }

        boolean isEmpty(long now, boolean fullSweep) {
            int live = fullSweep ? (emergencies.liveCount(now) + watches.liveCount(now)) : liveZonesFast(now);
            return live == 0
                    && (flowCells == null || flowCells.size == 0)
                    && dispenserTracks.isEmpty()
                    && trackInspectionTimestamps.isEmpty()
                    && machineTracks.isEmpty();
        }
    }

    static final class MachineTrack {
        private static final int SIGNATURE_RING_SIZE = 4;

        final long id = NEXT_TRACK_ID.incrementAndGet();
        int x;
        int y;
        int z;
        BlockFace lastDirection;
        private final int[] recentSignatures = new int[SIGNATURE_RING_SIZE];
        private int signatureCursor;
        private int signatureCount;
        UUID ownerId;
        long bypassUntilNanos = Long.MIN_VALUE;
        long ownerBypassCheckedAtNanos = Long.MIN_VALUE;
        boolean cachedOwnerBypass;
        long lastPulseNanos;
        long lastEvidenceNanos = Long.MIN_VALUE;
        long nextInspectionNanos = Long.MIN_VALUE;
        long lastSuppressionNanos = Long.MIN_VALUE;
        int pistonPulses;
        int stickySignals;
        int observerSignals;
        int carriageSignals;
        int fluidSignals;
        int iceSignals;
        int dispenserSignals;
        int redstoneSignals;
        int flowBurstSignals;
        int playerSourceSignals;
        int consecutiveDifferentPositions;
        int sameSpotPulses;
        boolean moving;
        boolean hasFluidEvidence;

        MachineTrack(int x, int y, int z, BlockFace direction, int sigMask, long now) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.lastDirection = direction;
            pushSignatureMask(sigMask);
            this.lastPulseNanos = now;
        }

        void assignOwner(UUID newOwnerId) {
            this.ownerId = newOwnerId;
            this.ownerBypassCheckedAtNanos = Long.MIN_VALUE;
            this.cachedOwnerBypass = false;
        }

        void pushSignatureMask(int sigMask) {
            recentSignatures[signatureCursor] = sigMask;
            signatureCursor = (signatureCursor + 1) % SIGNATURE_RING_SIZE;
            if (signatureCount < SIGNATURE_RING_SIZE) {
                signatureCount++;
            }
        }

        int recentSignatureMask() {
            int combined = 0;
            for (int i = 0; i < signatureCount; i++) {
                combined |= recentSignatures[i];
            }
            return combined;
        }

        long lastActivityNanos() {
            return Math.max(lastPulseNanos, lastEvidenceNanos);
        }

        boolean shouldInspect(long now) {
            return nextInspectionNanos == Long.MIN_VALUE || now - nextInspectionNanos >= 0L;
        }

        void observe(int pistonX, int pistonY, int pistonZ, BlockFace direction, int sigMask,
                     MachineSignature signature, boolean carriageMoved, long now, long pulseWindowNanos) {
            observe(pistonX, pistonY, pistonZ, direction, sigMask,
                    packSignature(signature.stickyPiston, signature.slimeOrHoney, signature.fluid,
                            signature.ice, signature.dispenserOrDropper, signature.observer,
                            signature.redstoneSignals),
                    carriageMoved, now, pulseWindowNanos);
        }

        void observe(int pistonX, int pistonY, int pistonZ, BlockFace direction, int sigMask,
                     long packedSignature, boolean carriageMoved, long now, long pulseWindowNanos) {
            if (now - lastActivityNanos() > pulseWindowNanos) {
                pistonPulses = 0;
                stickySignals = 0;
                observerSignals = 0;
                carriageSignals = 0;
                fluidSignals = 0;
                iceSignals = 0;
                dispenserSignals = 0;
                redstoneSignals = 0;
                flowBurstSignals = 0;
                playerSourceSignals = 0;
                consecutiveDifferentPositions = 0;
                sameSpotPulses = 0;
                moving = false;
                hasFluidEvidence = false;
                ownerId = null;
                ownerBypassCheckedAtNanos = Long.MIN_VALUE;
                cachedOwnerBypass = false;
                if (bypassUntilNanos != Long.MIN_VALUE && now - bypassUntilNanos >= 0L) {
                    bypassUntilNanos = Long.MIN_VALUE;
                }
                signatureCount = 0;
                signatureCursor = 0;
                Arrays.fill(recentSignatures, 0);
                lastEvidenceNanos = Long.MIN_VALUE;
            }

            if (pistonPulses > 0) {
                if (pistonX != x || pistonY != y || pistonZ != z) {
                    consecutiveDifferentPositions++;
                    sameSpotPulses = 1;
                } else {
                    sameSpotPulses++;
                    if (sameSpotPulses >= 3) {
                        consecutiveDifferentPositions = 0;
                    }
                }
            } else {
                sameSpotPulses = 1;
            }
            moving = consecutiveDifferentPositions >= 2;

            this.x = pistonX;
            this.y = pistonY;
            this.z = pistonZ;
            this.lastDirection = direction;
            pushSignatureMask(sigMask);
            this.lastPulseNanos = now;
            this.pistonPulses++;

            if ((packedSignature & SIG_STICKY) != 0L) stickySignals++;
            if ((packedSignature & SIG_OBSERVER) != 0L) observerSignals++;
            if ((packedSignature & SIG_SLIME) != 0L || carriageMoved) carriageSignals++;
            if ((packedSignature & SIG_FLUID) != 0L) fluidSignals++;
            if ((packedSignature & SIG_ICE) != 0L) iceSignals++;
            if ((packedSignature & SIG_DISPENSER) != 0L) dispenserSignals++;
            redstoneSignals += Math.min(6, signatureRedstoneSignals(packedSignature));
        }

        void noteFlowBurst(long now) {
            flowBurstSignals++;
            hasFluidEvidence = true;
            lastEvidenceNanos = now;
        }

        void notePlayerSourceBurst(long now) {
            playerSourceSignals++;
            hasFluidEvidence = true;
            lastEvidenceNanos = now;
        }

        void noteIceSource(long now) {
            iceSignals++;
            hasFluidEvidence = true;
            lastEvidenceNanos = now;
        }

        int confidence(Settings cfg) {
            int score = 0;
            if (stickySignals > 0) score += 2;
            if (observerSignals > 0) score += 2;
            if (carriageSignals > 0) score += 2;
            if (fluidSignals > 0) score += 1;
            if (iceSignals > 0) score += 1;
            if (pistonPulses >= cfg.machineMinPulses) score += 2;
            if (moving) score += 3;
            if (flowBurstSignals >= cfg.flowBurstSignalCount) score += 4;
            if (playerSourceSignals >= cfg.playerSourceSignalCount) score += 3;
            if (dispenserSignals > 0 && redstoneSignals > 0) score += 2;
            return Math.min(score, 22);
        }

        boolean isConfirmedForSuppression(Settings cfg) {
            if (pistonPulses < cfg.machineMinPulses || !hasFluidEvidence) {
                return false;
            }
            if (!moving
                    && flowBurstSignals < cfg.flowBurstSignalCount
                    && playerSourceSignals < cfg.playerSourceSignalCount) {
                return false;
            }
            int conf = confidence(cfg);
            if (conf < cfg.machineBreakConfidence) {
                return false;
            }
            if (carriageSignals > 0
                    && stickySignals > 0
                    && (moving || (flowBurstSignals >= cfg.flowBurstSignalCount
                    && playerSourceSignals >= cfg.playerSourceSignalCount))
                    && (observerSignals > 0 || flowBurstSignals > 0 || dispenserSignals > 0)) {
                return true;
            }
            if (carriageSignals > 0
                    && observerSignals > 0
                    && moving
                    && (flowBurstSignals > 0 || iceSignals > 0 || dispenserSignals > 0)) {
                return true;
            }
            return dispenserSignals > 0
                    && observerSignals > 0
                    && redstoneSignals > 0
                    && (moving || (flowBurstSignals >= cfg.flowBurstSignalCount
                    && dispenserSignals >= cfg.machineMinPulses));
        }

        double distanceSquared(int px, int py, int pz) {
            double dx = x - px;
            double dy = y - py;
            double dz = z - pz;
            return dx * dx + dy * dy + dz * dz;
        }
    }

    static final class DispenserTrack {
        final RollingBucketCounter pulses = new RollingBucketCounter(54, 100L * NANO_PER_MILLI);
        long lastAccessNanos;
        long lastTriggeredNanos = Long.MIN_VALUE;
        long nextInspectionNanos = Long.MIN_VALUE;
        boolean confirmed;

        DispenserTrack(long nowNanos) {
            this.lastAccessNanos = nowNanos;
        }

        void reset(long nowNanos) {
            pulses.reset();
            lastAccessNanos = nowNanos;
            lastTriggeredNanos = Long.MIN_VALUE;
            nextInspectionNanos = Long.MIN_VALUE;
            confirmed = false;
        }

        void record(long now) {
            pulses.record(now, 1);
            lastAccessNanos = now;
        }

        int pulses(long now, long windowNanos) {
            return pulses.total(now, windowNanos);
        }
    }

    private static final class PlayerState {
        final RollingBucketCounter sourceBurst = new RollingBucketCounter(44, 250L * NANO_PER_MILLI);
        final ArrayDeque<SourcePoint> points = new ArrayDeque<>(64);
        long lastActionNanos;
        long lastMessageNanos = Long.MIN_VALUE;

        void touch(long now, int x, int y, int z) {
            lastActionNanos = now;
            sourceBurst.record(now, 1);
            points.addLast(new SourcePoint(x, y, z, now));
            while (points.size() > 64) {
                points.pollFirst();
            }
        }

        int sources(long now, long windowNanos) {
            return sourceBurst.total(now, windowNanos);
        }

        int compactSources(long now, long windowNanos, int radius) {
            while (!points.isEmpty() && now - points.peekFirst().timeNanos > windowNanos) {
                points.pollFirst();
            }
            if (points.isEmpty()) {
                return 0;
            }
            SourcePoint newest = points.peekLast();
            int count = 0;
            for (SourcePoint point : points) {
                if (now - point.timeNanos <= windowNanos
                        && Math.abs(point.x - newest.x) <= radius
                        && Math.abs(point.y - newest.y) <= radius
                        && Math.abs(point.z - newest.z) <= radius) {
                    count++;
                }
            }
            return count;
        }

        void trim(long now, long ttlNanos) {
            int limit = points.size();
            int removed = 0;
            while (!points.isEmpty() && removed < limit
                    && now - points.peekFirst().timeNanos > ttlNanos) {
                points.pollFirst();
                removed++;
            }
        }
    }

    record MachineSignature(
            boolean stickyPiston,
            boolean slimeOrHoney,
            boolean fluid,
            boolean ice,
            boolean dispenserOrDropper,
            boolean observer,
            int redstoneSignals
    ) {
    }

    private record SourcePoint(int x, int y, int z, long timeNanos) {
    }

    static final class Settings {
        final boolean enabled;
        final boolean protectFlow;
        final boolean protectIce;
        final boolean protectDispenserFlood;
        final boolean protectFlyingMachineFlood;
        final boolean logViolations;
        final boolean playerMessages;
        final String bypassPermission;
        final Set<String> whitelistedWorlds;
        final Component severeViolationComponent;
        final Component machineNeutralizedComponent;

        final int maxFlowCellsPerWorld;
        final int machineInspectionRadius;
        final int maxInspectionBlocks;
        final int maxDeepInspectionsPerTick;
        final int machineTrackRadiusBlocks;
        final int maxMachineTracks;
        final int maxDispenserTracks;
        final int maxEmergencyZoneChunks;
        final int maxWatchZoneChunks;
        final int machineMinPulses;
        final int machineBreakConfidence;
        final int emergencyChunkRadius;
        final int flowBurstThreshold;
        final int criticalFlowBurstThreshold;
        final int minimumSourceSignals;
        final int playerSourceBurstThreshold;
        final int criticalSourceBurstThreshold;
        final int compactSourceThreshold;
        final int sourceCompactRadiusBlocks;
        final int minimumDispenserRedstoneSignals;
        final int dispenserMaxPulses;
        final int flowBurstSignalCount;
        final int playerSourceSignalCount;

        final long flowAnalysisIntervalNanos;
        final long flowWindowNanos;
        final long flowCellTtlNanos;
        final long machinePulseWindowNanos;
        final long pistonInspectionCooldownNanos;
        final long machineInspectionCooldownNanos;
        final long machineTrackTtlNanos;
        final long machineNeutralizeCooldownNanos;
        final long emergencyThrottleNanos;
        final long emergencyMaxLifetimeNanos;
        final long watchWindowNanos;
        final long sourceWindowNanos;
        final long dispenserWindowNanos;
        final long dispenserTtlNanos;
        final long playerStateTtlNanos;

        Settings(NoLag plugin) {
            String base = "features.fluid-flood-protection.";
            var cfg = plugin.getConfig();

            enabled = cfg.getBoolean(base + "enabled", true);
            protectFlow = cfg.getBoolean(base + "protect-flow", true);
            protectIce = cfg.getBoolean(base + "protect-ice", true);
            protectDispenserFlood = cfg.getBoolean(base + "protect-dispenser-flood", true);
            protectFlyingMachineFlood = cfg.getBoolean(base + "protect-flying-machine-flood", true);
            logViolations = cfg.getBoolean(base + "log-violations", false);
            playerMessages = cfg.getBoolean(base + "player-messages", true);
            bypassPermission = cfg.getString(base + "bypass-permission", "nolag.flood.bypass");

            Set<String> worldSet = new HashSet<>();
            for (String worldName : cfg.getStringList(base + "whitelisted-worlds")) {
                if (worldName != null && !worldName.isBlank()) {
                    worldSet.add(worldName.trim().toLowerCase(Locale.ROOT));
                }
            }
            whitelistedWorlds = Set.copyOf(worldSet);

            String prefixRaw = cfg.getString("messages.prefix", Chat.DEFAULT_PREFIX);
            Component prefixComponent = deserializeSafely(prefixRaw == null || prefixRaw.isEmpty()
                    ? Chat.DEFAULT_PREFIX : prefixRaw);
            severeViolationComponent = prefixComponent.append(deserializeSafely(
                    cfg.getString("messages.flood.severe-violation", "&cSuspicious fluid activity was blocked.")));
            machineNeutralizedComponent = prefixComponent.append(deserializeSafely(
                    cfg.getString("messages.flood.machine-neutralized", "&cSuspicious fluid activity was temporarily restricted.")));

            maxFlowCellsPerWorld = clamp(cfg.getInt(base + "max-flow-cells-per-world", 128), 16, 512);
            machineInspectionRadius = clamp(cfg.getInt(base + "machine-inspection-radius", 2), 1, 4);
            maxInspectionBlocks = clamp(cfg.getInt(base + "max-inspection-blocks", 96), 32, 256);
            maxDeepInspectionsPerTick = clamp(cfg.getInt(base + "max-deep-inspections-per-tick", 4), 1, 32);
            machineTrackRadiusBlocks = clamp(cfg.getInt(base + "machine-track-radius", 10), 4, 16);
            maxMachineTracks = clamp(cfg.getInt(base + "max-machine-tracks", 48), 8, 128);
            maxDispenserTracks = clamp(cfg.getInt(base + "max-dispenser-tracks", 4096), 64, 16384);
            maxEmergencyZoneChunks = clamp(cfg.getInt(base + "max-emergency-zone-chunks", 1024), 64, 8192);
            maxWatchZoneChunks = clamp(cfg.getInt(base + "max-watch-zone-chunks", 2048), 64, 16384);
            machineMinPulses = clamp(cfg.getInt(base + "machine-min-pulses", 3), 2, 8);
            machineBreakConfidence = clamp(cfg.getInt(base + "machine-break-confidence", 16), 10, 22);
            emergencyChunkRadius = clamp(cfg.getInt(base + "emergency-chunk-radius", 1), 0, 2);
            flowBurstThreshold = clamp(cfg.getInt(base + "flow-burst-threshold", 128), 16, 512);
            criticalFlowBurstThreshold = Math.max(flowBurstThreshold,
                    clamp(cfg.getInt(base + "critical-flow-burst-threshold", 256), 32, 1024));
            minimumSourceSignals = clamp(cfg.getInt(base + "minimum-source-signals", 16), 2, 128);
            playerSourceBurstThreshold = clamp(cfg.getInt(base + "player-source-burst-threshold", 12), 4, 64);
            criticalSourceBurstThreshold = Math.max(playerSourceBurstThreshold,
                    clamp(cfg.getInt(base + "critical-source-burst-threshold", 20), 6, 96));
            compactSourceThreshold = clamp(cfg.getInt(base + "compact-source-threshold", 8), 3, 32);
            sourceCompactRadiusBlocks = clamp(cfg.getInt(base + "source-compact-radius-blocks", 4), 2, 8);
            minimumDispenserRedstoneSignals = clamp(cfg.getInt(base + "minimum-dispenser-redstone-signals", 1), 1, 8);
            dispenserMaxPulses = clamp(cfg.getInt(base + "dispenser-max-pulses", 10), 6, 32);
            flowBurstSignalCount = clamp(cfg.getInt(base + "flow-burst-signal-count", 4), 1, 16);
            playerSourceSignalCount = clamp(cfg.getInt(base + "player-source-signal-count", 2), 1, 16);

            flowAnalysisIntervalNanos = millis(cfg.getLong(base + "flow-analysis-interval-ms", 200L), 50L, 1_000L);
            flowWindowNanos = millis(cfg.getLong(base + "flow-window-ms", 1_000L), 250L, 5_000L);
            flowCellTtlNanos = millis(cfg.getLong(base + "flow-cell-ttl-ms", 6_000L), 1_000L, 30_000L);
            machinePulseWindowNanos = millis(cfg.getLong(base + "machine-pulse-window-ms", 1_800L), 500L, 5_000L);
            pistonInspectionCooldownNanos = millis(cfg.getLong(base + "piston-inspection-cooldown-ms", 1_500L), 100L, 5_000L);
            machineInspectionCooldownNanos = millis(cfg.getLong(base + "machine-inspection-cooldown-ms", 250L), 50L, 1_000L);
            machineTrackTtlNanos = millis(cfg.getLong(base + "machine-track-ttl-ms", 4_000L), 1_000L, 15_000L);
            machineNeutralizeCooldownNanos = millis(cfg.getLong(base + "machine-neutralize-cooldown-ms", 5_000L), 1_000L, 30_000L);
            emergencyThrottleNanos = millis(cfg.getLong(base + "emergency-throttle-ms", 3_500L), 500L, 15_000L);
            emergencyMaxLifetimeNanos = millis(cfg.getLong(base + "emergency-max-duration-ms", 14_000L),
                    emergencyThrottleNanos / NANO_PER_MILLI, 60_000L);
            watchWindowNanos = millis(cfg.getLong(base + "watch-window-ms", 6_000L), 1_000L, 30_000L);
            sourceWindowNanos = millis(cfg.getLong(base + "source-window-ms", 2_500L), 500L, 10_000L);
            dispenserWindowNanos = millis(cfg.getLong(base + "dispenser-window-ms", 1_200L), 250L, 5_000L);
            dispenserTtlNanos = millis(cfg.getLong(base + "dispenser-ttl-ms", 10_000L), 2_000L, 60_000L);
            playerStateTtlNanos = millis(cfg.getLong(base + "player-state-expire-ms", 90_000L), 10_000L, 600_000L);
        }

        Settings(int machineMinPulses, int machineBreakConfidence, int flowBurstSignalCount,
                 int playerSourceSignalCount, int flowBurstThreshold, int criticalFlowBurstThreshold,
                 int minimumSourceSignals) {
            this.enabled = true;
            this.protectFlow = true;
            this.protectIce = true;
            this.protectDispenserFlood = true;
            this.protectFlyingMachineFlood = true;
            this.logViolations = false;
            this.playerMessages = false;
            this.bypassPermission = "nolag.flood.bypass";
            this.whitelistedWorlds = Set.of();
            this.severeViolationComponent = Component.empty();
            this.machineNeutralizedComponent = Component.empty();
            this.maxFlowCellsPerWorld = 128;
            this.machineInspectionRadius = 2;
            this.maxInspectionBlocks = 96;
            this.maxDeepInspectionsPerTick = 4;
            this.machineTrackRadiusBlocks = 10;
            this.maxMachineTracks = 48;
            this.maxDispenserTracks = 4096;
            this.maxEmergencyZoneChunks = 1024;
            this.maxWatchZoneChunks = 2048;
            this.machineMinPulses = machineMinPulses;
            this.machineBreakConfidence = machineBreakConfidence;
            this.emergencyChunkRadius = 1;
            this.flowBurstThreshold = flowBurstThreshold;
            this.criticalFlowBurstThreshold = criticalFlowBurstThreshold;
            this.minimumSourceSignals = minimumSourceSignals;
            this.playerSourceBurstThreshold = 12;
            this.criticalSourceBurstThreshold = 20;
            this.compactSourceThreshold = 8;
            this.sourceCompactRadiusBlocks = 4;
            this.minimumDispenserRedstoneSignals = 1;
            this.dispenserMaxPulses = 10;
            this.flowBurstSignalCount = flowBurstSignalCount;
            this.playerSourceSignalCount = playerSourceSignalCount;
            this.flowAnalysisIntervalNanos = 200L * NANO_PER_MILLI;
            this.flowWindowNanos = 1_000L * NANO_PER_MILLI;
            this.flowCellTtlNanos = 6_000L * NANO_PER_MILLI;
            this.machinePulseWindowNanos = 1_800L * NANO_PER_MILLI;
            this.pistonInspectionCooldownNanos = 1_500L * NANO_PER_MILLI;
            this.machineInspectionCooldownNanos = 250L * NANO_PER_MILLI;
            this.machineTrackTtlNanos = 4_000L * NANO_PER_MILLI;
            this.machineNeutralizeCooldownNanos = 5_000L * NANO_PER_MILLI;
            this.emergencyThrottleNanos = 3_500L * NANO_PER_MILLI;
            this.emergencyMaxLifetimeNanos = 14_000L * NANO_PER_MILLI;
            this.watchWindowNanos = 6_000L * NANO_PER_MILLI;
            this.sourceWindowNanos = 2_500L * NANO_PER_MILLI;
            this.dispenserWindowNanos = 1_200L * NANO_PER_MILLI;
            this.dispenserTtlNanos = 10_000L * NANO_PER_MILLI;
            this.playerStateTtlNanos = 90_000L * NANO_PER_MILLI;
        }

        static Settings load(NoLag plugin) {
            return new Settings(plugin);
        }

        private static Component deserializeSafely(String raw) {
            try {
                return AdventureText.deserialize(raw);
            } catch (RuntimeException failure) {
                return Component.text(raw == null ? "" : raw);
            }
        }

        private static long millis(long value, long min, long max) {
            long clamped = Math.max(min, Math.min(max, value));
            return clamped * NANO_PER_MILLI;
        }

        private static int clamp(int value, int min, int max) {
            return Math.max(min, Math.min(max, value));
        }
    }
}
