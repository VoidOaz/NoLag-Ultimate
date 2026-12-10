package me.nolag.modules.flood;

import me.nolag.NoLag;
import me.nolag.commands.Chat;
import me.nolag.platform.SchedulerAdapter.TaskHandle;
import me.nolag.text.AdventureText;
import me.nolag.util.LoadedBlockAccess;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Directional;
import org.bukkit.entity.Player;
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
import org.bukkit.inventory.ItemStack;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/**
 * Detects fluid duplication machines and cancels their future block events.
 *
 * <p>All mutable state is confined to the primary server thread. Folia disables the module at
 * start-up because the correlation state is global, not region-owned.</p>
 */
public final class FluidFloodProtectionModule implements Listener {

    private static final long MAINTENANCE_TICKS = 100L;
    private static final long NANO_PER_MILLI = 1_000_000L;
    private static final int MAX_PISTON_INSPECTIONS_PER_WORLD = 2048;
    private static final BlockFace[] CARDINAL_FACES = {
            BlockFace.NORTH,
            BlockFace.SOUTH,
            BlockFace.EAST,
            BlockFace.WEST,
            BlockFace.UP,
            BlockFace.DOWN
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
    private static final Set<Material> REDSTONE_COMPONENTS = EnumSet.of(
            Material.REDSTONE_BLOCK,
            Material.REDSTONE_TORCH,
            Material.REDSTONE_WALL_TORCH,
            Material.REDSTONE_WIRE,
            Material.REPEATER,
            Material.COMPARATOR,
            Material.OBSERVER,
            Material.PISTON,
            Material.STICKY_PISTON,
            Material.DISPENSER,
            Material.DROPPER,
            Material.HOPPER,
            Material.NOTE_BLOCK,
            Material.TARGET,
            Material.SCULK_SENSOR,
            Material.CALIBRATED_SCULK_SENSOR,
            Material.DAYLIGHT_DETECTOR,
            Material.LEVER,
            Material.TRIPWIRE_HOOK,
            Material.TRIPWIRE,
            Material.REDSTONE_LAMP,
            Material.LECTERN,
            Material.STONE_BUTTON,
            Material.OAK_BUTTON,
            Material.SPRUCE_BUTTON,
            Material.BIRCH_BUTTON,
            Material.JUNGLE_BUTTON,
            Material.ACACIA_BUTTON,
            Material.DARK_OAK_BUTTON,
            Material.MANGROVE_BUTTON,
            Material.CHERRY_BUTTON,
            Material.BAMBOO_BUTTON,
            Material.CRIMSON_BUTTON,
            Material.WARPED_BUTTON,
            Material.POLISHED_BLACKSTONE_BUTTON,
            Material.STONE_PRESSURE_PLATE,
            Material.OAK_PRESSURE_PLATE,
            Material.SPRUCE_PRESSURE_PLATE,
            Material.BIRCH_PRESSURE_PLATE,
            Material.JUNGLE_PRESSURE_PLATE,
            Material.ACACIA_PRESSURE_PLATE,
            Material.DARK_OAK_PRESSURE_PLATE,
            Material.MANGROVE_PRESSURE_PLATE,
            Material.CHERRY_PRESSURE_PLATE,
            Material.BAMBOO_PRESSURE_PLATE,
            Material.CRIMSON_PRESSURE_PLATE,
            Material.WARPED_PRESSURE_PLATE,
            Material.POLISHED_BLACKSTONE_PRESSURE_PLATE,
            Material.LIGHT_WEIGHTED_PRESSURE_PLATE,
            Material.HEAVY_WEIGHTED_PRESSURE_PLATE
    );

    static boolean isRedstoneComponent(Material type) {
        return type != null && REDSTONE_COMPONENTS.contains(type);
    }

    private final NoLag plugin;
    private final Map<UUID, PlayerState> players = new ConcurrentHashMap<>();
    private final Map<UUID, WorldState> worlds = new ConcurrentHashMap<>();
    private final AtomicBoolean legacyWarningLogged = new AtomicBoolean();
    private final LongAdder cancelledFlows = new LongAdder();
    private final LongAdder suppressedMachines = new LongAdder();
    private final LongAdder blockedDispensers = new LongAdder();
    private final LongAdder blockedSources = new LongAdder();
    private final LongAdder deepInspections = new LongAdder();
    private final AtomicBoolean maintenanceWarningLogged = new AtomicBoolean();

    private volatile TaskHandle maintenanceTask;
    private volatile Settings settings;
    private volatile boolean runtimeDisabled = true;

    public FluidFloodProtectionModule(NoLag plugin) {
        this.plugin = plugin;
    }

    public synchronized void start() {
        reload();
    }

    /**
     * Applies the configured settings. Config parsing may run on any thread, but the state
     * mutation is handed to the primary thread so it cannot race with the event handlers.
     */
    public void reload() {
        Settings next = Settings.load(plugin);
        if (needsPrimaryThread()) {
            var scheduler = plugin.getSchedulerAdapter();
            if (scheduler != null) {
                var handle = scheduler.runGlobal(() -> applySettings(next));
                if (handle != null && !handle.isCancelled()) {
                    return;
                }
            }
            // Plugin is shutting down: apply directly as a best effort.
        }
        applySettings(next);
    }

    private synchronized void applySettings(Settings next) {
        this.settings = next;
        var activeScheduler = plugin.getSchedulerAdapter();
        this.runtimeDisabled = activeScheduler != null && activeScheduler.isFolia();
        if (activeScheduler == null && next.enabled) {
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

        if (runtimeDisabled && next.enabled) {
            plugin.getLogger().warning("[NoLag] FluidFloodProtection is disabled on Folia because its flood correlation state is global.");
        }

        if (!next.enabled || runtimeDisabled) {
            stopMaintenanceTask();
            players.clear();
            worlds.clear();
            return;
        }

        for (WorldState state : worlds.values()) {
            state.trim(System.nanoTime(), next);
        }
        startMaintenanceTaskIfNeeded();
    }

    public void stop() {
        if (needsPrimaryThread()) {
            var scheduler = plugin.getSchedulerAdapter();
            if (scheduler != null) {
                var handle = scheduler.runGlobal(this::stopNow);
                if (handle != null && !handle.isCancelled()) {
                    return;
                }
            }
        }
        stopNow();
    }

    private synchronized void stopNow() {
        stopMaintenanceTask();
        players.clear();
        worlds.clear();
    }

    private static boolean needsPrimaryThread() {
        return !Bukkit.isPrimaryThread();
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
        return current != null && current.enabled && !runtimeDisabled;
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
        Settings cfg = settings;
        if (cfg == null) {
            return 0;
        }
        long now = System.nanoTime();
        int total = 0;
        for (WorldState state : worlds.values()) {
            total += state.liveZoneCount(now);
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

    public int trimCaches() {
        Settings cfg = settings;
        if (runtimeDisabled || cfg == null || !cfg.enabled || !Bukkit.isPrimaryThread()) {
            return 0;
        }
        long now = System.nanoTime();
        int before = cacheEntries(now, cfg);
        maintenance();
        int after = cacheEntries(System.nanoTime(), cfg);
        return Math.max(0, before - after);
    }

    private int cacheEntries(long now, Settings cfg) {
        int total = players.size() + worlds.size();
        for (WorldState state : worlds.values()) {
            total += state.entryCount(now, cfg);
        }
        return total;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onFluidFlow(BlockFromToEvent event) {
        Settings cfg = settings;
        if (cfg == null || runtimeDisabled || !cfg.enabled || !cfg.protectFlow) {
            return;
        }

        Block source = event.getBlock();
        Material sourceType = source.getType();
        if (!FLUIDS.contains(sourceType)) {
            return;
        }

        World world = source.getWorld();
        WorldState state = worlds.get(world.getUID());
        if (state == null) {
            return;
        }

        Block target = event.getToBlock();
        int targetChunkX = target.getX() >> 4;
        int targetChunkZ = target.getZ() >> 4;
        int sourceChunkX = source.getX() >> 4;
        int sourceChunkZ = source.getZ() >> 4;

        long now = System.nanoTime();
        ZoneState zones = state.checkZones(sourceChunkX, sourceChunkZ, targetChunkX, targetChunkZ, now);
        if (zones == ZoneState.NONE) {
            return;
        }
        if (zones == ZoneState.EMERGENCY) {
            event.setCancelled(true);
            cancelledFlows.increment();
            return;
        }

        FluidFlowCellTable.FlowCell cell = state.getFlowCell(
                packChunk(targetChunkX, targetChunkZ), cfg.maxFlowCellsPerWorld);
        cell.record(now);
        if (cell.nextAnalysisNanos != Long.MIN_VALUE
                && now - cell.nextAnalysisNanos < 0L) {
            return;
        }

        cell.nextAnalysisNanos = now + cfg.flowAnalysisIntervalNanos;
        int burst = cell.burstCount(now, cfg.flowWindowNanos);
        if (burst < cfg.flowBurstThreshold) {
            return;
        }

        MachineTrack machine = state.findNearestMachine(target.getX(), target.getY(), target.getZ(),
                cfg.machineTrackRadiusBlocks, now, cfg.machineTrackTtlNanos);
        if (machine != null) {
            machine.noteFlowBurst(burst);
            if (machine.isConfirmedForSuppression(cfg)) {
                event.setCancelled(true);
                cancelledFlows.increment();
                suppressMachineActivity(world, state, machine, target, now, "confirmed fluid flow burst");
                return;
            }
        }

        if (burst >= cfg.criticalFlowBurstThreshold
                && cell.sourceSignals(now, cfg.sourceWindowNanos) >= cfg.minimumSourceSignals) {
            state.addEmergencySquare(targetChunkX, targetChunkZ, cfg.emergencyChunkRadius,
                    now, now + cfg.emergencyThrottleNanos);
            event.setCancelled(true);
            cancelledFlows.increment();
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        Block piston = event.getBlock();
        BlockFace moveDir = event.getDirection();
        BlockFace facing = resolvePistonFacing(piston, moveDir);
        handlePiston(piston, facing, event.getBlocks(), event);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        Block piston = event.getBlock();
        BlockFace moveDir = event.getDirection();
        BlockFace facing = resolvePistonFacing(piston, moveDir != null ? moveDir.getOppositeFace() : null);
        handlePiston(piston, facing, event.getBlocks(), event);
    }

    private static BlockFace resolvePistonFacing(Block piston, BlockFace fallback) {
        if (piston != null && piston.getBlockData() instanceof Directional directional) {
            return directional.getFacing();
        }
        return fallback;
    }

    private void handlePiston(Block piston, BlockFace direction, List<Block> movedBlocks,
                              org.bukkit.event.Cancellable event) {
        Settings cfg = settings;
        if (cfg == null || runtimeDisabled || !cfg.enabled || !cfg.protectFlyingMachineFlood) {
            return;
        }

        Material pistonType = piston.getType();
        boolean stickyPiston = pistonType == Material.STICKY_PISTON;
        boolean carriage = containsCarriage(movedBlocks);
        if (!stickyPiston && !carriage) {
            return;
        }

        long now = System.nanoTime();
        World world = piston.getWorld();

        // Cheap pre-filter: a piston with no machine-like neighbour can never pass the
        // confirmation gate, so no tracking state is created for it.
        MachineSignature signature = quickInspectMachine(piston, stickyPiston, carriage, movedBlocks);
        if (!hasMachineHint(signature)) {
            return;
        }

        WorldState state = worlds.computeIfAbsent(world.getUID(), ignored -> new WorldState(cfg));
        state.addWatchSquare(piston.getX() >> 4, piston.getZ() >> 4, 1, now, now + cfg.watchWindowNanos);

        MachineTrack track = state.findOrCreateTrack(piston.getX(), piston.getY(), piston.getZ(), now,
                cfg.machineTrackRadiusBlocks, cfg.machineTrackTtlNanos, cfg.maxMachineTracks);
        long pistonKey = packBlock(piston.getX(), piston.getY(), piston.getZ());
        if (track.shouldInspect(now)
                && !state.shouldSkipPistonInspection(pistonKey, now, cfg.pistonInspectionCooldownNanos)) {
            deepInspections.increment();
            signature = inspectMachine(piston, stickyPiston, direction, movedBlocks, cfg.machineInspectionRadius);
            track.nextInspectionNanos = now + cfg.pistonInspectionCooldownNanos;
            state.recordPistonInspection(pistonKey, now, cfg.pistonInspectionCooldownNanos);
        }
        track.observe(piston.getX(), piston.getY(), piston.getZ(), signature, carriage, now,
                cfg.machinePulseWindowNanos);

        if (track.isConfirmedForSuppression(cfg)) {
            event.setCancelled(true);
            suppressMachineActivity(world, state, track, piston, now, "high-confidence moving fluid machine");
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockDispense(BlockDispenseEvent event) {
        Settings cfg = settings;
        if (cfg == null || runtimeDisabled || !cfg.enabled || !cfg.protectDispenserFlood) {
            return;
        }

        ItemStack item = event.getItem();
        if (item == null) {
            return;
        }
        Material type = item.getType();
        if (type != Material.WATER_BUCKET && type != Material.LAVA_BUCKET) {
            return;
        }

        Block dispenser = event.getBlock();
        long now = System.nanoTime();
        World world = dispenser.getWorld();
        WorldState state = worlds.computeIfAbsent(world.getUID(), ignored -> new WorldState(cfg));
        state.addWatchSquare(dispenser.getX() >> 4, dispenser.getZ() >> 4, 1, now, now + cfg.watchWindowNanos);

        long key = packBlock(dispenser.getX(), dispenser.getY(), dispenser.getZ());
        DispenserTrack tracker = state.dispenserTracks.get(key);
        if (tracker == null) {
            if (state.dispenserTracks.size() >= cfg.maxDispenserTracks) {
                state.evictOldestDispenser();
            }
            tracker = new DispenserTrack();
            state.dispenserTracks.put(key, tracker);
        }
        tracker.record(now);

        if (tracker.pulses(now, cfg.dispenserWindowNanos) < cfg.dispenserMaxPulses) {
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
        tracker.nextInspectionNanos = now + cfg.machineInspectionCooldownNanos;
        MachineSignature signature = inspectLocalMachine(dispenser, cfg.machineInspectionRadius);
        if (!signature.dispenserOrDropper || signature.redstoneSignals < cfg.minimumDispenserRedstoneSignals) {
            tracker.confirmed = false;
            return;
        }

        event.setCancelled(true);
        blockedDispensers.increment();
        state.addEmergencySquare(dispenser.getX() >> 4, dispenser.getZ() >> 4,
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
        if (cfg == null || runtimeDisabled || !cfg.enabled) {
            return;
        }

        Material bucket = event.getBucket();
        if (bucket != Material.WATER_BUCKET && bucket != Material.LAVA_BUCKET) {
            return;
        }

        Player player = event.getPlayer();
        if (player.hasPermission(cfg.bypassPermission)) {
            return;
        }

        Block target = event.getBlockClicked();
        BlockFace face = event.getBlockFace();
        if (target == null || face == null) {
            return;
        }
        Block placement = target.getRelative(face);
        if (!sameWorld(player.getWorld(), placement.getWorld())) {
            return;
        }

        long now = System.nanoTime();
        PlayerState playerState = players.computeIfAbsent(player.getUniqueId(),
                ignored -> new PlayerState());
        playerState.touch(now, placement.getX(), placement.getY(), placement.getZ());

        WorldState worldState = worlds.computeIfAbsent(placement.getWorld().getUID(),
                ignored -> new WorldState(cfg));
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
            if (machine.ownerId == null) {
                machine.ownerId = player.getUniqueId();
            }
            machine.notePlayerSourceBurst(sources, now);
            if (machine.isConfirmedForSuppression(cfg)) {
                event.setCancelled(true);
                blockedSources.increment();
                suppressMachineActivity(placement.getWorld(), worldState, machine, placement, now,
                        "confirmed player-driven flood machine");
                return;
            }
        }

        if (playerState.compactSources(now, cfg.sourceWindowNanos, cfg.sourceCompactRadiusBlocks) >= cfg.compactSourceThreshold
                && sources >= cfg.criticalSourceBurstThreshold) {
            event.setCancelled(true);
            blockedSources.increment();
            worldState.addEmergencySquare(placement.getX() >> 4, placement.getZ() >> 4,
                    cfg.emergencyChunkRadius, now, now + cfg.emergencyThrottleNanos);
            sendMessage(player, cfg, cfg.severeViolationComponent);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onIcePlace(BlockPlaceEvent event) {
        Settings cfg = settings;
        if (cfg == null || runtimeDisabled || !cfg.enabled || !cfg.protectIce) {
            return;
        }

        Block block = event.getBlockPlaced();
        Material placedType = block.getType();
        if (!ICE_MATERIALS.contains(placedType)) {
            return;
        }
        if (placedType != Material.ICE && placedType != Material.FROSTED_ICE) {
            // Packed and blue ice never melt, so they cannot become a fluid source.
            return;
        }

        Player player = event.getPlayer();
        if (player.hasPermission(cfg.bypassPermission)) {
            return;
        }

        long now = System.nanoTime();
        WorldState state = worlds.computeIfAbsent(block.getWorld().getUID(), ignored -> new WorldState(cfg));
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
            if (machine.ownerId == null) {
                machine.ownerId = player.getUniqueId();
            }
            machine.noteIceSource(now);
            if (sources >= cfg.playerSourceBurstThreshold) {
                machine.notePlayerSourceBurst(sources, now);
            }
            if (machine.isConfirmedForSuppression(cfg)) {
                event.setCancelled(true);
                blockedSources.increment();
                suppressMachineActivity(block.getWorld(), state, machine, block, now,
                        "confirmed ice flood machine");
                return;
            }
        }

        if (sources >= cfg.playerSourceBurstThreshold
                && playerState.compactSources(now, cfg.sourceWindowNanos, cfg.sourceCompactRadiusBlocks) >= cfg.compactSourceThreshold
                && sources >= cfg.criticalSourceBurstThreshold) {
            event.setCancelled(true);
            blockedSources.increment();
            state.addEmergencySquare(block.getX() >> 4, block.getZ() >> 4,
                    cfg.emergencyChunkRadius, now, now + cfg.emergencyThrottleNanos);
            sendMessage(player, cfg, cfg.severeViolationComponent);
            if (cfg.logViolations) {
                plugin.getLogger().warning("[FloodProtection] Blocked rapid non-machine ice flood burst by "
                        + player.getName() + " at " + block.getWorld().getName()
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
        worlds.remove(event.getWorld().getUID());
    }

    private void suppressMachineActivity(World world, WorldState state, MachineTrack machine,
                                         Block center, long now, String reason) {
        Settings cfg = settings;
        suppressedMachines.increment();

        // The emergency square is extended only when the cooldown allows a new reaction, so the
        // protection always leaves a real gap before the next machine pulse can re-arm it.
        if (isNotificationOnCooldown(machine.lastSuppressionNanos, now, cfg.machineNeutralizeCooldownNanos)) {
            return;
        }
        machine.lastSuppressionNanos = now;

        state.addEmergencySquare(center.getX() >> 4, center.getZ() >> 4, cfg.emergencyChunkRadius,
                now, now + cfg.emergencyThrottleNanos);

        sendMessageByTrack(machine, cfg, cfg.machineNeutralizedComponent);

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

    static boolean shouldSkipCachedInspection(Long lastInspectedNanos, long nowNanos, long cooldownNanos) {
        return lastInspectedNanos != null
                && nowNanos - lastInspectedNanos >= 0L
                && nowNanos - lastInspectedNanos < cooldownNanos;
    }

    private MachineSignature quickInspectMachine(Block piston, boolean sticky, boolean slime,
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
            if (REDSTONE_COMPONENTS.contains(type)) redstone++;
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
                if (REDSTONE_COMPONENTS.contains(type)) redstone++;
            }
        }

        return new MachineSignature(sticky, slime, fluid, ice, dispenser, observer, redstone);
    }

    private MachineSignature inspectMachine(Block piston, boolean initialStickyPiston, BlockFace direction,
                                            List<Block> movedBlocks, int radius) {
        World world = piston.getWorld();
        int minHeight = world.getMinHeight();
        int maxHeight = world.getMaxHeight() - 1;

        InspectionAccumulator acc = new InspectionAccumulator(64);
        acc.stickyPiston = initialStickyPiston;

        int pistonX = piston.getX();
        int pistonY = piston.getY();
        int pistonZ = piston.getZ();
        acc.markVisited(packBlock(pistonX, pistonY, pistonZ));

        for (BlockFace face : CARDINAL_FACES) {
            int nx = pistonX + face.getModX();
            int ny = pistonY + face.getModY();
            int nz = pistonZ + face.getModZ();
            if (ny >= minHeight && ny <= maxHeight) {
                acc.visitWorldBlock(world, nx, ny, nz);
            }
        }

        if (direction != null) {
            int steps = Math.max(2, radius + 1);
            int cx = pistonX;
            int cy = pistonY;
            int cz = pistonZ;
            for (int i = 0; i < steps; i++) {
                cx += direction.getModX();
                cy += direction.getModY();
                cz += direction.getModZ();
                if (cy < minHeight || cy > maxHeight) {
                    break;
                }
                acc.visitWorldBlock(world, cx, cy, cz);
            }
        }

        for (Block moved : movedBlocks) {
            int bx = moved.getX();
            int by = moved.getY();
            int bz = moved.getZ();
            acc.visitLoadedBlock(moved);
            if (!acc.hasVisitCapacity()) {
                break;
            }
            for (BlockFace face : CARDINAL_FACES) {
                int nx = bx + face.getModX();
                int ny = by + face.getModY();
                int nz = bz + face.getModZ();
                if (ny >= minHeight && ny <= maxHeight && acc.hasVisitCapacity()) {
                    acc.visitWorldBlock(world, nx, ny, nz);
                }
            }
        }

        return acc.toSignature();
    }

    private MachineSignature inspectLocalMachine(Block center, int radius) {
        World world = center.getWorld();
        int minHeight = world.getMinHeight();
        int maxHeight = world.getMaxHeight() - 1;
        int centerX = center.getX();
        int centerY = center.getY();
        int centerZ = center.getZ();

        InspectionAccumulator acc = new InspectionAccumulator(48);
        acc.visitWorldBlock(world, centerX, centerY, centerZ);

        int axialSteps = Math.max(1, Math.min(2, radius));
        for (BlockFace face : CARDINAL_FACES) {
            int cx = centerX;
            int cy = centerY;
            int cz = centerZ;
            for (int step = 0; step < axialSteps; step++) {
                cx += face.getModX();
                cy += face.getModY();
                cz += face.getModZ();
                if (cy < minHeight || cy > maxHeight) {
                    break;
                }
                acc.visitWorldBlock(world, cx, cy, cz);
            }
        }

        int qcY = centerY + 1;
        if (qcY >= minHeight && qcY <= maxHeight) {
            for (BlockFace face : CARDINAL_FACES) {
                int nx = centerX + face.getModX();
                int ny = qcY + face.getModY();
                int nz = centerZ + face.getModZ();
                if (ny >= minHeight && ny <= maxHeight) {
                    acc.visitWorldBlock(world, nx, ny, nz);
                }
            }
        }

        return acc.toSignature();
    }

    private static final class InspectionAccumulator {
        private final long[] visitedCoords;
        private final boolean[] occupied;
        private final int mask;
        private int visitedCount;
        boolean stickyPiston;
        boolean slimeOrHoney;
        boolean fluid;
        boolean ice;
        boolean dispenser;
        boolean observer;
        int redstoneSignals;

        InspectionAccumulator(int maxVisited) {
            int capacity = 32;
            int target = Math.max(32, maxVisited * 2);
            while (capacity < target) {
                capacity <<= 1;
            }
            this.visitedCoords = new long[capacity];
            this.occupied = new boolean[capacity];
            this.mask = capacity - 1;
        }

        boolean hasVisitCapacity() {
            return visitedCount < visitedCoords.length / 2;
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
            if (REDSTONE_COMPONENTS.contains(type)) {
                redstoneSignals++;
            }
        }

        MachineSignature toSignature() {
            return new MachineSignature(stickyPiston, slimeOrHoney, fluid, ice,
                    dispenser, observer, redstoneSignals);
        }
    }

    private static boolean hasMachineHint(MachineSignature signature) {
        return signature.stickyPiston
                || signature.slimeOrHoney
                || signature.observer
                || signature.fluid
                || signature.ice
                || signature.dispenserOrDropper
                || signature.redstoneSignals > 0;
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
        if (!Bukkit.isPrimaryThread()) {
            return;
        }
        try {
            Settings cfg = settings;
            if (cfg == null || runtimeDisabled || !cfg.enabled) {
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
                WorldState state = worldIterator.next().getValue();
                state.trim(now, cfg);
                if (state.isEmpty(now)) {
                    worldIterator.remove();
                }
            }
        } catch (RuntimeException failure) {
            // A failing sweep must not stop the repeating task.
            if (maintenanceWarningLogged.compareAndSet(false, true)) {
                plugin.getLogger().warning("[NoLag] Fluid flood maintenance sweep failed: "
                        + failure.getClass().getSimpleName() + ": " + failure.getMessage());
            }
        }
    }

    private void sendMessage(Player player, Settings cfg, Component message) {
        if (player == null || !cfg.playerMessages) {
            return;
        }
        player.sendMessage(message);
    }

    private void sendMessageByTrack(MachineTrack machine, Settings cfg, Component message) {
        if (!cfg.playerMessages || machine.ownerId == null) {
            return;
        }
        Player player = plugin.getServer().getPlayer(machine.ownerId);
        if (player != null) {
            sendMessage(player, cfg, message);
        }
    }

    private static boolean sameWorld(World a, World b) {
        return a != null && b != null && a.getUID().equals(b.getUID());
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

    private static final class WorldState {
        private final Map<Long, DispenserTrack> dispenserTracks = new LinkedHashMap<>(8);
        private final Map<Long, Long> pistonInspectionTimestamps = new LinkedHashMap<>(32);
        private final List<MachineTrack> machineTracks = new ArrayList<>(8);
        private final ChunkExpirySet emergencies;
        private final ChunkExpirySet watches;
        private int flowCellLimit;
        private int inspectionInserts;
        private FluidFlowCellTable flowCells;

        WorldState(Settings cfg) {
            this.emergencies = new ChunkExpirySet(cfg.maxEmergencyZoneChunks, cfg.emergencyMaxLifetimeNanos);
            this.watches = new ChunkExpirySet(cfg.maxWatchZoneChunks, cfg.watchWindowNanos);
            this.flowCellLimit = cfg.maxFlowCellsPerWorld;
        }

        FluidFlowCellTable.FlowCell getFlowCell(long key, int maxCells) {
            if (flowCells == null) {
                flowCells = new FluidFlowCellTable(Math.max(flowCellLimit, maxCells));
            }
            return flowCells.getOrCreate(key, maxCells);
        }

        boolean shouldSkipPistonInspection(long packedCoord, long nowNanos, long cooldownNanos) {
            return shouldSkipCachedInspection(pistonInspectionTimestamps.get(packedCoord), nowNanos, cooldownNanos);
        }

        void recordPistonInspection(long packedCoord, long nowNanos, long cooldownNanos) {
            if (pistonInspectionTimestamps.size() >= MAX_PISTON_INSPECTIONS_PER_WORLD) {
                // Full sweep every 32nd insert; the other inserts evict one entry, which keeps
                // the amortised cost O(1) instead of O(n) per insert.
                if ((++inspectionInserts & 31) == 0) {
                    pistonInspectionTimestamps.entrySet().removeIf(
                            entry -> nowNanos - entry.getValue() >= cooldownNanos);
                }
                if (pistonInspectionTimestamps.size() >= MAX_PISTON_INSPECTIONS_PER_WORLD) {
                    Iterator<Long> oldest = pistonInspectionTimestamps.keySet().iterator();
                    if (oldest.hasNext()) {
                        oldest.next();
                        oldest.remove();
                    }
                }
            }
            pistonInspectionTimestamps.put(packedCoord, nowNanos);
        }

        void evictOldestDispenser() {
            Iterator<Long> oldest = dispenserTracks.keySet().iterator();
            if (oldest.hasNext()) {
                oldest.next();
                oldest.remove();
            }
        }

        MachineTrack findOrCreateTrack(int x, int y, int z, long now, int radiusBlocks,
                                       long trackTtlNanos, int maxTracks) {
            MachineTrack exact = null;
            MachineTrack best = null;
            double bestDistance = Double.MAX_VALUE;
            double maxDistance = (double) radiusBlocks * radiusBlocks;
            for (MachineTrack track : machineTracks) {
                if (now - track.lastPulseNanos > trackTtlNanos) {
                    continue;
                }
                if (track.x == x && track.y == y && track.z == z) {
                    exact = track;
                    break;
                }
                // A distance match is only valid for a machine that already moved: two separate
                // stationary pistons near each other must not share a track.
                if (!track.hasMoved()) {
                    continue;
                }
                double distance = track.distanceSquared(x, y, z);
                if (distance <= maxDistance && distance < bestDistance) {
                    bestDistance = distance;
                    best = track;
                }
            }
            if (exact != null) {
                return exact;
            }
            if (best != null) {
                return best;
            }

            if (machineTracks.size() >= maxTracks) {
                MachineTrack oldest = machineTracks.get(0);
                for (MachineTrack track : machineTracks) {
                    if (track.lastPulseNanos < oldest.lastPulseNanos) {
                        oldest = track;
                    }
                }
                machineTracks.remove(oldest);
            }

            MachineTrack track = new MachineTrack(x, y, z, now);
            machineTracks.add(track);
            return track;
        }

        MachineTrack findNearestMachine(int x, int y, int z, int radiusBlocks, long now, long ttlNanos) {
            MachineTrack best = null;
            double bestDistance = Double.MAX_VALUE;
            double maxDistance = (double) radiusBlocks * radiusBlocks;
            for (MachineTrack track : machineTracks) {
                if (now - track.lastPulseNanos > ttlNanos) {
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
            addSquare(watches, chunkX, chunkZ, radius, now, untilNanos);
        }

        void addEmergencySquare(int chunkX, int chunkZ, int radius, long now, long untilNanos) {
            addSquare(emergencies, chunkX, chunkZ, radius, now, untilNanos);
        }

        private static void addSquare(ChunkExpirySet set, int chunkX, int chunkZ, int radius,
                                      long now, long untilNanos) {
            int safeRadius = Math.max(0, Math.min(radius, 8));
            for (int dx = -safeRadius; dx <= safeRadius; dx++) {
                for (int dz = -safeRadius; dz <= safeRadius; dz++) {
                    set.put(packChunk(chunkX + dx, chunkZ + dz), now, untilNanos);
                }
            }
        }

        ZoneState checkZones(int sourceChunkX, int sourceChunkZ, int targetChunkX, int targetChunkZ, long now) {
            long sourceKey = packChunk(sourceChunkX, sourceChunkZ);
            long targetKey = sourceChunkX == targetChunkX && sourceChunkZ == targetChunkZ
                    ? sourceKey
                    : packChunk(targetChunkX, targetChunkZ);
            if (emergencies.contains(sourceKey, now) || emergencies.contains(targetKey, now)) {
                return ZoneState.EMERGENCY;
            }
            if (watches.contains(sourceKey, now) || watches.contains(targetKey, now)) {
                return ZoneState.WATCHED;
            }
            return ZoneState.NONE;
        }

        int liveZoneCount(long now) {
            return emergencies.liveCount(now) + watches.liveCount(now);
        }

        int entryCount(long now, Settings cfg) {
            int total = liveZoneCount(now)
                    + dispenserTracks.size()
                    + pistonInspectionTimestamps.size()
                    + machineTracks.size();
            if (flowCells != null) {
                total += flowCells.size;
            }
            return total;
        }

        void trim(long now, Settings cfg) {
            if (cfg.maxFlowCellsPerWorld > flowCellLimit) {
                // A reload raised the limit; the table was sized for the old value, so restart
                // the cache with the new capacity instead of silently keeping the old cap.
                flowCells = null;
                flowCellLimit = cfg.maxFlowCellsPerWorld;
            }
            if (flowCells != null) {
                flowCells.trimExpired(now, cfg.flowCellTtlNanos);
                flowCells.trimTo(cfg.maxFlowCellsPerWorld);
            }

            Iterator<Map.Entry<Long, DispenserTrack>> dispenserIterator = dispenserTracks.entrySet().iterator();
            while (dispenserIterator.hasNext()) {
                DispenserTrack track = dispenserIterator.next().getValue();
                if (now - track.lastPulseNanos > cfg.dispenserTtlNanos) {
                    dispenserIterator.remove();
                }
            }

            pistonInspectionTimestamps.entrySet().removeIf(
                    entry -> now - entry.getValue() >= cfg.pistonInspectionCooldownNanos);

            machineTracks.removeIf(track -> now - track.lastPulseNanos > cfg.machineTrackTtlNanos);
        }

        boolean isEmpty(long now) {
            return emergencies.liveCount(now) == 0
                    && watches.liveCount(now) == 0
                    && (flowCells == null || flowCells.size == 0)
                    && dispenserTracks.isEmpty()
                    && pistonInspectionTimestamps.isEmpty()
                    && machineTracks.isEmpty();
        }
    }

    private static final class MachineTrack {
        int x;
        int y;
        int z;
        UUID ownerId;
        long lastPulseNanos;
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
        int translationPulses;
        boolean moving;
        boolean hasFluidEvidence;

        MachineTrack(int x, int y, int z, long now) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.lastPulseNanos = now;
        }

        boolean shouldInspect(long now) {
            return nextInspectionNanos == Long.MIN_VALUE || now - nextInspectionNanos >= 0L;
        }

        boolean hasMoved() {
            return translationPulses > 0;
        }

        void observe(int pistonX, int pistonY, int pistonZ, MachineSignature signature,
                     boolean carriageMoved, long now, long pulseWindowNanos) {
            if (now - lastPulseNanos > pulseWindowNanos) {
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
                translationPulses = 0;
                moving = false;
                hasFluidEvidence = false;
            }

            if (pistonX != x || pistonY != y || pistonZ != z) {
                translationPulses++;
            }
            moving = translationPulses >= 2;

            this.x = pistonX;
            this.y = pistonY;
            this.z = pistonZ;
            this.lastPulseNanos = now;
            this.pistonPulses++;

            if (signature.stickyPiston) stickySignals++;
            if (signature.observer) observerSignals++;
            if (signature.slimeOrHoney || carriageMoved) carriageSignals++;
            if (signature.fluid) fluidSignals++;
            if (signature.ice) iceSignals++;
            if (signature.dispenserOrDropper) dispenserSignals++;
            redstoneSignals += Math.min(6, signature.redstoneSignals);
        }

        void noteFlowBurst(int flowBurst) {
            flowBurstSignals += Math.min(flowBurst, 32);
            hasFluidEvidence = true;
        }

        void notePlayerSourceBurst(int sources, long now) {
            playerSourceSignals += Math.min(sources, 32);
            hasFluidEvidence = true;
            lastPulseNanos = now;
        }

        void noteIceSource(long now) {
            iceSignals++;
            hasFluidEvidence = true;
            lastPulseNanos = now;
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
            if (flowBurstSignals >= cfg.flowBurstConfidenceBonus) score += 4;
            if (playerSourceSignals >= cfg.playerSourceConfidenceBonus) score += 3;
            if (dispenserSignals > 0 && redstoneSignals > 0) score += 2;
            return Math.min(score, 22);
        }

        boolean isConfirmedForSuppression(Settings cfg) {
            if (pistonPulses < cfg.machineMinPulses) {
                return false;
            }
            if (!hasFluidEvidence) {
                return false;
            }
            if (confidence(cfg) < cfg.machineBreakConfidence) {
                return false;
            }
            return carriageSignals > 0
                    && stickySignals > 0
                    && (observerSignals > 0 || flowBurstSignals > 0 || dispenserSignals > 0);
        }

        double distanceSquared(int px, int py, int pz) {
            double dx = x - px;
            double dy = y - py;
            double dz = z - pz;
            return dx * dx + dy * dy + dz * dz;
        }
    }

    private static final class DispenserTrack {
        final RollingBucketCounter pulses = new RollingBucketCounter(50, 100L * NANO_PER_MILLI);
        long lastPulseNanos;
        long lastTriggeredNanos = Long.MIN_VALUE;
        long nextInspectionNanos = Long.MIN_VALUE;
        boolean confirmed;

        void record(long now) {
            pulses.record(now, 1);
            lastPulseNanos = now;
        }

        int pulses(long now, long windowNanos) {
            return pulses.total(now, windowNanos);
        }
    }

    private static final class PlayerState {
        final RollingBucketCounter sourceBurst = new RollingBucketCounter(40, 250L * NANO_PER_MILLI);
        final ArrayDeque<SourcePoint> points = new ArrayDeque<>(64);
        long lastActionNanos;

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
            int limit = Math.max(1, points.size());
            int removed = 0;
            while (!points.isEmpty() && removed < limit
                    && now - points.peekFirst().timeNanos > ttlNanos) {
                points.pollFirst();
                removed++;
            }
        }
    }

    private record MachineSignature(
            boolean stickyPiston,
            boolean slimeOrHoney,
            boolean fluid,
            boolean ice,
            boolean dispenserOrDropper,
            boolean observer,
            int redstoneSignals
    ) {
    }

    private record SourcePoint(int x, int y, int z, long timeNanos) {}

    private static final class Settings {
        final boolean enabled;
        final boolean protectFlow;
        final boolean protectIce;
        final boolean protectDispenserFlood;
        final boolean protectFlyingMachineFlood;
        final boolean logViolations;
        final boolean playerMessages;
        final String bypassPermission;
        final Component severeViolationComponent;
        final Component machineNeutralizedComponent;

        final int maxFlowCellsPerWorld;
        final int machineInspectionRadius;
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
        final int flowBurstConfidenceBonus;
        final int playerSourceConfidenceBonus;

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
            String prefixRaw = cfg.getString("messages.prefix", Chat.DEFAULT_PREFIX);
            Component prefixComponent = deserializeSafely(prefixRaw == null || prefixRaw.isEmpty()
                    ? Chat.DEFAULT_PREFIX : prefixRaw);
            severeViolationComponent = prefixComponent.append(deserializeSafely(
                    cfg.getString("messages.flood.severe-violation", "&cSuspicious fluid activity was blocked.")));
            machineNeutralizedComponent = prefixComponent.append(deserializeSafely(
                    cfg.getString("messages.flood.machine-neutralized", "&cSuspicious fluid activity was temporarily restricted.")));

            maxFlowCellsPerWorld = clamp(cfg.getInt(base + "max-flow-cells-per-world", 128), 16, 512);
            machineInspectionRadius = clamp(cfg.getInt(base + "machine-inspection-radius", 2), 1, 4);
            machineTrackRadiusBlocks = clamp(cfg.getInt(base + "machine-track-radius", 10), 4, 16);
            maxMachineTracks = clamp(cfg.getInt(base + "max-machine-tracks", 48), 8, 128);
            maxDispenserTracks = clamp(cfg.getInt(base + "max-dispenser-tracks", 4096), 64, 16384);
            maxEmergencyZoneChunks = clamp(cfg.getInt(base + "max-emergency-zone-chunks", 1024), 64, 8192);
            maxWatchZoneChunks = clamp(cfg.getInt(base + "max-watch-zone-chunks", 2048), 64, 16384);
            machineMinPulses = clamp(cfg.getInt(base + "machine-min-pulses", 3), 2, 8);
            machineBreakConfidence = clamp(cfg.getInt(base + "machine-break-confidence", 14), 10, 20);
            emergencyChunkRadius = clamp(cfg.getInt(base + "emergency-chunk-radius", 1), 0, 2);
            flowBurstThreshold = clamp(cfg.getInt(base + "flow-burst-threshold", 48), 16, 256);
            criticalFlowBurstThreshold = Math.max(flowBurstThreshold, clamp(cfg.getInt(base + "critical-flow-burst-threshold", 96), 24, 512));
            minimumSourceSignals = clamp(cfg.getInt(base + "minimum-source-signals", 8), 2, 64);
            playerSourceBurstThreshold = clamp(cfg.getInt(base + "player-source-burst-threshold", 12), 4, 64);
            criticalSourceBurstThreshold = Math.max(playerSourceBurstThreshold,
                    clamp(cfg.getInt(base + "critical-source-burst-threshold", 20), 6, 96));
            compactSourceThreshold = clamp(cfg.getInt(base + "compact-source-threshold", 8), 3, 32);
            sourceCompactRadiusBlocks = clamp(cfg.getInt(base + "source-compact-radius-blocks", 4), 2, 8);
            minimumDispenserRedstoneSignals = clamp(cfg.getInt(base + "minimum-dispenser-redstone-signals", 2), 1, 8);
            dispenserMaxPulses = clamp(cfg.getInt(base + "dispenser-max-pulses", 10), 6, 32);
            flowBurstConfidenceBonus = clamp(cfg.getInt(base + "flow-burst-confidence-bonus", 32), 8, 128);
            playerSourceConfidenceBonus = clamp(cfg.getInt(base + "player-source-confidence-bonus", 12), 4, 64);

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

        static Settings load(NoLag plugin) {
            return new Settings(plugin);
        }

        private static Component deserializeSafely(String raw) {
            try {
                return AdventureText.deserialize(raw);
            } catch (RuntimeException failure) {
                // A broken MiniMessage string in a user config must not abort the reload.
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
