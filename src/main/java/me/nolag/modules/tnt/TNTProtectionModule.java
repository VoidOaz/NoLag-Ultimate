package me.nolag.modules.tnt;

import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;
import me.nolag.NoLag;
import me.nolag.platform.SchedulerAdapter;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.entity.minecart.ExplosiveMinecart;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.block.TNTPrimeEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntitySpawnEvent;
import org.bukkit.event.entity.EntityTeleportEvent;
import org.bukkit.event.vehicle.VehicleMoveEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.event.world.WorldUnloadEvent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/**
 * Per-chunk primed-TNT cap, optional chain reaction blocking and optional drop suppression.
 *
 * <p>Bookkeeping is bounded: a global entity cap keeps the UUID map finite, entities above the cap
 * are counted per chunk without a UUID, and the periodic check only validates a slice of the map
 * instead of copying it.</p>
 *
 * <p>The {@code drop-suppression-*} settings only change the item drop yield of an explosion.
 * They do not protect blocks; terrain damage is controlled by Bukkit's block list and is not
 * changed here.</p>
 */
public final class TNTProtectionModule implements Listener {
    private static final long MOVEMENT_TRACK_INTERVAL_TICKS = 4L;
    private static final int SWEEP_BUDGET = 256;
    private static final int MAX_TRACKED_ENTITIES = 20_000;
    private static final long PRIME_RESERVATION_TTL_NANOS = 5_000_000_000L;
    private static final long PENDING_SCAN_TTL_NANOS = 5_000_000_000L;

    private final NoLag plugin;
    private final Object trackingLock = new Object();
    private final Map<ChunkKey, TNTChunkState> chunkCounts = new HashMap<>();
    private final Map<UUID, ChunkKey> trackedEntities = new HashMap<>();
    private final Map<ChunkKey, Long> pendingChunkScans = new HashMap<>();
    private final Map<ChunkKey, PrimeReservation> primeReservations = new HashMap<>();
    private final AtomicBoolean overflowWarned = new AtomicBoolean();
    private final AtomicBoolean trackingWarningLogged = new AtomicBoolean();
    private final LongAdder blockedPrimes = new LongAdder();
    private final LongAdder capRejections = new LongAdder();
    private final LongAdder overflowEntities = new LongAdder();
    private final LongAdder chainBlocks = new LongAdder();
    private final LongAdder explosionsObserved = new LongAdder();
    private final LongAdder dropSuppressions = new LongAdder();

    private volatile SchedulerAdapter.TaskHandle globalMovementTask;
    private volatile boolean tntProtectionEnabled = true;
    private volatile boolean antiTntChainEnabled = true;
    private volatile int maxPrimedTntPerChunk = 25;
    private volatile int dropSuppressionThreshold = 50;
    private volatile float dropSuppressionYield = 0.0F;
    private volatile boolean disableExplosionFire = true;
    private volatile boolean trackingDegraded;

    private Iterator<UUID> sweepCursor;

    public TNTProtectionModule(NoLag plugin) {
        this.plugin = plugin;
        reload();
    }

    public void reload() {
        var config = plugin.getConfig();
        tntProtectionEnabled = config.getBoolean("features.tnt-protection", true);
        antiTntChainEnabled = config.getBoolean("features.anti-tnt-chain", true);
        maxPrimedTntPerChunk = Math.max(1, Math.min(1_000,
                config.getInt("tnt-protection.max-primed-tnt-per-chunk", 25)));
        dropSuppressionThreshold = Math.max(1, Math.min(10_000,
                config.getInt("tnt-protection.drop-suppression-threshold",
                        config.getInt("tnt-protection.yield-zero-threshold", 50))));
        double configuredYield = config.getDouble("tnt-protection.drop-suppression-yield",
                config.getDouble("tnt-protection.yield-zero-value", 0.0D));
        dropSuppressionYield = (float) (Double.isFinite(configuredYield)
                ? Math.max(0.0D, Math.min(1.0D, configuredYield)) : 0.0D);
        disableExplosionFire = config.getBoolean("tnt-protection.disable-explosion-fire", true);

        if (tntProtectionEnabled) {
            startMovementTracking();
        } else {
            stopMovementTracking();
            clearTracking();
        }
    }

    public void stop() {
        stopMovementTracking();
        clearTracking();
        // The module is inert after stop(); do not report an active guard.
        tntProtectionEnabled = false;
        antiTntChainEnabled = false;
    }

    /**
     * The module is doing something as long as either the cap or the chain guard is active, so a
     * status page does not report "disabled" while chain reactions are still cancelled.
     */
    public boolean isEnabled() {
        return tntProtectionEnabled || antiTntChainEnabled;
    }

    public boolean isCapEnabled() {
        return tntProtectionEnabled;
    }

    public boolean isChainGuardEnabled() {
        return antiTntChainEnabled;
    }

    /** True when the periodic validation task could not be scheduled. */
    public boolean isTrackingDegraded() {
        return trackingDegraded;
    }

    private void startMovementTracking() {
        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        if (scheduler == null || scheduler.isFolia()) {
            return;
        }
        SchedulerAdapter.TaskHandle current = globalMovementTask;
        if (current != null && !current.isCancelled()) {
            return;
        }
        globalMovementTask = scheduler.runGlobalTimer(
                this::sweepTrackedEntities,
                MOVEMENT_TRACK_INTERVAL_TICKS,
                MOVEMENT_TRACK_INTERVAL_TICKS);
        if (globalMovementTask == null || globalMovementTask.isCancelled()) {
            globalMovementTask = null;
            trackingDegraded = true;
            if (trackingWarningLogged.compareAndSet(false, true)) {
                plugin.getLogger().warning("[TNT] Entity validation task could not be scheduled; "
                        + "chunk counts rely on removal events only until the next reload.");
            }
        } else {
            trackingDegraded = false;
        }
    }

    private void stopMovementTracking() {
        SchedulerAdapter.TaskHandle task = globalMovementTask;
        globalMovementTask = null;
        if (task != null && !task.isCancelled()) {
            task.cancel();
        }
    }

    /**
     * Validates one bounded slice of the tracked entities per run. No map copy and no
     * {@code Location} allocation: primed TNT keeps its chunk for its whole fuse, so only
     * explosive minecarts are re-located, and only from the movement events.
     */
    private void sweepTrackedEntities() {
        long now = System.nanoTime();
        List<UUID> candidates = new ArrayList<>(SWEEP_BUDGET);
        synchronized (trackingLock) {
            expireReservationsLocked(now);
            expirePendingScansLocked(now);
            if (trackedEntities.isEmpty()) {
                sweepCursor = null;
                return;
            }
            if (sweepCursor == null || !sweepCursor.hasNext()) {
                sweepCursor = trackedEntities.keySet().iterator();
            }
            int inspected = 0;
            while (inspected < SWEEP_BUDGET && sweepCursor.hasNext()) {
                candidates.add(sweepCursor.next());
                inspected++;
            }
            if (!sweepCursor.hasNext()) {
                sweepCursor = null;
            }
        }
        for (UUID entityId : candidates) {
            validateTrackedEntity(entityId);
        }
    }

    private void validateTrackedEntity(UUID entityId) {
        ChunkKey expected;
        synchronized (trackingLock) {
            expected = trackedEntities.get(entityId);
        }
        if (expected == null) {
            return;
        }
        World world = Bukkit.getWorld(expected.worldId());
        if (world == null) {
            unregister(entityId);
            return;
        }
        Entity entity = world.getEntity(entityId);
        if (entity == null) {
            if (!world.isChunkLoaded(expected.x(), expected.z())) {
                return;
            }
            unregister(entityId);
            return;
        }
        if (!entity.isValid() || entity.isDead() || !isTrackedExplosive(entity)) {
            unregister(entityId);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntitiesLoad(EntitiesLoadEvent event) {
        if (!tntProtectionEnabled) {
            return;
        }
        trackChunkEntityList(event.getChunk(), event.getEntities());
    }

    private void trackChunkEntityList(Chunk chunk, List<Entity> candidates) {
        List<Entity> explosives = null;
        for (Entity entity : candidates) {
            if (isTrackedExplosive(entity) && entity.isValid() && !entity.isDead()) {
                if (explosives == null) {
                    explosives = new ArrayList<>(4);
                }
                explosives.add(entity);
            }
        }
        if (explosives == null) {
            return;
        }
        ChunkKey key = new ChunkKey(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ());
        synchronized (trackingLock) {
            TNTChunkState state = chunkCounts.computeIfAbsent(key, ignored -> new TNTChunkState());
            for (Entity entity : explosives) {
                registerEntityLocked(entity, key, state);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onTntSpawn(EntitySpawnEvent event) {
        Entity entity = event.getEntity();
        if (!tntProtectionEnabled || !isTrackedExplosive(entity)) {
            return;
        }

        Location location = event.getLocation();
        World world = location.getWorld();
        if (world == null) {
            return;
        }

        int chunkX = location.getBlockX() >> 4;
        int chunkZ = location.getBlockZ() >> 4;
        if (!world.isChunkLoaded(chunkX, chunkZ)) {
            return;
        }

        ChunkKey key = new ChunkKey(world.getUID(), chunkX, chunkZ);
        UUID entityId = entity.getUniqueId();
        boolean reserved;
        boolean needScan;
        synchronized (trackingLock) {
            if (!tntProtectionEnabled || trackedEntities.containsKey(entityId)) {
                return;
            }
            // A reservation made by the prime event owns the slot; the spawn must not be rejected
            // after the block was already consumed.
            reserved = consumeReservationLocked(key, System.nanoTime());
            needScan = !reserved && !chunkCounts.containsKey(key);
        }

        List<Entity> scanned = needScan ? scanLoadedExplosives(world, chunkX, chunkZ, entityId) : null;

        synchronized (trackingLock) {
            if (!tntProtectionEnabled || trackedEntities.containsKey(entityId)) {
                return;
            }
            TNTChunkState state = chunkCounts.computeIfAbsent(key, ignored -> new TNTChunkState());
            if (scanned != null && !scanned.isEmpty()) {
                populateScannedExplosivesLocked(scanned, key, state);
            }

            if (!reserved && state.count() >= maxPrimedTntPerChunk && !hasBypass(entity)) {
                event.setCancelled(true);
                capRejections.increment();
                return;
            }
            registerEntityLocked(entity, key, state);
        }
    }

    private List<Entity> scanLoadedExplosives(World world, int chunkX, int chunkZ, UUID excludedEntityId) {
        if (!world.isChunkLoaded(chunkX, chunkZ)) {
            return null;
        }
        Chunk chunk = world.getChunkAt(chunkX, chunkZ);
        if (!chunk.isEntitiesLoaded()) {
            return null;
        }
        List<Entity> explosives = null;
        for (Entity candidate : chunk.getEntities()) {
            UUID candidateId = candidate.getUniqueId();
            if ((excludedEntityId != null && candidateId.equals(excludedEntityId))
                    || !isTrackedExplosive(candidate)
                    || !candidate.isValid()
                    || candidate.isDead()) {
                continue;
            }
            if (explosives == null) {
                explosives = new ArrayList<>(4);
            }
            explosives.add(candidate);
        }
        return explosives;
    }

    private void populateScannedExplosivesLocked(List<Entity> scanned, ChunkKey key, TNTChunkState state) {
        for (Entity explosive : scanned) {
            if (explosive.isValid() && !explosive.isDead()) {
                registerEntityLocked(explosive, key, state);
            }
        }
    }

    private void registerEntityLocked(Entity entity, ChunkKey key, TNTChunkState state) {
        UUID entityId = entity.getUniqueId();
        ChunkKey existingKey = trackedEntities.get(entityId);
        if (existingKey != null) {
            if (!existingKey.equals(key)) {
                // The entity changed chunk but its entry still pointed at the old one; keeping it
                // there would under-count the new chunk and over-count the old one.
                moveTrackedEntityLocked(entityId, existingKey, key, state);
                return;
            }
            state.register(entityId);
            return;
        }

        if (trackedEntities.size() >= MAX_TRACKED_ENTITIES) {
            state.addOverflow();
            overflowEntities.increment();
            if (overflowWarned.compareAndSet(false, true)) {
                plugin.getLogger().warning("[TNT] Tracked entity cap (" + MAX_TRACKED_ENTITIES
                        + ") reached; further explosives are counted per chunk without an entity id. "
                        + "Chunk limits stay enforced, but removal is only detected by chunk unload.");
            }
            return;
        }

        trackedEntities.put(entityId, key);
        state.register(entityId);
    }

    private void updateTrackedEntityChunk(Entity entity, Location location) {
        // Primed TNT keeps its chunk for its 80-tick fuse; only minecarts move between chunks.
        if (!(entity instanceof ExplosiveMinecart)
                || !tntProtectionEnabled || !entity.isValid() || entity.isDead() || location == null) {
            return;
        }

        World world = location.getWorld();
        if (world == null) {
            return;
        }

        int chunkX = location.getBlockX() >> 4;
        int chunkZ = location.getBlockZ() >> 4;
        ChunkKey nextKey = new ChunkKey(world.getUID(), chunkX, chunkZ);
        UUID entityId = entity.getUniqueId();
        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();

        if (scheduler != null && scheduler.isFolia()) {
            boolean shouldScheduleScan;
            synchronized (trackingLock) {
                ChunkKey previousKey = trackedEntities.get(entityId);
                if (previousKey == null || previousKey.equals(nextKey)) {
                    return;
                }
                TNTChunkState nextState = chunkCounts.get(nextKey);
                if (nextState != null) {
                    moveTrackedEntityLocked(entityId, previousKey, nextKey, nextState);
                    return;
                }
                shouldScheduleScan = pendingChunkScans.putIfAbsent(nextKey, System.nanoTime()) == null;
            }
            if (shouldScheduleScan) {
                Location regionAnchor = new Location(world, (chunkX << 4) + 8.0D, 0.0D, (chunkZ << 4) + 8.0D);
                SchedulerAdapter.TaskHandle handle = scheduler.runRegion(regionAnchor, () ->
                        syncFoliaChunkExplosives(world, chunkX, chunkZ, nextKey));
                if (handle == null || handle.isCancelled()) {
                    synchronized (trackingLock) {
                        pendingChunkScans.remove(nextKey);
                    }
                }
            }
            return;
        }

        if (!world.isChunkLoaded(chunkX, chunkZ)) {
            return;
        }

        boolean needScan;
        synchronized (trackingLock) {
            ChunkKey previousKey = trackedEntities.get(entityId);
            if (previousKey == null || previousKey.equals(nextKey)) {
                return;
            }
            TNTChunkState nextState = chunkCounts.get(nextKey);
            if (nextState != null) {
                moveTrackedEntityLocked(entityId, previousKey, nextKey, nextState);
                return;
            }
            needScan = true;
        }

        List<Entity> scanned = needScan ? scanLoadedExplosives(world, chunkX, chunkZ, entityId) : null;

        synchronized (trackingLock) {
            ChunkKey previousKey = trackedEntities.get(entityId);
            if (previousKey == null || previousKey.equals(nextKey)) {
                return;
            }

            TNTChunkState nextState = chunkCounts.computeIfAbsent(nextKey, ignored -> new TNTChunkState());
            if (scanned != null && !scanned.isEmpty()) {
                populateScannedExplosivesLocked(scanned, nextKey, nextState);
            }

            moveTrackedEntityLocked(entityId, previousKey, nextKey, nextState);
        }
    }

    private void syncFoliaChunkExplosives(World world, int chunkX, int chunkZ, ChunkKey key) {
        try {
            if (!tntProtectionEnabled || !world.isChunkLoaded(chunkX, chunkZ)) {
                return;
            }
            Chunk chunk = world.getChunkAt(chunkX, chunkZ);
            if (!chunk.isEntitiesLoaded()) {
                return;
            }
            List<Entity> explosives = null;
            for (Entity candidate : chunk.getEntities()) {
                if (isTrackedExplosive(candidate) && candidate.isValid() && !candidate.isDead()) {
                    if (explosives == null) {
                        explosives = new ArrayList<>(4);
                    }
                    explosives.add(candidate);
                }
            }
            synchronized (trackingLock) {
                if (!tntProtectionEnabled) {
                    return;
                }
                TNTChunkState nextState = chunkCounts.computeIfAbsent(key, ignored -> new TNTChunkState());
                if (explosives != null) {
                    for (Entity explosive : explosives) {
                        UUID foundId = explosive.getUniqueId();
                        ChunkKey previousKey = trackedEntities.get(foundId);
                        if (previousKey == null) {
                            registerEntityLocked(explosive, key, nextState);
                        } else if (!previousKey.equals(key)) {
                            moveTrackedEntityLocked(foundId, previousKey, key, nextState);
                        } else {
                            nextState.register(foundId);
                        }
                    }
                }
                if (nextState.count() == 0) {
                    chunkCounts.remove(key, nextState);
                }
            }
        } finally {
            synchronized (trackingLock) {
                pendingChunkScans.remove(key);
            }
        }
    }

    private void moveTrackedEntityLocked(UUID entityId, ChunkKey previousKey, ChunkKey nextKey, TNTChunkState nextState) {
        TNTChunkState previousState = chunkCounts.get(previousKey);
        if (previousState != null) {
            previousState.unregister(entityId);
            if (previousState.count() == 0) {
                chunkCounts.remove(previousKey, previousState);
            }
        }
        trackedEntities.put(entityId, nextKey);
        nextState.register(entityId);
    }

    /**
     * Resolves a bypass permission through the primer chain: a player who lights TNT, or whose TNT
     * ignites more TNT, keeps the bypass. The chain is bounded to avoid loops.
     */
    private boolean hasBypass(Entity primingEntity) {
        Entity current = primingEntity;
        for (int depth = 0; depth < 8 && current != null; depth++) {
            if (current instanceof Player player) {
                return player.hasPermission("nolag.tnt.bypass");
            }
            if (current instanceof TNTPrimed primed) {
                current = primed.getSource();
                continue;
            }
            return false;
        }
        return false;
    }

    private boolean isTrackedExplosive(Entity entity) {
        return entity instanceof TNTPrimed || entity instanceof ExplosiveMinecart;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityRemoved(EntityRemoveFromWorldEvent event) {
        if (isTrackedExplosive(event.getEntity())) {
            unregister(event.getEntity().getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onVehicleMove(VehicleMoveEvent event) {
        Entity entity = event.getVehicle();
        // Minecarts are the only explosives that change chunk. The Folia branch of
        // updateTrackedEntityChunk only touches the locked maps and schedules a region scan.
        if (tntProtectionEnabled && entity instanceof ExplosiveMinecart) {
            updateTrackedEntityChunk(entity, event.getTo());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityTeleport(EntityTeleportEvent event) {
        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        Entity entity = event.getEntity();
        if (tntProtectionEnabled && event.getTo() != null
                && (scheduler == null || !scheduler.isFolia())
                && entity instanceof ExplosiveMinecart) {
            updateTrackedEntityChunk(entity, event.getTo());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent event) {
        Chunk chunk = event.getChunk();
        ChunkKey key = new ChunkKey(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ());
        synchronized (trackingLock) {
            removeChunkStateLocked(key);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        UUID worldId = event.getWorld().getUID();
        synchronized (trackingLock) {
            List<ChunkKey> keys = chunkCounts.keySet().stream()
                    .filter(key -> worldId.equals(key.worldId()))
                    .toList();
            for (ChunkKey key : keys) {
                removeChunkStateLocked(key);
            }
            primeReservations.keySet().removeIf(key -> worldId.equals(key.worldId()));
            pendingChunkScans.keySet().removeIf(key -> worldId.equals(key.worldId()));
        }
    }

    private void removeChunkStateLocked(ChunkKey key) {
        pendingChunkScans.remove(key);
        primeReservations.remove(key);
        TNTChunkState state = chunkCounts.remove(key);
        if (state == null) {
            return;
        }
        for (UUID entityId : state.entities()) {
            trackedEntities.remove(entityId, key);
        }
    }

    private void unregister(UUID entityId) {
        synchronized (trackingLock) {
            ChunkKey key = trackedEntities.remove(entityId);
            if (key == null) {
                return;
            }

            TNTChunkState state = chunkCounts.get(key);
            if (state != null) {
                state.unregister(entityId);
                if (state.count() == 0) {
                    chunkCounts.remove(key, state);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onTntPrime(TNTPrimeEvent event) {
        Entity primingEntity = event.getPrimingEntity();
        boolean bypass = hasBypass(primingEntity);
        if (antiTntChainEnabled && event.getCause() == TNTPrimeEvent.PrimeCause.EXPLOSION && !bypass) {
            Block primingBlock = event.getPrimingBlock();
            boolean primedByTnt = isTrackedExplosive(primingEntity)
                    || primingBlock != null && primingBlock.getType() == Material.TNT;
            if (primedByTnt) {
                event.setCancelled(true);
                chainBlocks.increment();
                return;
            }
        }
        if (!tntProtectionEnabled || bypass) {
            return;
        }
        Block block = event.getBlock();
        World world = block.getWorld();
        int chunkX = block.getX() >> 4;
        int chunkZ = block.getZ() >> 4;
        if (!world.isChunkLoaded(chunkX, chunkZ)) {
            return;
        }
        ChunkKey key = new ChunkKey(world.getUID(), chunkX, chunkZ);

        boolean needScan;
        synchronized (trackingLock) {
            needScan = !chunkCounts.containsKey(key);
        }

        List<Entity> scanned = needScan ? scanLoadedExplosives(world, chunkX, chunkZ, null) : null;
        long now = System.nanoTime();

        synchronized (trackingLock) {
            if (!tntProtectionEnabled) {
                return;
            }
            expireReservationLocked(key, now);
            TNTChunkState state = chunkCounts.get(key);
            if (state == null && scanned != null && !scanned.isEmpty()) {
                state = new TNTChunkState();
                chunkCounts.put(key, state);
                populateScannedExplosivesLocked(scanned, key, state);
            }

            int tracked = state == null ? 0 : state.count();
            if (tracked + reservedCountLocked(key) >= maxPrimedTntPerChunk) {
                event.setCancelled(true);
                blockedPrimes.increment();
                return;
            }
            PrimeReservation reservation = primeReservations.computeIfAbsent(key,
                    ignored -> new PrimeReservation());
            reservation.count++;
            reservation.updatedAtNanos = now;
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onTntExplode(EntityExplodeEvent event) {
        if (!tntProtectionEnabled || !isTrackedExplosive(event.getEntity())) {
            return;
        }
        explosionsObserved.increment();
        if (event.blockList().size() >= dropSuppressionThreshold
                && event.getYield() > dropSuppressionYield) {
            event.setYield(dropSuppressionYield);
            dropSuppressions.increment();
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockIgnite(BlockIgniteEvent event) {
        if (!tntProtectionEnabled || !disableExplosionFire
                || event.getCause() != BlockIgniteEvent.IgniteCause.EXPLOSION) {
            return;
        }

        Entity source = event.getIgnitingEntity();
        Block sourceBlock = event.getIgnitingBlock();
        if (isTrackedExplosive(source)
                || sourceBlock != null && sourceBlock.getType() == Material.TNT) {
            event.setCancelled(true);
        }
    }

    private int reservedCountLocked(ChunkKey key) {
        PrimeReservation reservation = primeReservations.get(key);
        return reservation == null ? 0 : reservation.count;
    }

    private void expireReservationLocked(ChunkKey key, long now) {
        PrimeReservation reservation = primeReservations.get(key);
        if (reservation != null && now - reservation.updatedAtNanos > PRIME_RESERVATION_TTL_NANOS) {
            primeReservations.remove(key);
        }
    }

    private boolean consumeReservationLocked(ChunkKey key, long now) {
        PrimeReservation reservation = primeReservations.get(key);
        if (reservation == null) {
            return false;
        }
        if (now - reservation.updatedAtNanos > PRIME_RESERVATION_TTL_NANOS) {
            primeReservations.remove(key);
            return false;
        }
        reservation.count--;
        if (reservation.count <= 0) {
            primeReservations.remove(key);
        }
        return true;
    }

    private int expireReservationsLocked(long now) {
        int removed = 0;
        Iterator<Map.Entry<ChunkKey, PrimeReservation>> iterator = primeReservations.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<ChunkKey, PrimeReservation> entry = iterator.next();
            if (now - entry.getValue().updatedAtNanos > PRIME_RESERVATION_TTL_NANOS) {
                iterator.remove();
                removed++;
            }
        }
        return removed;
    }

    private int expirePendingScansLocked(long now) {
        int removed = 0;
        Iterator<Map.Entry<ChunkKey, Long>> iterator = pendingChunkScans.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<ChunkKey, Long> entry = iterator.next();
            if (now - entry.getValue() > PENDING_SCAN_TTL_NANOS) {
                iterator.remove();
                removed++;
            }
        }
        return removed;
    }

    /** Drops expired reservations and dangling chunk scans. */
    public int trimCaches() {
        long now = System.nanoTime();
        synchronized (trackingLock) {
            return expireReservationsLocked(now) + expirePendingScansLocked(now);
        }
    }

    private void clearTracking() {
        synchronized (trackingLock) {
            trackedEntities.clear();
            chunkCounts.clear();
            pendingChunkScans.clear();
            primeReservations.clear();
            sweepCursor = null;
        }
    }

    public int getTrackedEntityCount() {
        synchronized (trackingLock) {
            return trackedEntities.size();
        }
    }

    public int getTrackedChunkCount() {
        synchronized (trackingLock) {
            return chunkCounts.size();
        }
    }

    public long getBlockedPrimeCount() {
        return blockedPrimes.sum();
    }

    public long getCapRejectionCount() {
        return capRejections.sum();
    }

    public long getOverflowEntityCount() {
        return overflowEntities.sum();
    }

    public long getChainBlockCount() {
        return chainBlocks.sum();
    }

    public long getExplosionCount() {
        return explosionsObserved.sum();
    }

    public long getDropSuppressionCount() {
        return dropSuppressions.sum();
    }

    public String getStatusSummary() {
        return "cap=" + (tntProtectionEnabled ? "on" : "off")
                + ", chainGuard=" + (antiTntChainEnabled ? "on" : "off")
                + ", trackedEntities=" + getTrackedEntityCount()
                + ", trackedChunks=" + getTrackedChunkCount()
                + ", limitPerChunk=" + maxPrimedTntPerChunk
                + ", blockedPrimes=" + getBlockedPrimeCount()
                + ", capRejections=" + getCapRejectionCount()
                + ", overflowEntities=" + getOverflowEntityCount()
                + ", chainBlocks=" + getChainBlockCount()
                + ", explosions=" + getExplosionCount()
                + ", dropSuppressions=" + getDropSuppressionCount()
                + ", dropThreshold=" + dropSuppressionThreshold
                + ", dropYield=" + String.format(Locale.ROOT, "%.2f", dropSuppressionYield)
                + ", tracking=" + (trackingDegraded ? "degraded" : "active");
    }

    record ChunkKey(UUID worldId, int x, int z) {
    }

    private static final class PrimeReservation {
        private int count;
        private long updatedAtNanos;
    }
}
