package me.nolag.modules.entity;

import me.nolag.NoLag;
import me.nolag.platform.SchedulerAdapter.TaskHandle;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.AbstractHorse;
import org.bukkit.entity.Allay;
import org.bukkit.entity.Animals;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Boss;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Golem;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Mob;
import org.bukkit.entity.NPC;
import org.bukkit.entity.Player;
import org.bukkit.entity.Tameable;
import org.bukkit.entity.Villager;
import org.bukkit.entity.WanderingTrader;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.event.world.EntitiesUnloadEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

public final class EntityAIOptimizationModule implements Listener {

    private static final int DEFAULT_ENTITIES_PER_RUN = 500;
    private static final long MAX_SCAN_NANOS = 2_000_000L;
    private static final int INITIAL_SPAWN_SEED_RADIUS = 8;

    private static final int IDLE_BACKOFF_RUNS = 4;

    private final NoLag plugin;
    private final NamespacedKey aiDisabledKey;
    private final Set<UUID> aiDisabledEntities = ConcurrentHashMap.newKeySet();
    private final ConcurrentMap<UUID, Set<Long>> loadedChunksByWorld = new ConcurrentHashMap<>();
    private final Map<UUID, List<Location>> cachedPlayerLocationsByWorld = new HashMap<>();

    private TaskHandle aiTask;
    private volatile boolean enabled;
    private volatile boolean throttlingActive;
    private volatile double activationRange = 48.0;
    private volatile double rangeSquared = 48.0 * 48.0;
    private volatile int entitiesPerRun = DEFAULT_ENTITIES_PER_RUN;
    private volatile double emergencyMSPT = 55.0;

    private int worldCursor;
    private List<World> scanWorlds;
    private World currentScanWorld;
    private long[] scanChunkKeys;
    private int chunkCursor;
    private Entity[] scanChunkEntities;
    private int entityCursor;
    private int idleSkipRemaining;

    public EntityAIOptimizationModule(NoLag plugin) {
        this.plugin = plugin;
        aiDisabledKey = new NamespacedKey(plugin, "ai_disabled");
        loadConfiguration();
    }

    public synchronized void reload() {
        boolean wasRunning = aiTask != null && !aiTask.isCancelled();
        loadConfiguration();

        if (!enabled || plugin.getSchedulerAdapter().isFolia()) {
            stop();
        } else if (!wasRunning) {
            startTask();
        } else {
            resetScanState();
            loadedChunksByWorld.clear();
            seedActiveRegions();
        }
    }

    private void loadConfiguration() {
        var config = plugin.getConfig();
        enabled = config.getBoolean("optimization.activation-range.enabled", false);
        activationRange = finiteClamp(
                config.getDouble("optimization.activation-range.range", 48.0), 48.0, 8.0, 256.0);
        rangeSquared = activationRange * activationRange;
        entitiesPerRun = Math.max(50, Math.min(5_000,
                config.getInt("optimization.activation-range.entities-per-run", DEFAULT_ENTITIES_PER_RUN)));
        emergencyMSPT = finiteClamp(
                config.getDouble("optimization.activation-range.emergency-mspt", 55.0), 55.0, 1.0, 200.0);
    }

    public boolean isEnabled() {
        return enabled && !plugin.getSchedulerAdapter().isFolia();
    }

    public synchronized void startTask() {
        throttlingActive = false;
        if (aiTask != null) {
            aiTask.cancel();
            aiTask = null;
        }
        resetScanState();
        if (!enabled || plugin.getSchedulerAdapter().isFolia()) {
            restoreDisabledEntities();
            loadedChunksByWorld.clear();
            return;
        }
        seedActiveRegions();
        idleSkipRemaining = 0;
        aiTask = plugin.getSchedulerAdapter().runGlobalTimer(this::optimizeEntityAI, 20L, 20L);
    }

    public synchronized void stop() {
        throttlingActive = false;
        idleSkipRemaining = 0;
        if (aiTask != null) {
            aiTask.cancel();
            aiTask = null;
        }
        resetScanState();
        restoreDisabledEntities();
        loadedChunksByWorld.clear();
        cachedPlayerLocationsByWorld.clear();
    }

    private void resetScanState() {
        worldCursor = 0;
        scanWorlds = null;
        currentScanWorld = null;
        scanChunkKeys = null;
        chunkCursor = 0;
        scanChunkEntities = null;
        entityCursor = 0;
    }

    private void seedActiveRegions() {
        for (World world : Bukkit.getWorlds()) {
            Set<Long> tracked = loadedChunksByWorld.computeIfAbsent(
                    world.getUID(), ignored -> ConcurrentHashMap.newKeySet());
            for (Chunk chunk : world.getLoadedChunks()) {
                tracked.add(packChunk(chunk.getX(), chunk.getZ()));
            }
        }
    }

    private void recordLoadedChunk(Chunk chunk) {
        if (plugin.getSchedulerAdapter().isFolia()) {
            return;
        }
        loadedChunksByWorld
                .computeIfAbsent(chunk.getWorld().getUID(), ignored -> ConcurrentHashMap.newKeySet())
                .add(packChunk(chunk.getX(), chunk.getZ()));
    }

    static boolean shouldThrottle(double tps, double mspt, double emergencyMspt, boolean currentlyThrottling) {
        final double engageTps = 18.0D;
        final double releaseTps = 19.0D;
        final double releaseMspt = Math.max(1.0D, emergencyMspt - 5.0D);

        boolean tpsFinite = Double.isFinite(tps);
        boolean msptFinite = Double.isFinite(mspt) && mspt >= 0.0D;

        if (!currentlyThrottling) {
            boolean tpsTriggers = tpsFinite && tps < engageTps;
            boolean msptTriggers = msptFinite && mspt >= emergencyMspt;
            return tpsTriggers || msptTriggers;
        }

        boolean tpsStillLow = tpsFinite && tps < releaseTps;
        boolean msptStillHigh = msptFinite && mspt >= releaseMspt;
        return tpsStillLow || msptStillHigh;
    }

    static boolean shouldRestoreOnly(double tps, double mspt, double emergencyMspt) {
        return !shouldThrottle(tps, mspt, emergencyMspt, false);
    }

    static boolean shouldRestoreOnly(double tps, double mspt, double emergencyMspt, boolean currentlyThrottling) {
        return !shouldThrottle(tps, mspt, emergencyMspt, currentlyThrottling);
    }

    static boolean isWithinActivationRange(double entityX, double entityY, double entityZ,
                                           List<Location> playerLocations, double rangeSquared) {
        if (playerLocations == null || !Double.isFinite(entityX) || !Double.isFinite(entityY)
                || !Double.isFinite(entityZ) || !Double.isFinite(rangeSquared) || rangeSquared < 0.0) {
            return false;
        }
        for (Location playerLocation : playerLocations) {
            if (playerLocation == null) {
                continue;
            }
            double dx = entityX - playerLocation.getX();
            double dy = entityY - playerLocation.getY();
            double dz = entityZ - playerLocation.getZ();
            double distanceSquared = dx * dx + dy * dy + dz * dz;
            if (Double.isFinite(distanceSquared) && distanceSquared <= rangeSquared) {
                return true;
            }
        }
        return false;
    }

    private static double finiteClamp(double value, double fallback, double min, double max) {
        if (!Double.isFinite(value)) {
            value = fallback;
        }
        return Math.max(min, Math.min(max, value));
    }

    private boolean isProtected(LivingEntity entity) {
        if (!entity.isValid() || entity.isDead()) {
            return true;
        }
        return isProtectedAttributes(entity);
    }

    private boolean isProtectedForLoad(LivingEntity entity) {
        return entity.isDead() || isProtectedAttributes(entity);
    }

    private boolean isProtectedAttributes(LivingEntity entity) {
        if (entity instanceof Player || entity instanceof ArmorStand || entity instanceof Boss
                || entity instanceof NPC || entity instanceof Villager || entity instanceof WanderingTrader
                || entity instanceof Golem || entity instanceof Allay) {
            return true;
        }
        if (entity.isLeashed() || entity.isInsideVehicle() || !entity.getPassengers().isEmpty()) {
            return true;
        }
        if (entity instanceof Tameable tameable && tameable.isTamed()) {
            return true;
        }
        if (entity instanceof AbstractHorse horse && horse.isTamed()) {
            return true;
        }
        if (entity instanceof Animals animals && animals.isLoveMode()) {
            return true;
        }
        if (entity instanceof Mob mob && mob.getTarget() != null) {
            return true;
        }
        return entity.customName() != null;
    }

    private void optimizeEntityAI() {
        if (plugin.getSchedulerAdapter().isFolia()
                || (plugin.getWorldModule() != null && plugin.getWorldModule().shouldPauseBackgroundWork())) {
            return;
        }
        if (enabled && !throttlingActive && aiDisabledEntities.isEmpty() && idleSkipRemaining > 0) {
            idleSkipRemaining--;
            return;
        }

        var tpsMonitor = plugin.getTPSMonitor();
        double currentTps = tpsMonitor.getTPS();
        double currentMspt = tpsMonitor.getMSPT();
        boolean throttling = enabled && shouldThrottle(currentTps, currentMspt, emergencyMSPT, throttlingActive);
        throttlingActive = throttling;
        long deadline = System.nanoTime() + MAX_SCAN_NANOS;
        int inspected = 0;
        if (!throttling) {
            restoreTrackedDisabledEntitiesBounded(entitiesPerRun, deadline);
            resetScanState();
            if (!enabled && aiDisabledEntities.isEmpty() && aiTask != null) {
                aiTask.cancel();
                aiTask = null;
                return;
            }
            if (enabled && aiDisabledEntities.isEmpty()
                    && Double.isFinite(currentTps) && currentTps >= 19.5D
                    && (!Double.isFinite(currentMspt) || currentMspt < emergencyMSPT * 0.7D)) {
                idleSkipRemaining = IDLE_BACKOFF_RUNS;
            } else {
                idleSkipRemaining = 0;
            }
            return;
        }
        idleSkipRemaining = 0;
        for (List<Location> list : cachedPlayerLocationsByWorld.values()) {
            list.clear();
        }

        if (scanWorlds == null) {
            scanWorlds = new ArrayList<>(Bukkit.getWorlds());
            worldCursor = 0;
            currentScanWorld = null;
            scanChunkKeys = null;
            chunkCursor = 0;
            scanChunkEntities = null;
            entityCursor = 0;
        }

        while (inspected < entitiesPerRun && System.nanoTime() < deadline) {
            if (scanChunkEntities == null || entityCursor >= scanChunkEntities.length) {
                scanChunkEntities = null;
                entityCursor = 0;

                if (scanChunkKeys == null || chunkCursor >= scanChunkKeys.length) {
                    scanChunkKeys = null;
                    chunkCursor = 0;
                    currentScanWorld = null;

                    if (worldCursor >= scanWorlds.size()) {
                        resetScanState();
                        if (!enabled && aiTask != null) {
                            aiTask.cancel();
                            aiTask = null;
                        }
                        return;
                    }

                    World candidate = scanWorlds.get(worldCursor++);
                    if (Bukkit.getWorld(candidate.getUID()) != candidate) {
                        continue;
                    }
                    Set<Long> worldChunks = loadedChunksByWorld.get(candidate.getUID());
                    if (worldChunks == null || worldChunks.isEmpty()) {
                        continue;
                    }
                    currentScanWorld = candidate;
                    scanChunkKeys = snapshotKeys(worldChunks);
                    if (scanChunkKeys.length == 0) {
                        scanChunkKeys = null;
                        currentScanWorld = null;
                        continue;
                    }
                }

                long packedChunk = scanChunkKeys[chunkCursor++];
                int cx = unpackChunkX(packedChunk);
                int cz = unpackChunkZ(packedChunk);
                if (!currentScanWorld.isChunkLoaded(cx, cz)) {
                    Set<Long> tracked = loadedChunksByWorld.get(currentScanWorld.getUID());
                    if (tracked != null) {
                        tracked.remove(packedChunk);
                    }
                    continue;
                }
                Chunk chunk = currentScanWorld.getChunkAt(cx, cz);
                if (!chunk.isEntitiesLoaded()) {
                    continue;
                }
                scanChunkEntities = chunk.getEntities();
                entityCursor = 0;
                if (scanChunkEntities.length == 0) {
                    scanChunkEntities = null;
                    continue;
                }
            }

            Entity rawEntity = scanChunkEntities[entityCursor];
            scanChunkEntities[entityCursor++] = null;
            inspected++;
            if (!(rawEntity instanceof LivingEntity living) || !living.isValid() || living.isDead()) {
                continue;
            }

            UUID entityId = living.getUniqueId();
            boolean hasLegacyMark = !living.hasAI()
                    && living.getPersistentDataContainer().has(aiDisabledKey, PersistentDataType.BYTE);
            boolean disabledByNoLag = aiDisabledEntities.contains(entityId) || hasLegacyMark;
            if (disabledByNoLag) {
                aiDisabledEntities.add(entityId);
                if (living.hasAI()) {
                    restoreEntityAI(living, false);
                    continue;
                }
            } else if (!enabled) {
                continue;
            }

            if (isProtected(living)) {
                if (disabledByNoLag) {
                    restoreEntityAI(living, false);
                }
                continue;
            }

            World world = living.getWorld();
            List<Location> playerLocations = cachedPlayerLocationsByWorld.computeIfAbsent(
                    world.getUID(), ignored -> new ArrayList<>());
            if (playerLocations.isEmpty() && !world.getPlayers().isEmpty()) {
                snapshotPlayerLocations(world, playerLocations);
            }
            Location location = living.getLocation();
            boolean playerNearby = isWithinActivationRange(location.getX(), location.getY(), location.getZ(),
                    playerLocations, rangeSquared);

            if (playerNearby) {
                if (disabledByNoLag) {
                    restoreEntityAI(living, false);
                }
                continue;
            }

            if (disabledByNoLag) {
                continue;
            }
            if (living.hasAI()) {
                disableEntityAI(living);
            }
        }
    }

    private static long[] snapshotKeys(Set<Long> keys) {
        List<Long> copy = new ArrayList<>(keys);
        long[] result = new long[copy.size()];
        for (int i = 0; i < copy.size(); i++) {
            result[i] = copy.get(i);
        }
        return result;
    }

    private static long packChunk(int x, int z) {
        return ((long) x << 32) ^ (z & 0xFFFFFFFFL);
    }

    private static int unpackChunkX(long packed) {
        return (int) (packed >> 32);
    }

    private static int unpackChunkZ(long packed) {
        return (int) packed;
    }

    private void snapshotPlayerLocations(World world, List<Location> target) {
        target.clear();
        for (Player player : world.getPlayers()) {
            if (player.isOnline()) {
                target.add(player.getLocation());
            }
        }
    }

    private int restoreTrackedDisabledEntitiesBounded(int maxEntities, long deadline) {
        if (plugin.getSchedulerAdapter().isFolia() || aiDisabledEntities.isEmpty() || maxEntities <= 0) {
            return 0;
        }
        int handled = 0;
        Iterator<UUID> iterator = aiDisabledEntities.iterator();
        while (iterator.hasNext() && handled < maxEntities && System.nanoTime() < deadline) {
            UUID entityId = iterator.next();
            iterator.remove();
            Entity entity = Bukkit.getEntity(entityId);
            if (entity instanceof LivingEntity living && !living.isDead()) {
                restoreEntityAI(living, false);
            }
            handled++;
        }
        return handled;
    }

    private void disableEntityAI(LivingEntity entity) {
        UUID entityId = entity.getUniqueId();
        if (!aiDisabledEntities.add(entityId)) {
            return;
        }
        if (!enabled || !entity.isValid() || entity.isDead() || !entity.hasAI()) {
            aiDisabledEntities.remove(entityId);
            return;
        }
        applyDisableEntityAI(entity, entityId);
    }

    private void applyDisableEntityAI(LivingEntity entity, UUID entityId) {
        try {
            entity.getPersistentDataContainer().set(aiDisabledKey, PersistentDataType.BYTE, (byte) 1);
            entity.setAI(false);
        } catch (RuntimeException | LinkageError failure) {
            try {
                if (entity.isValid() && !entity.isDead() && !entity.hasAI()) {
                    entity.setAI(true);
                }
                if (entity.getPersistentDataContainer().has(aiDisabledKey, PersistentDataType.BYTE)) {
                    entity.getPersistentDataContainer().remove(aiDisabledKey);
                }
            } catch (RuntimeException | LinkageError ignored) {
            }
            aiDisabledEntities.remove(entityId);
        }
    }

    private void restoreEntityAI(LivingEntity entity, boolean requireValid) {
        UUID entityId = entity.getUniqueId();
        if (entity.isDead()) {
            aiDisabledEntities.remove(entityId);
            return;
        }
        if (requireValid && !entity.isValid()) {
            return;
        }

        try {
            if (!entity.hasAI()) {
                entity.setAI(true);
            }
            if (entity.getPersistentDataContainer().has(aiDisabledKey, PersistentDataType.BYTE)) {
                entity.getPersistentDataContainer().remove(aiDisabledKey);
            }
            aiDisabledEntities.remove(entityId);
        } catch (RuntimeException | LinkageError failure) {
            plugin.getLogger().warning("Could not restore entity AI for " + entityId + ": " + failure.getMessage());
        }
    }

    private void restoreDisabledEntities() {
        if (plugin.getSchedulerAdapter().isFolia()) {
            aiDisabledEntities.clear();
            return;
        }

        Iterator<UUID> iterator = aiDisabledEntities.iterator();
        while (iterator.hasNext()) {
            UUID entityId = iterator.next();
            iterator.remove();
            Entity entity = Bukkit.getEntity(entityId);
            if (entity instanceof LivingEntity living && !living.isDead()) {
                restoreEntityAI(living, false);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(ChunkLoadEvent event) {
        if (enabled) {
            recordLoadedChunk(event.getChunk());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent event) {
        if (!enabled) {
            return;
        }
        Chunk chunk = event.getChunk();
        Set<Long> chunks = loadedChunksByWorld.get(chunk.getWorld().getUID());
        if (chunks != null) {
            chunks.remove(packChunk(chunk.getX(), chunk.getZ()));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        UUID worldId = event.getWorld().getUID();
        loadedChunksByWorld.remove(worldId);
        cachedPlayerLocationsByWorld.remove(worldId);
    }

    @EventHandler(priority = EventPriority.NORMAL)
    public void onEntitiesLoad(EntitiesLoadEvent event) {
        if (enabled) {
            recordLoadedChunk(event.getChunk());
        }
        var tpsMonitor = plugin.getTPSMonitor();
        double currentTps = tpsMonitor.getTPS();
        double currentMspt = tpsMonitor.getMSPT();
        boolean restoreAll = !enabled || plugin.getSchedulerAdapter().isFolia()
                || !shouldThrottle(currentTps, currentMspt, emergencyMSPT, throttlingActive);

        for (Entity entity : event.getEntities()) {
            if (!(entity instanceof LivingEntity living)) {
                continue;
            }
            UUID entityId = living.getUniqueId();
            boolean legacyMarked = !living.hasAI()
                    && living.getPersistentDataContainer().has(aiDisabledKey, PersistentDataType.BYTE);
            if (!legacyMarked && !aiDisabledEntities.contains(entityId)) {
                continue;
            }
            aiDisabledEntities.add(entityId);
            if (restoreAll || isProtectedForLoad(living) || living.hasAI()) {
                restoreEntityAI(living, false);
            }
        }
    }

    private void restoreEntityAIOnUnload(LivingEntity entity) {
        UUID entityId = entity.getUniqueId();
        if (entity.isDead()) {
            return;
        }
        try {
            if (!entity.hasAI()) {
                entity.setAI(true);
            }
            if (entity.getPersistentDataContainer().has(aiDisabledKey, PersistentDataType.BYTE)) {
                entity.getPersistentDataContainer().remove(aiDisabledKey);
            }
        } catch (RuntimeException | LinkageError failure) {
            plugin.getLogger().warning("Could not restore entity AI on unload for " + entityId + ": " + failure.getMessage());
        }
    }

    @EventHandler(priority = EventPriority.NORMAL)
    public void onEntitiesUnload(EntitiesUnloadEvent event) {
        if (aiDisabledEntities.isEmpty()) {
            return;
        }
        for (Entity entity : event.getEntities()) {
            if (aiDisabledEntities.remove(entity.getUniqueId()) && entity instanceof LivingEntity living) {
                restoreEntityAIOnUnload(living);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityDeath(EntityDeathEvent event) {
        aiDisabledEntities.remove(event.getEntity().getUniqueId());
    }
}
