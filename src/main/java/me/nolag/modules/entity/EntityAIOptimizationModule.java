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

    private final NoLag plugin;
    private final NamespacedKey aiDisabledKey;
    private final Set<UUID> aiDisabledEntities = ConcurrentHashMap.newKeySet();
    private final ConcurrentMap<UUID, Set<Long>> loadedChunksByWorld = new ConcurrentHashMap<>();

    private TaskHandle aiTask;
    private volatile long taskGeneration;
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
        taskGeneration++;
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
        aiTask = plugin.getSchedulerAdapter().runGlobalTimer(this::optimizeEntityAI, 20L, 20L);
    }

    public synchronized void stop() {
        taskGeneration++;
        throttlingActive = false;
        if (aiTask != null) {
            aiTask.cancel();
            aiTask = null;
        }
        resetScanState();
        restoreDisabledEntities();
        loadedChunksByWorld.clear();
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
            if (world == null) {
                continue;
            }
            Location spawn = world.getSpawnLocation();
            seedLoadedRadius(world, spawn.getBlockX() >> 4, spawn.getBlockZ() >> 4, INITIAL_SPAWN_SEED_RADIUS);
            int viewRadius = Math.max(2, Math.min(16, world.getViewDistance()));
            for (Player player : world.getPlayers()) {
                if (player != null && player.isOnline()) {
                    Location loc = player.getLocation();
                    seedLoadedRadius(world, loc.getBlockX() >> 4, loc.getBlockZ() >> 4, viewRadius);
                }
            }
        }
    }

    private void seedLoadedRadius(World world, int centerX, int centerZ, int radius) {
        UUID worldId = world.getUID();
        Set<Long> set = loadedChunksByWorld.computeIfAbsent(worldId, ignored -> ConcurrentHashMap.newKeySet());
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                int cx = centerX + dx;
                int cz = centerZ + dz;
                if (world.isChunkLoaded(cx, cz)) {
                    set.add(packChunk(cx, cz));
                }
            }
        }
    }

    private void recordLoadedChunk(Chunk chunk) {
        if (chunk == null || plugin.getSchedulerAdapter().isFolia()) {
            return;
        }
        loadedChunksByWorld
                .computeIfAbsent(chunk.getWorld().getUID(), ignored -> ConcurrentHashMap.newKeySet())
                .add(packChunk(chunk.getX(), chunk.getZ()));
    }

    static boolean shouldRestoreOnly(double tps, double mspt, double emergencyMspt) {
        return shouldRestoreOnly(tps, mspt, emergencyMspt, false);
    }

    static boolean shouldRestoreOnly(double tps, double mspt, double emergencyMspt, boolean currentlyThrottling) {
        final double engageTps = 18.0D;
        final double releaseTps = 19.0D;
        final double releaseMspt = Math.max(1.0D, emergencyMspt - 5.0D);

        boolean tpsFinite = Double.isFinite(tps);
        boolean msptFinite = Double.isFinite(mspt) && mspt >= 0.0D;

        if (!currentlyThrottling) {
            boolean tpsTriggers = tpsFinite && tps < engageTps;
            boolean msptTriggers = msptFinite && mspt >= emergencyMspt;
            return !(tpsTriggers || msptTriggers);
        }

        boolean tpsStillLow = tpsFinite && tps < releaseTps;
        boolean msptStillHigh = msptFinite && mspt >= releaseMspt;
        return !(tpsStillLow || msptStillHigh);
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
        if (entity == null || !entity.isValid() || entity.isDead()) {
            return true;
        }
        if (entity instanceof Player || entity instanceof ArmorStand || entity instanceof Boss
                || entity instanceof NPC || entity instanceof Villager || entity instanceof WanderingTrader
                || entity instanceof Golem || entity instanceof Allay) {
            return true;
        }
        if (entity.customName() != null || entity.isPersistent()) {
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
        return entity.isLeashed() || !entity.getPassengers().isEmpty() || entity.isInsideVehicle();
    }

    private void optimizeEntityAI() {
        if (plugin.getSchedulerAdapter().isFolia()
                || (plugin.getWorldModule() != null && plugin.getWorldModule().shouldPauseBackgroundWork())) {
            return;
        }

        double currentTps = plugin.getTPSMonitor().getTPS();
        double currentMspt = plugin.getTPSMonitor().getMSPT();
        boolean restoreOnly = !enabled || shouldRestoreOnly(
                currentTps, currentMspt, emergencyMSPT, throttlingActive);
        throttlingActive = !restoreOnly;
        long deadline = System.nanoTime() + MAX_SCAN_NANOS;
        int inspected = 0;
        if (restoreOnly) {
            if (!aiDisabledEntities.isEmpty()) {
                restoreTrackedDisabledEntitiesBounded(entitiesPerRun, deadline);
            }
            resetScanState();
            if (!enabled && aiDisabledEntities.isEmpty() && aiTask != null) {
                aiTask.cancel();
                aiTask = null;
            }
            return;
        }
        Map<UUID, List<Location>> playerLocationsByWorld = new HashMap<>();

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
                    if (candidate == null || Bukkit.getWorld(candidate.getUID()) != candidate) {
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
            if (!(rawEntity instanceof LivingEntity living) || !living.isValid() || living.isDead()) {
                continue;
            }
            inspected++;

            UUID entityId = living.getUniqueId();
            boolean markedByNoLag = living.getPersistentDataContainer()
                    .has(aiDisabledKey, PersistentDataType.BYTE);
            if (markedByNoLag) {
                aiDisabledEntities.add(entityId);
                if (living.hasAI()) {
                    restoreEntityAI(living);
                    continue;
                }
            } else {
                aiDisabledEntities.remove(entityId);
                if (!enabled) {
                    continue;
                }
            }

            boolean protectedEntity = isProtected(living);
            if (restoreOnly || protectedEntity) {
                if (markedByNoLag) {
                    restoreEntityAI(living);
                }
                continue;
            }

            World world = living.getWorld();
            List<Location> playerLocations = playerLocationsByWorld.computeIfAbsent(world.getUID(),
                    ignored -> snapshotPlayerLocations(world));
            Location location = living.getLocation();
            boolean playerNearby = isWithinActivationRange(location.getX(), location.getY(), location.getZ(),
                    playerLocations, rangeSquared);

            if (playerNearby) {
                if (markedByNoLag) {
                    restoreEntityAI(living);
                }
                continue;
            }

            if (markedByNoLag) {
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

    private List<Location> snapshotPlayerLocations(World world) {
        List<Location> locations = new ArrayList<>();
        for (Player player : world.getPlayers()) {
            if (player != null && player.isOnline()) {
                locations.add(player.getLocation());
            }
        }
        return locations;
    }

    private int restoreTrackedDisabledEntitiesBounded(int maxEntities, long deadline) {
        if (plugin.getSchedulerAdapter().isFolia() || aiDisabledEntities.isEmpty() || maxEntities <= 0) {
            return 0;
        }
        int handled = 0;
        for (UUID entityId : aiDisabledEntities) {
            if (handled >= maxEntities || System.nanoTime() >= deadline) {
                break;
            }
            Entity entity = Bukkit.getEntity(entityId);
            if (entity instanceof LivingEntity living && living.isValid() && !living.isDead()) {
                restoreEntityAI(living);
            } else {
                aiDisabledEntities.remove(entityId);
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

        if (!plugin.getSchedulerAdapter().isFolia()) {
            if (!enabled || !entity.isValid() || entity.isDead() || !entity.hasAI()
                    || isProtected(entity) || shouldRestoreOnly(
                    plugin.getTPSMonitor().getTPS(), plugin.getTPSMonitor().getMSPT(),
                    emergencyMSPT, throttlingActive)
                    || hasNearbyPlayer(entity)) {
                aiDisabledEntities.remove(entityId);
                return;
            }
            applyDisableEntityAI(entity, entityId);
            return;
        }

        long generation = taskGeneration;
        TaskHandle handle = plugin.getSchedulerAdapter().runEntity(entity, () -> {
            if (generation != taskGeneration || !enabled || !aiDisabledEntities.contains(entityId)) {
                aiDisabledEntities.remove(entityId);
                return;
            }
            if (!entity.isValid() || entity.isDead() || !entity.hasAI()
                    || isProtected(entity) || shouldRestoreOnly(
                    plugin.getTPSMonitor().getTPS(), plugin.getTPSMonitor().getMSPT(),
                    emergencyMSPT, throttlingActive)
                    || hasNearbyPlayer(entity)) {
                aiDisabledEntities.remove(entityId);
                return;
            }
            applyDisableEntityAI(entity, entityId);
        }, () -> aiDisabledEntities.remove(entityId));

        if (handle == null || handle.isCancelled()) {
            aiDisabledEntities.remove(entityId);
        }
    }

    private void applyDisableEntityAI(LivingEntity entity, UUID entityId) {
        try {
            entity.getPersistentDataContainer().set(aiDisabledKey, PersistentDataType.BYTE, (byte) 1);
            entity.setAI(false);
        } catch (RuntimeException | LinkageError failure) {
            try {
                entity.getPersistentDataContainer().remove(aiDisabledKey);
                if (entity.isValid() && !entity.isDead() && !entity.hasAI()) {
                    entity.setAI(true);
                }
            } catch (RuntimeException | LinkageError ignored) {
            }
            aiDisabledEntities.remove(entityId);
        }
    }

    private boolean hasNearbyPlayer(LivingEntity entity) {
        double entityX = entity.getX();
        double entityY = entity.getY();
        double entityZ = entity.getZ();
        for (Player player : entity.getWorld().getPlayers()) {
            if (player == null || !player.isOnline()) {
                continue;
            }
            double dx = player.getX() - entityX;
            double dy = player.getY() - entityY;
            double dz = player.getZ() - entityZ;
            double distanceSquared = dx * dx + dy * dy + dz * dz;
            if (Double.isFinite(distanceSquared) && distanceSquared <= rangeSquared) {
                return true;
            }
        }
        return false;
    }

    private void restoreEntityAI(LivingEntity entity) {
        UUID entityId = entity.getUniqueId();
        boolean marked = entity.getPersistentDataContainer().has(aiDisabledKey, PersistentDataType.BYTE);
        if (!marked) {
            aiDisabledEntities.remove(entityId);
            return;
        }

        if (!entity.isValid() || entity.isDead()) {
            return;
        }

        try {
            if (!entity.hasAI()) {
                entity.setAI(true);
            }
            entity.getPersistentDataContainer().remove(aiDisabledKey);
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

        for (UUID entityId : Set.copyOf(aiDisabledEntities)) {
            Entity entity = Bukkit.getEntity(entityId);
            if (entity instanceof LivingEntity living && living.isValid() && !living.isDead()) {
                restoreEntityAI(living);
            } else {
                aiDisabledEntities.remove(entityId);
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
        Chunk chunk = event.getChunk();
        Set<Long> chunks = loadedChunksByWorld.get(chunk.getWorld().getUID());
        if (chunks != null) {
            chunks.remove(packChunk(chunk.getX(), chunk.getZ()));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        loadedChunksByWorld.remove(event.getWorld().getUID());
    }

    @EventHandler(priority = EventPriority.NORMAL)
    public void onEntitiesLoad(EntitiesLoadEvent event) {
        if (enabled) {
            recordLoadedChunk(event.getChunk());
        }
        if (event.getEntities() == null) {
            return;
        }
        for (Entity entity : event.getEntities()) {
            if (!(entity instanceof LivingEntity living)
                    || !living.getPersistentDataContainer().has(aiDisabledKey, PersistentDataType.BYTE)) {
                continue;
            }
            aiDisabledEntities.add(living.getUniqueId());
            if (!enabled || plugin.getSchedulerAdapter().isFolia()
                    || shouldRestoreOnly(plugin.getTPSMonitor().getTPS(),
                    plugin.getTPSMonitor().getMSPT(), emergencyMSPT, throttlingActive)
                    || isProtected(living) || living.hasAI()) {
                restoreEntityAI(living);
            }
        }
    }

    private void restoreEntityAIOnUnload(LivingEntity entity) {
        UUID entityId = entity.getUniqueId();
        boolean marked = entity.getPersistentDataContainer().has(aiDisabledKey, PersistentDataType.BYTE);
        if (!marked) {
            aiDisabledEntities.remove(entityId);
            return;
        }
        if (entity.isDead()) {
            aiDisabledEntities.remove(entityId);
            return;
        }
        try {
            if (!entity.hasAI()) {
                entity.setAI(true);
            }
            entity.getPersistentDataContainer().remove(aiDisabledKey);
        } catch (RuntimeException | LinkageError failure) {
            plugin.getLogger().warning("Could not restore entity AI on unload for " + entityId + ": " + failure.getMessage());
        } finally {
            aiDisabledEntities.remove(entityId);
        }
    }

    @EventHandler(priority = EventPriority.NORMAL)
    public void onEntitiesUnload(EntitiesUnloadEvent event) {
        for (Entity entity : event.getEntities()) {
            if (entity instanceof LivingEntity living) {
                restoreEntityAIOnUnload(living);
            } else {
                aiDisabledEntities.remove(entity.getUniqueId());
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityDeath(EntityDeathEvent event) {
        aiDisabledEntities.remove(event.getEntity().getUniqueId());
    }
}
