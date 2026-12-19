package me.nolag.modules.tnt;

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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

public final class TNTProtectionModule implements Listener {
    private static final long MOVEMENT_TRACK_INTERVAL_TICKS = 4L;
    private static final int SWEEP_BUDGET = 256;
    private static final int MAX_TRACKED_ENTITIES = 20_000;
    private static final int MAX_EXPLODED_OVERFLOW_HISTORY = 512;
    private static final long PRIME_RESERVATION_TTL_NANOS = 5_000_000_000L;
    private static final long PENDING_SCAN_TTL_NANOS = 5_000_000_000L;

    private final NoLag plugin;
    private final Object trackingLock = new Object();
    private final Map<ChunkKey, TNTChunkState> chunkCounts = new HashMap<>();
    private final Map<UUID, ChunkKey> trackedEntities = new HashMap<>();
    private final TrackedSweepIndex sweepIndex = new TrackedSweepIndex();
    private final Map<ChunkKey, Long> pendingChunkScans = new HashMap<>();
    private final Map<ChunkKey, PrimeReservation> primeReservations = new HashMap<>();
    private final Deque<UUID> recentExplodedOverflowOrder = new ArrayDeque<>();
    private final Set<UUID> recentExplodedOverflowSet = new HashSet<>();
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
    private volatile int dropSuppressionThreshold = 120;
    private volatile float dropSuppressionYield = 0.35F;
    private volatile double dropSuppressionTpsGate = 18.5D;
    private volatile boolean disableExplosionFire = true;
    private volatile boolean trackingDegraded;

    public TNTProtectionModule(NoLag plugin) {
        this.plugin = plugin;
        reload();
    }

    public Listener createPaperListenerIfSupported() {
        try {
            Class.forName("com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent",
                    false, plugin.getClass().getClassLoader());
            return new PaperTNTListener(this);
        } catch (ClassNotFoundException | LinkageError ignored) {
            return null;
        }
    }

    public void reload() {
        var config = plugin.getConfig();
        tntProtectionEnabled = config.getBoolean("features.tnt-protection", true);
        antiTntChainEnabled = config.getBoolean("features.anti-tnt-chain", true);
        maxPrimedTntPerChunk = Math.max(1, Math.min(1_000,
                config.getInt("tnt-protection.max-primed-tnt-per-chunk", 25)));
        dropSuppressionThreshold = 120;
        dropSuppressionYield = 0.35F;
        dropSuppressionTpsGate = 18.5D;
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
        tntProtectionEnabled = false;
        antiTntChainEnabled = false;
    }

    public boolean isEnabled() {
        return tntProtectionEnabled || antiTntChainEnabled;
    }

    public boolean isCapEnabled() {
        return tntProtectionEnabled;
    }

    public boolean isChainGuardEnabled() {
        return antiTntChainEnabled;
    }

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

    private void sweepTrackedEntities() {
        long now = System.nanoTime();
        List<UUID> candidates;
        synchronized (trackingLock) {
            expireReservationsLocked(now);
            expirePendingScansLocked(now);
            if (trackedEntities.isEmpty()) {
                sweepIndex.clear();
                return;
            }
            candidates = sweepIndex.nextBatch(SWEEP_BUDGET);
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
            return;
        }
        Location currentLocation = entity.getLocation();
        World currentWorld = currentLocation.getWorld();
        if (currentWorld != null) {
            ChunkKey currentKey = new ChunkKey(
                    currentWorld.getUID(),
                    currentLocation.getBlockX() >> 4,
                    currentLocation.getBlockZ() >> 4);
            if (needsChunkReassignment(expected, currentKey)) {
                updateTrackedEntityChunk(entity, currentLocation);
            }
        }
    }

    static boolean needsChunkReassignment(ChunkKey expected, ChunkKey current) {
        return expected != null && current != null && !expected.equals(current);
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
        boolean needOverflowResync;
        synchronized (trackingLock) {
            if (!tntProtectionEnabled || trackedEntities.containsKey(entityId)) {
                return;
            }
            reserved = consumeReservationLocked(key, System.nanoTime());
            TNTChunkState existingState = chunkCounts.get(key);
            needScan = !reserved && existingState == null;
            needOverflowResync = !reserved && existingState != null
                    && existingState.overflow() > 0 && existingState.count() >= maxPrimedTntPerChunk;
        }

        List<Entity> scanned = (needScan || needOverflowResync)
                ? scanLoadedExplosives(world, chunkX, chunkZ, entityId) : null;

        synchronized (trackingLock) {
            if (!tntProtectionEnabled || trackedEntities.containsKey(entityId)) {
                return;
            }
            TNTChunkState state = chunkCounts.computeIfAbsent(key, ignored -> new TNTChunkState());
            if (needScan && scanned != null) {
                populateScannedExplosivesLocked(scanned, key, state);
            } else if (needOverflowResync && state.overflow() > 0) {
                reconcileOverflowLocked(key, state, scanned);
            }

            if (!reserved && state.count() >= maxPrimedTntPerChunk && !hasBypass(entity)) {
                if (state.count() == 0) {
                    chunkCounts.remove(key, state);
                }
                event.setCancelled(true);
                capRejections.increment();
                return;
            }
            registerEntityLocked(entity, key, state);
        }
        scheduleFoliaTntMovementTracking(entity);
    }

    private void scheduleFoliaTntMovementTracking(Entity entity) {
        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        if (scheduler == null || !scheduler.isFolia() || !(entity instanceof TNTPrimed)) {
            return;
        }
        UUID entityId = entity.getUniqueId();
        AtomicReference<SchedulerAdapter.TaskHandle> handleRef = new AtomicReference<>();
        SchedulerAdapter.TaskHandle handle = scheduler.runEntityTimer(entity, () -> {
            if (!tntProtectionEnabled || !entity.isValid() || entity.isDead()) {
                unregister(entityId);
                SchedulerAdapter.TaskHandle active = handleRef.get();
                if (active != null && !active.isCancelled()) {
                    active.cancel();
                }
                return;
            }
            Location location = entity.getLocation();
            World currentWorld = location.getWorld();
            if (currentWorld == null) {
                return;
            }
            ChunkKey expected;
            synchronized (trackingLock) {
                expected = trackedEntities.get(entityId);
            }
            if (expected == null) {
                SchedulerAdapter.TaskHandle active = handleRef.get();
                if (active != null && !active.isCancelled()) {
                    active.cancel();
                }
                return;
            }
            ChunkKey current = new ChunkKey(
                    currentWorld.getUID(),
                    location.getBlockX() >> 4,
                    location.getBlockZ() >> 4);
            if (needsChunkReassignment(expected, current)) {
                updateTrackedEntityChunk(entity, location);
            }
        }, () -> unregister(entityId), MOVEMENT_TRACK_INTERVAL_TICKS, MOVEMENT_TRACK_INTERVAL_TICKS);
        handleRef.set(handle);
        if (handle == null || handle.isCancelled()) {
            return;
        }
        if (!tntProtectionEnabled || !entity.isValid() || entity.isDead()) {
            handle.cancel();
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
            if (candidateId.equals(excludedEntityId)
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
                        + "Chunk limits stay enforced and overflow counts decrement as explosives detonate or despawn.");
            }
            return;
        }

        trackedEntities.put(entityId, key);
        sweepIndex.add(entityId);
        state.register(entityId);
    }

    private void updateTrackedEntityChunk(Entity entity, Location location) {
        if (location == null || !isTrackedExplosive(entity)
                || !tntProtectionEnabled || !entity.isValid() || entity.isDead()) {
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
            if (scanned != null) {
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

    void handleEntityRemoved(Entity entity) {
        if (entity != null && isTrackedExplosive(entity)) {
            unregisterExplosive(entity, false);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onVehicleMove(VehicleMoveEvent event) {
        Entity entity = event.getVehicle();
        if (tntProtectionEnabled && entity instanceof ExplosiveMinecart) {
            Location from = event.getFrom();
            Location to = event.getTo();
            if (isSameChunkMove(from, to)) {
                return;
            }
            updateTrackedEntityChunk(entity, to);
        }
    }

    static boolean isSameChunkMove(Location from, Location to) {
        if (from == null || to == null) {
            return false;
        }
        World fromWorld = from.getWorld();
        World toWorld = to.getWorld();
        return fromWorld != null && fromWorld.equals(toWorld)
                && (from.getBlockX() >> 4) == (to.getBlockX() >> 4)
                && (from.getBlockZ() >> 4) == (to.getBlockZ() >> 4);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityTeleport(EntityTeleportEvent event) {
        Entity entity = event.getEntity();
        if (tntProtectionEnabled && event.getTo() != null
                && isTrackedExplosive(entity)) {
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
            if (trackedEntities.remove(entityId, key)) {
                sweepIndex.remove(entityId);
            }
        }
    }

    private void unregister(UUID entityId) {
        synchronized (trackingLock) {
            ChunkKey key = trackedEntities.remove(entityId);
            if (key == null) {
                return;
            }
            sweepIndex.remove(entityId);

            TNTChunkState state = chunkCounts.get(key);
            if (state != null) {
                state.unregister(entityId);
                if (state.count() == 0) {
                    chunkCounts.remove(key, state);
                }
            }
        }
    }

    private void unregisterExplosive(Entity entity, boolean fromExplosion) {
        if (entity == null) {
            return;
        }
        UUID entityId = entity.getUniqueId();
        ChunkKey fallbackKey = chunkKeyForEntity(entity);
        synchronized (trackingLock) {
            ChunkKey trackedKey = trackedEntities.remove(entityId);
            if (trackedKey != null) {
                sweepIndex.remove(entityId);
                TNTChunkState state = chunkCounts.get(trackedKey);
                if (state != null) {
                    state.unregister(entityId);
                    if (state.count() == 0) {
                        chunkCounts.remove(trackedKey, state);
                    }
                }
                return;
            }
            if (!fromExplosion && recentExplodedOverflowSet.remove(entityId)) {
                return;
            }
            if (fallbackKey != null) {
                TNTChunkState state = chunkCounts.get(fallbackKey);
                if (state != null && state.decrementOverflow()) {
                    if (state.count() == 0) {
                        chunkCounts.remove(fallbackKey, state);
                    }
                    if (fromExplosion) {
                        recordExplodedOverflowLocked(entityId);
                    }
                }
            }
        }
    }

    private void reconcileOverflowLocked(ChunkKey key, TNTChunkState state, List<Entity> scanned) {
        int untrackedPresent = 0;
        if (scanned != null) {
            for (Entity explosive : scanned) {
                if (explosive.isValid() && !explosive.isDead() && !trackedEntities.containsKey(explosive.getUniqueId())) {
                    untrackedPresent++;
                }
            }
        }
        state.capOverflowTo(untrackedPresent);
        if (state.count() == 0) {
            chunkCounts.remove(key, state);
        }
    }

    private void recordExplodedOverflowLocked(UUID entityId) {
        if (entityId == null || !recentExplodedOverflowSet.add(entityId)) {
            return;
        }
        recentExplodedOverflowOrder.addLast(entityId);
        while (recentExplodedOverflowOrder.size() > MAX_EXPLODED_OVERFLOW_HISTORY) {
            UUID evicted = recentExplodedOverflowOrder.pollFirst();
            if (evicted != null) {
                recentExplodedOverflowSet.remove(evicted);
            }
        }
    }

    private static ChunkKey chunkKeyForEntity(Entity entity) {
        try {
            Location loc = entity.getLocation();
            World world = loc.getWorld();
            if (world == null) {
                return null;
            }
            return new ChunkKey(world.getUID(), loc.getBlockX() >> 4, loc.getBlockZ() >> 4);
        } catch (RuntimeException ignored) {
            return null;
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
        boolean needOverflowResync;
        synchronized (trackingLock) {
            TNTChunkState existing = chunkCounts.get(key);
            needScan = existing == null;
            needOverflowResync = existing != null
                    && existing.overflow() > 0 && existing.count() >= maxPrimedTntPerChunk;
        }

        List<Entity> scanned = (needScan || needOverflowResync)
                ? scanLoadedExplosives(world, chunkX, chunkZ, null) : null;
        long now = System.nanoTime();

        synchronized (trackingLock) {
            if (!tntProtectionEnabled) {
                return;
            }
            expireReservationLocked(key, now);
            TNTChunkState state = chunkCounts.get(key);
            if (state == null && scanned != null) {
                state = new TNTChunkState();
                chunkCounts.put(key, state);
                populateScannedExplosivesLocked(scanned, key, state);
            } else if (state != null && needOverflowResync && state.overflow() > 0) {
                reconcileOverflowLocked(key, state, scanned);
            }

            int tracked = chunkCounts.containsKey(key) ? chunkCounts.get(key).count() : 0;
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
        Entity entity = event.getEntity();
        if (!tntProtectionEnabled || !isTrackedExplosive(entity)) {
            return;
        }
        unregisterExplosive(entity, true);
        explosionsObserved.increment();
        int blockCount = event.blockList().size();
        if (blockCount < dropSuppressionThreshold || event.getYield() <= dropSuppressionYield) {
            return;
        }
        if (dropSuppressionTpsGate > 0.0D) {
            var monitor = plugin.getTPSMonitor();
            if (monitor != null) {
                double tps = monitor.getTPS();
                if (Double.isFinite(tps) && tps > dropSuppressionTpsGate && blockCount < dropSuppressionThreshold * 2) {
                    return;
                }
            }
        }
        float adjustedYield = computeAdjustedExplosionYield(
                event.getYield(), blockCount, dropSuppressionThreshold, dropSuppressionYield);
        if (adjustedYield < event.getYield()) {
            event.setYield(adjustedYield);
            dropSuppressions.increment();
        }
    }

    static float computeAdjustedExplosionYield(float currentYield,
                                               int brokenBlocks,
                                               int threshold,
                                               float configuredFloorYield) {
        if (brokenBlocks < threshold || currentYield <= configuredFloorYield) {
            return currentYield;
        }
        int severeThreshold = Math.max(threshold + 1, threshold * 2);
        if (brokenBlocks >= severeThreshold) {
            return configuredFloorYield;
        }
        double ratio = (double) (brokenBlocks - threshold) / (double) (severeThreshold - threshold);
        double scaled = currentYield - (currentYield - configuredFloorYield) * ratio;
        return (float) Math.max(configuredFloorYield, Math.min(currentYield, scaled));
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
            recentExplodedOverflowOrder.clear();
            recentExplodedOverflowSet.clear();
            sweepIndex.clear();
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

    static final class TrackedSweepIndex {
        private final List<UUID> order = new ArrayList<>();
        private final Map<UUID, Integer> indexById = new HashMap<>();
        private int cursor;

        void add(UUID id) {
            if (id == null || indexById.containsKey(id)) {
                return;
            }
            indexById.put(id, order.size());
            order.add(id);
        }

        void remove(UUID id) {
            Integer existing = indexById.remove(id);
            if (existing == null) {
                return;
            }
            int idx = existing;
            int lastIdx = order.size() - 1;
            if (idx != lastIdx) {
                UUID swapped = order.get(lastIdx);
                order.set(idx, swapped);
                indexById.put(swapped, idx);
            }
            order.remove(lastIdx);
            if (order.isEmpty()) {
                cursor = 0;
            } else {
                if (idx < cursor) {
                    cursor--;
                }
                if (cursor >= order.size()) {
                    cursor = 0;
                }
            }
        }

        List<UUID> nextBatch(int budget) {
            int total = order.size();
            if (total == 0 || budget <= 0) {
                if (total == 0) {
                    cursor = 0;
                }
                return List.of();
            }
            if (cursor < 0 || cursor >= total) {
                cursor = 0;
            }
            int limit = Math.min(budget, total);
            List<UUID> batch = new ArrayList<>(limit);
            for (int i = 0; i < limit; i++) {
                batch.add(order.get(cursor));
                cursor++;
                if (cursor >= total) {
                    cursor = 0;
                }
            }
            return batch;
        }

        void clear() {
            order.clear();
            indexById.clear();
            cursor = 0;
        }

        int size() {
            return order.size();
        }
    }
}
