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

import java.io.File;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

public final class EntityAIOptimizationModule implements Listener {

    private static final int DEFAULT_ENTITIES_PER_RUN = 500;
    private static final long MAX_SCAN_NANOS = 2_000_000L;
    private static final int MAX_TRACKED_CHUNKS_PER_WORLD = 32_768;
    private static final int SEED_CHUNKS_PER_RUN = 256;
    private static final int MAX_RECOVERY_SNAPSHOT_IDS = 50_000;
    private static final long RECOVERY_FLUSH_INTERVAL_NANOS = 5_000_000_000L;
    private static final String RECOVERY_FILE_NAME = "entity-ai-recovery.txt";

    private static final int IDLE_BACKOFF_RUNS = 4;

    private final NoLag plugin;
    private final NamespacedKey aiDisabledKey;
    private final ConcurrentMap<UUID, WeakReference<LivingEntity>> aiDisabledEntities = new ConcurrentHashMap<>();
    private final Set<UUID> orphanedCrashEntityIds = ConcurrentHashMap.newKeySet();
    private final ConcurrentMap<UUID, Set<Long>> loadedChunksByWorld = new ConcurrentHashMap<>();
    private final Set<UUID> seededWorlds = ConcurrentHashMap.newKeySet();
    private final Map<UUID, PendingWorldSeed> pendingWorldSeeds = new HashMap<>();
    private final Map<UUID, List<Location>> cachedPlayerLocationsByWorld = new HashMap<>();
    private final Object recoveryFileLock = new Object();
    private final AtomicBoolean recoveryWriteInFlight = new AtomicBoolean();
    private final AtomicLong recoveryGeneration = new AtomicLong();
    private final Path recoveryFilePath;

    private TaskHandle aiTask;
    private volatile boolean enabled;
    private volatile boolean stopped;
    private volatile boolean throttlingActive;
    private volatile double activationRange = 48.0;
    private volatile double rangeSquared = 48.0 * 48.0;
    private volatile int entitiesPerRun = DEFAULT_ENTITIES_PER_RUN;
    private volatile double emergencyMSPT = 55.0;
    private volatile boolean recoverySnapshotDirty;
    private volatile long lastRecoveryFlushNanos;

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
        this.aiDisabledKey = new NamespacedKey(plugin, "ai_disabled");
        File dataFolder = plugin.getDataFolder();
        this.recoveryFilePath = dataFolder == null ? null : new File(dataFolder, RECOVERY_FILE_NAME).toPath();
        loadConfiguration();
    }

    public synchronized void reload() {
        boolean wasRunning = aiTask != null && !aiTask.isCancelled();
        loadConfiguration();

        if (!enabled || isFolia()) {
            stop();
        } else if (!wasRunning) {
            startTask();
        } else {
            resetScanState();
            loadedChunksByWorld.clear();
            seededWorlds.clear();
            pendingWorldSeeds.clear();
        }
    }

    private void loadConfiguration() {
        var config = plugin.getConfig();
        enabled = config.getBoolean("optimization.activation-range.enabled", false);
        activationRange = finiteClamp(
                config.getDouble("optimization.activation-range.range", 48.0), 48.0, 8.0, 256.0);
        rangeSquared = activationRange * activationRange;
        entitiesPerRun = DEFAULT_ENTITIES_PER_RUN;
        emergencyMSPT = 55.0D;
    }

    private boolean isFolia() {
        var scheduler = plugin.getSchedulerAdapter();
        return scheduler != null && scheduler.isFolia();
    }

    public boolean isEnabled() {
        return enabled && !isFolia();
    }

    public synchronized void startTask() {
        throttlingActive = false;
        recoveryGeneration.incrementAndGet();
        if (aiTask != null) {
            aiTask.cancel();
            aiTask = null;
        }
        resetScanState();
        seededWorlds.clear();
        pendingWorldSeeds.clear();
        loadedChunksByWorld.clear();
        var scheduler = plugin.getSchedulerAdapter();
        if (!enabled || scheduler == null || scheduler.isFolia()) {
            stopped = true;
            restoreDisabledEntities();
            orphanedCrashEntityIds.clear();
            deleteRecoverySnapshotFile();
            return;
        }
        stopped = false;
        loadCrashRecoveryIds();
        idleSkipRemaining = 0;
        aiTask = scheduler.runGlobalTimer(this::optimizeEntityAI, 20L, 20L);
    }

    public synchronized void stop() {
        stopped = true;
        recoveryGeneration.incrementAndGet();
        throttlingActive = false;
        idleSkipRemaining = 0;
        if (aiTask != null) {
            aiTask.cancel();
            aiTask = null;
        }
        resetScanState();
        restoreDisabledEntities();
        loadedChunksByWorld.clear();
        seededWorlds.clear();
        pendingWorldSeeds.clear();
        cachedPlayerLocationsByWorld.clear();
        recoverySnapshotDirty = false;
        if (aiDisabledEntities.isEmpty() && orphanedCrashEntityIds.isEmpty()) {
            deleteRecoverySnapshotFile();
        } else {
            List<UUID> combined = new ArrayList<>(aiDisabledEntities.size() + orphanedCrashEntityIds.size());
            combined.addAll(aiDisabledEntities.keySet());
            combined.addAll(orphanedCrashEntityIds);
            writeRecoverySnapshotToDisk(combined, -1L);
        }
        orphanedCrashEntityIds.clear();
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

    private void ensureWorldChunksSeeded(World world, long deadline) {
        UUID worldId = world.getUID();
        if (seededWorlds.contains(worldId)) {
            return;
        }
        Set<Long> tracked = loadedChunksByWorld.computeIfAbsent(
                worldId, ignored -> ConcurrentHashMap.newKeySet());
        if (tracked.size() >= MAX_TRACKED_CHUNKS_PER_WORLD) {
            pendingWorldSeeds.remove(worldId);
            seededWorlds.add(worldId);
            return;
        }
        PendingWorldSeed pending = pendingWorldSeeds.get(worldId);
        if (pending == null) {
            Chunk[] loaded = world.getLoadedChunks();
            if (loaded.length == 0) {
                seededWorlds.add(worldId);
                return;
            }
            pending = new PendingWorldSeed(loaded);
            pendingWorldSeeds.put(worldId, pending);
        }
        int remaining = Math.min(pending.chunks.length - pending.cursor,
                MAX_TRACKED_CHUNKS_PER_WORLD - tracked.size());
        int batchLimit = nextSeedBatchLimit(remaining, SEED_CHUNKS_PER_RUN);
        int processed = 0;
        while (processed < batchLimit && pending.cursor < pending.chunks.length
                && tracked.size() < MAX_TRACKED_CHUNKS_PER_WORLD
                && (processed == 0 || System.nanoTime() < deadline)) {
            Chunk chunk = pending.chunks[pending.cursor];
            pending.chunks[pending.cursor] = null;
            pending.cursor++;
            processed++;
            if (chunk != null && chunk.isLoaded()) {
                tracked.add(packChunk(chunk.getX(), chunk.getZ()));
            }
        }
        if (pending.cursor >= pending.chunks.length || tracked.size() >= MAX_TRACKED_CHUNKS_PER_WORLD) {
            pendingWorldSeeds.remove(worldId);
            seededWorlds.add(worldId);
        }
    }

    static int nextSeedBatchLimit(int remaining, int perSliceLimit) {
        if (remaining <= 0 || perSliceLimit <= 0) {
            return 0;
        }
        return Math.min(remaining, perSliceLimit);
    }

    private static final class PendingWorldSeed {
        final Chunk[] chunks;
        int cursor;

        PendingWorldSeed(Chunk[] chunks) {
            this.chunks = chunks;
        }
    }

    private void recordLoadedChunk(Chunk chunk) {
        if (isFolia()) {
            return;
        }
        Set<Long> tracked = loadedChunksByWorld.computeIfAbsent(
                chunk.getWorld().getUID(), ignored -> ConcurrentHashMap.newKeySet());
        if (tracked.size() < MAX_TRACKED_CHUNKS_PER_WORLD) {
            tracked.add(packChunk(chunk.getX(), chunk.getZ()));
        }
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

    static String formatRecoveryUuids(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder(ids.size() * 37);
        int written = 0;
        for (UUID id : ids) {
            if (id == null) {
                continue;
            }
            builder.append(id).append('\n');
            written++;
            if (written >= MAX_RECOVERY_SNAPSHOT_IDS) {
                break;
            }
        }
        return builder.toString();
    }

    static Set<UUID> parseRecoveryUuids(String content) {
        if (content == null || content.isBlank()) {
            return Set.of();
        }
        Set<UUID> parsed = new HashSet<>();
        int start = 0;
        int length = content.length();
        while (start < length && parsed.size() < MAX_RECOVERY_SNAPSHOT_IDS) {
            int end = content.indexOf('\n', start);
            if (end < 0) {
                end = length;
            }
            String line = content.substring(start, end).trim();
            if (!line.isEmpty()) {
                try {
                    parsed.add(UUID.fromString(line));
                } catch (IllegalArgumentException ignored) {
                }
            }
            start = end + 1;
        }
        return parsed;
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
        if (entity.isInsideVehicle() || entity.isLeashed() || !entity.isEmpty()) {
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
        if (isFolia()
                || (plugin.getWorldModule() != null && plugin.getWorldModule().shouldPauseBackgroundWork())) {
            return;
        }
        long nowNanos = System.nanoTime();
        maybeFlushRecoverySnapshotAsync(nowNanos);
        if (enabled && !throttlingActive && aiDisabledEntities.isEmpty() && idleSkipRemaining > 0) {
            idleSkipRemaining--;
            return;
        }

        var tpsMonitor = plugin.getTPSMonitor();
        double currentTps = tpsMonitor != null ? tpsMonitor.getTPS() : 20.0D;
        double currentMspt = tpsMonitor != null ? tpsMonitor.getMSPT() : 0.0D;
        boolean throttling = enabled && shouldThrottle(currentTps, currentMspt, emergencyMSPT, throttlingActive);
        throttlingActive = throttling;
        long deadline = nowNanos + MAX_SCAN_NANOS;
        int inspected = 0;
        if (!throttling) {
            restoreTrackedDisabledEntitiesBounded(entitiesPerRun, deadline);
            resetScanState();
            if (!enabled && aiDisabledEntities.isEmpty()) {
                synchronized (this) {
                    if (!enabled && aiDisabledEntities.isEmpty() && aiTask != null) {
                        aiTask.cancel();
                        aiTask = null;
                        return;
                    }
                }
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
                        if (!enabled) {
                            synchronized (this) {
                                if (!enabled && aiTask != null) {
                                    aiTask.cancel();
                                    aiTask = null;
                                }
                            }
                        }
                        return;
                    }

                    World candidate = scanWorlds.get(worldCursor++);
                    if (Bukkit.getWorld(candidate.getUID()) != candidate) {
                        continue;
                    }
                    ensureWorldChunksSeeded(candidate, deadline);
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
            boolean wasOrphaned = orphanedCrashEntityIds.remove(entityId);
            boolean hasLegacyMark = !living.hasAI()
                    && living.getPersistentDataContainer().has(aiDisabledKey, PersistentDataType.BYTE);
            WeakReference<LivingEntity> trackedRef = aiDisabledEntities.get(entityId);
            boolean disabledByNoLag = trackedRef != null || wasOrphaned || hasLegacyMark;
            if (disabledByNoLag) {
                aiDisabledEntities.put(entityId, new WeakReference<>(living));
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
        if (isFolia() || aiDisabledEntities.isEmpty() || maxEntities <= 0) {
            return 0;
        }
        int handled = 0;
        Iterator<Map.Entry<UUID, WeakReference<LivingEntity>>> iterator = aiDisabledEntities.entrySet().iterator();
        while (iterator.hasNext() && handled < maxEntities && System.nanoTime() < deadline) {
            Map.Entry<UUID, WeakReference<LivingEntity>> entry = iterator.next();
            LivingEntity living = entry.getValue().get();
            handled++;
            if (living == null || living.isDead()) {
                iterator.remove();
            } else if (restoreEntityAI(living, false)) {
                iterator.remove();
            }
        }
        if (handled > 0) {
            recoverySnapshotDirty = true;
        }
        return handled;
    }

    private void disableEntityAI(LivingEntity entity) {
        UUID entityId = entity.getUniqueId();
        WeakReference<LivingEntity> ref = new WeakReference<>(entity);
        if (aiDisabledEntities.putIfAbsent(entityId, ref) != null) {
            return;
        }
        if (!enabled || !entity.isValid() || entity.isDead() || !entity.hasAI()) {
            aiDisabledEntities.remove(entityId, ref);
            return;
        }
        applyDisableEntityAI(entity, entityId, ref);
    }

    private void applyDisableEntityAI(LivingEntity entity, UUID entityId, WeakReference<LivingEntity> ref) {
        try {
            if (!markAiDisabledKey(entity, aiDisabledKey)) {
                aiDisabledEntities.remove(entityId, ref);
                return;
            }
            entity.setAI(false);
            recoverySnapshotDirty = true;
        } catch (RuntimeException | LinkageError failure) {
            try {
                if (entity.isValid() && !entity.isDead()) {
                    if (!entity.hasAI()) {
                        entity.setAI(true);
                    }
                    clearAiDisabledKey(entity, aiDisabledKey);
                }
            } catch (RuntimeException | LinkageError ignored) {
            }
            aiDisabledEntities.remove(entityId, ref);
        }
    }

    static boolean markAiDisabledKey(LivingEntity entity, NamespacedKey key) {
        if (entity == null || key == null) {
            return false;
        }
        entity.getPersistentDataContainer().set(key, PersistentDataType.BYTE, (byte) 1);
        return true;
    }

    static boolean clearAiDisabledKey(LivingEntity entity, NamespacedKey key) {
        if (entity == null || key == null) {
            return false;
        }
        var container = entity.getPersistentDataContainer();
        if (container.has(key, PersistentDataType.BYTE)) {
            container.remove(key);
            return true;
        }
        return false;
    }

    private boolean restoreEntityAI(LivingEntity entity, boolean requireValid) {
        return restoreEntityAI(entity, requireValid, true);
    }

    private boolean restoreEntityAI(LivingEntity entity, boolean requireValid, boolean removeFromMap) {
        UUID entityId = entity.getUniqueId();
        if (entity.isDead()) {
            if (removeFromMap && aiDisabledEntities.remove(entityId) != null) {
                recoverySnapshotDirty = true;
            }
            return true;
        }
        if (requireValid && !entity.isValid()) {
            return false;
        }

        try {
            if (!entity.hasAI()) {
                entity.setAI(true);
            }
            clearAiDisabledKey(entity, aiDisabledKey);
            if (removeFromMap && aiDisabledEntities.remove(entityId) != null) {
                recoverySnapshotDirty = true;
            }
            return true;
        } catch (RuntimeException | LinkageError failure) {
            plugin.getLogger().warning("Could not restore entity AI for " + entityId + ": " + failure.getMessage());
            return false;
        }
    }

    private void restoreDisabledEntities() {
        var scheduler = plugin.getSchedulerAdapter();
        if (scheduler != null && scheduler.isFolia()) {
            aiDisabledEntities.clear();
            return;
        }

        if (restoreDisabledMap(aiDisabledEntities, living -> restoreEntityAI(living, false, false)) > 0) {
            recoverySnapshotDirty = true;
        }
    }

    static int restoreDisabledMap(Map<UUID, WeakReference<LivingEntity>> tracked,
                                  Predicate<LivingEntity> restorer) {
        if (tracked == null || tracked.isEmpty() || restorer == null) {
            return 0;
        }
        int removed = 0;
        Iterator<Map.Entry<UUID, WeakReference<LivingEntity>>> iterator = tracked.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<UUID, WeakReference<LivingEntity>> entry = iterator.next();
            WeakReference<LivingEntity> ref = entry.getValue();
            LivingEntity living = ref == null ? null : ref.get();
            if (living != null && restorer.test(living)) {
                iterator.remove();
                removed++;
            }
        }
        return removed;
    }

    private void loadCrashRecoveryIds() {
        orphanedCrashEntityIds.clear();
        if (recoveryFilePath == null || !Files.exists(recoveryFilePath)) {
            return;
        }
        try {
            String raw = Files.readString(recoveryFilePath, StandardCharsets.UTF_8);
            orphanedCrashEntityIds.addAll(parseRecoveryUuids(raw));
        } catch (IOException exception) {
            plugin.getLogger().warning("[EntityAIOptimization] Could not load crash recovery list: "
                    + exception.getMessage());
        }
    }

    private void maybeFlushRecoverySnapshotAsync(long nowNanos) {
        if (stopped || !recoverySnapshotDirty || recoveryFilePath == null) {
            return;
        }
        if (nowNanos - lastRecoveryFlushNanos < RECOVERY_FLUSH_INTERVAL_NANOS) {
            return;
        }
        var scheduler = plugin.getSchedulerAdapter();
        if (scheduler == null || !plugin.isEnabled()) {
            return;
        }
        if (!recoveryWriteInFlight.compareAndSet(false, true)) {
            return;
        }
        long expectedGeneration = recoveryGeneration.get();
        lastRecoveryFlushNanos = nowNanos;
        recoverySnapshotDirty = false;
        List<UUID> snapshot = new ArrayList<>(aiDisabledEntities.keySet());
        TaskHandle handle = scheduler.runAsync(() -> {
            try {
                if (!shouldProceedWithAsyncRecoveryWrite(expectedGeneration, stopped, recoveryGeneration.get())) {
                    return;
                }
                if (snapshot.isEmpty() && orphanedCrashEntityIds.isEmpty()) {
                    deleteRecoverySnapshotFile(expectedGeneration);
                } else {
                    List<UUID> combined = new ArrayList<>(snapshot.size() + orphanedCrashEntityIds.size());
                    combined.addAll(snapshot);
                    combined.addAll(orphanedCrashEntityIds);
                    writeRecoverySnapshotToDisk(combined, expectedGeneration);
                }
            } finally {
                recoveryWriteInFlight.set(false);
            }
        });
        if (handle == null || handle.isCancelled()) {
            recoverySnapshotDirty = true;
            recoveryWriteInFlight.set(false);
        }
    }

    static boolean shouldProceedWithAsyncRecoveryWrite(long expectedGeneration, boolean stopped, long currentGeneration) {
        return expectedGeneration < 0L || (!stopped && currentGeneration == expectedGeneration);
    }

    private void writeRecoverySnapshotToDisk(Collection<UUID> ids, long expectedGeneration) {
        if (recoveryFilePath == null) {
            return;
        }
        String payload = formatRecoveryUuids(ids);
        if (payload.isEmpty()) {
            deleteRecoverySnapshotFile(expectedGeneration);
            return;
        }
        synchronized (recoveryFileLock) {
            if (!shouldProceedWithAsyncRecoveryWrite(expectedGeneration, stopped, recoveryGeneration.get())) {
                return;
            }
            Path temporary = null;
            try {
                Path parent = recoveryFilePath.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                    temporary = Files.createTempFile(parent, RECOVERY_FILE_NAME + "-", ".tmp");
                } else {
                    temporary = Files.createTempFile("nolag-ai-recovery-", ".tmp");
                }
                Files.writeString(temporary, payload, StandardCharsets.UTF_8);
                try {
                    Files.move(temporary, recoveryFilePath,
                            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(temporary, recoveryFilePath, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException exception) {
                plugin.getLogger().warning("[EntityAIOptimization] Could not persist crash recovery list: "
                        + exception.getMessage());
            } finally {
                if (temporary != null) {
                    try {
                        Files.deleteIfExists(temporary);
                    } catch (IOException ignored) {
                    }
                }
            }
        }
    }

    private void deleteRecoverySnapshotFile() {
        deleteRecoverySnapshotFile(-1L);
    }

    private void deleteRecoverySnapshotFile(long expectedGeneration) {
        if (recoveryFilePath == null) {
            return;
        }
        synchronized (recoveryFileLock) {
            if (!shouldProceedWithAsyncRecoveryWrite(expectedGeneration, stopped, recoveryGeneration.get())) {
                return;
            }
            try {
                Files.deleteIfExists(recoveryFilePath);
            } catch (IOException ignored) {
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
        seededWorlds.remove(worldId);
        pendingWorldSeeds.remove(worldId);
        cachedPlayerLocationsByWorld.remove(worldId);
    }

    @EventHandler(priority = EventPriority.NORMAL)
    public void onEntitiesLoad(EntitiesLoadEvent event) {
        if (enabled) {
            recordLoadedChunk(event.getChunk());
        }
        if (orphanedCrashEntityIds.isEmpty() && aiDisabledEntities.isEmpty()) {
            return;
        }
        var tpsMonitor = plugin.getTPSMonitor();
        double currentTps = tpsMonitor != null ? tpsMonitor.getTPS() : 20.0D;
        double currentMspt = tpsMonitor != null ? tpsMonitor.getMSPT() : 0.0D;
        boolean restoreAll = !enabled || isFolia()
                || !shouldThrottle(currentTps, currentMspt, emergencyMSPT, throttlingActive);

        for (Entity entity : event.getEntities()) {
            if (!(entity instanceof LivingEntity living)) {
                continue;
            }
            UUID entityId = living.getUniqueId();
            boolean wasOrphaned = orphanedCrashEntityIds.remove(entityId);
            boolean hasMarkedKey = living.getPersistentDataContainer().has(aiDisabledKey, PersistentDataType.BYTE);
            boolean legacyMarked = !living.hasAI() && hasMarkedKey;
            WeakReference<LivingEntity> trackedRef = aiDisabledEntities.get(entityId);
            if (!legacyMarked && !wasOrphaned && trackedRef == null) {
                if (hasMarkedKey && living.hasAI()) {
                    clearAiDisabledKey(living, aiDisabledKey);
                }
                continue;
            }
            aiDisabledEntities.put(entityId, new WeakReference<>(living));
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
            clearAiDisabledKey(entity, aiDisabledKey);
        } catch (RuntimeException | LinkageError failure) {
            plugin.getLogger().warning("Could not restore entity AI on unload for " + entityId + ": " + failure.getMessage());
        }
    }

    @EventHandler(priority = EventPriority.NORMAL)
    public void onEntitiesUnload(EntitiesUnloadEvent event) {
        if (aiDisabledEntities.isEmpty()) {
            return;
        }
        boolean removedAny = false;
        for (Entity entity : event.getEntities()) {
            if (aiDisabledEntities.remove(entity.getUniqueId()) != null) {
                removedAny = true;
                if (entity instanceof LivingEntity living) {
                    restoreEntityAIOnUnload(living);
                }
            }
        }
        if (removedAny) {
            recoverySnapshotDirty = true;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityDeath(EntityDeathEvent event) {
        UUID entityId = event.getEntity().getUniqueId();
        if (aiDisabledEntities.remove(entityId) != null) {
            recoverySnapshotDirty = true;
        }
        orphanedCrashEntityIds.remove(entityId);
    }

    static int purgeClearedWeakEntries(Map<UUID, WeakReference<LivingEntity>> tracked, boolean checkDead) {
        if (tracked == null || tracked.isEmpty()) {
            return 0;
        }
        int removed = 0;
        Iterator<Map.Entry<UUID, WeakReference<LivingEntity>>> iterator = tracked.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<UUID, WeakReference<LivingEntity>> entry = iterator.next();
            WeakReference<LivingEntity> ref = entry.getValue();
            LivingEntity entity = ref == null ? null : ref.get();
            if (entity == null || (checkDead && entity.isDead())) {
                iterator.remove();
                removed++;
            }
        }
        return removed;
    }

    public int trimCaches() {
        if (isFolia()) {
            int size = aiDisabledEntities.size();
            aiDisabledEntities.clear();
            return size;
        }
        int removed = purgeClearedWeakEntries(aiDisabledEntities, Bukkit.isPrimaryThread());
        if (removed > 0) {
            recoverySnapshotDirty = true;
        }
        return removed;
    }
}
