package me.nolag.modules.culling;

import me.nolag.NoLag;
import me.nolag.platform.PlatformDetector;
import me.nolag.platform.SchedulerAdapter;
import me.nolag.platform.SchedulerAdapter.TaskHandle;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.GameMode;
import org.bukkit.World;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Boss;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Mob;
import org.bukkit.entity.NPC;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Tameable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityTargetLivingEntityEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.event.world.EntitiesUnloadEvent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;

public final class EntityCullingModule implements Listener {

    private static final int MAX_INSPECTED_PER_PLAYER = 64;
    private static final int MAX_RESTORED_PER_PLAYER = 128;
    private static final int MAX_CHUNKS_VISITED_PER_TICK = 24;
    private static final int MAX_HIDDEN_PER_PLAYER = 256;
    private static final long MAX_GLOBAL_TICK_NANOS = 2_000_000L;
    private static final long TOGGLE_COOLDOWN_NANOS = 750_000_000L;
    private static final long TOGGLE_PRUNE_INTERVAL_NANOS = 5_000_000_000L;
    static final int MAX_RESTORE_FAILURES = 5;
    static final long RESTORE_RETRY_BASE_NANOS = TOGGLE_COOLDOWN_NANOS;
    static final long RESTORE_RETRY_MAX_BACKOFF_NANOS = 12_000_000_000L;
    private static final int FAILURE_IMMEDIATE_LOGS = 3;
    private static final long FAILURE_LOG_COOLDOWN_NANOS = 30_000_000_000L;
    private static final long CAP_WARNING_COOLDOWN_NANOS = 60_000_000_000L;
    private static final int PENDING_SHOW_LIMIT = 8_192;
    private static final long PENDING_SHOW_TTL_NANOS = 120_000_000_000L;
    private static final double FOV_HIDE_MARGIN = 0.08D;
    private static final double FOV_SHOW_MARGIN = 0.01D;
    private static final double DISTANCE_HYSTERESIS_BLOCKS = 2.0D;

    private final NoLag plugin;
    private final Map<UUID, Set<UUID>> hiddenEntitiesByPlayer = new ConcurrentHashMap<>();
    private final Map<UUID, Set<UUID>> playersByHiddenEntity = new ConcurrentHashMap<>();
    private final Map<UUID, Map<UUID, Long>> pendingShowOnReload = new ConcurrentHashMap<>();
    private final Map<UUID, Map<UUID, Long>> toggleTimestampsByPlayer = new ConcurrentHashMap<>();
    private final Map<UUID, Map<UUID, RestoreFailureState>> restoreFailuresByPlayer = new ConcurrentHashMap<>();
    private final Map<UUID, PlayerScanCursor> inspectionCursors = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> restoreOffsets = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> tickExclusionCache = new HashMap<>();
    private final Map<World, Map<Long, Entity[]>> tickChunkCache = new HashMap<>();
    private final List<Player> tickPlayersBuffer = new ArrayList<>();

    private TaskHandle cullingTask;
    private volatile boolean enabled;
    private volatile boolean folia;
    private volatile double maxDistance = 48.0;
    private volatile double maxDistanceSquared = 48.0 * 48.0;
    private volatile double safetyDistance = 8.0;
    private volatile double safetyDistanceSquared = 8.0 * 8.0;
    private volatile double fovDotThreshold = 0.15;
    private volatile int tickInterval = 5;
    private final LongAdder totalHideOperations = new LongAdder();
    private final LongAdder showFailures = new LongAdder();
    private final LongAdder hideFailures = new LongAdder();
    private final LongAdder hiddenCapHits = new LongAdder();
    private final AtomicBoolean foliaWarningLogged = new AtomicBoolean(false);
    private final AtomicLong lastFailureLogNanos = new AtomicLong(Long.MIN_VALUE);
    private final AtomicLong lastCapWarningNanos = new AtomicLong(Long.MIN_VALUE);
    private volatile long lastTogglePrune;
    private int playerRoundRobinIndex;

    public EntityCullingModule(NoLag plugin) {
        this.plugin = plugin;
        loadConfiguration();
    }

    public synchronized void reload() {
        boolean wasRunning = cullingTask != null && !cullingTask.isCancelled();
        int previousInterval = tickInterval;
        loadConfiguration();
        inspectionCursors.clear();
        restoreOffsets.clear();

        if (!enabled || folia) {
            stop();
        } else if (!wasRunning || previousInterval != tickInterval) {
            startTask();
        }
    }

    private void loadConfiguration() {
        var config = plugin.getConfig();
        folia = PlatformDetector.isFolia(plugin.getSchedulerAdapter());
        enabled = config.getBoolean("features.entity-culling.enabled", false);
        maxDistance = finiteClamp(config.getDouble("features.entity-culling.max-distance", 48.0),
                48.0, 8.0, 128.0);
        maxDistanceSquared = maxDistance * maxDistance;
        safetyDistance = Math.min(8.0D, maxDistance);
        safetyDistanceSquared = safetyDistance * safetyDistance;
        fovDotThreshold = 0.15D;
        tickInterval = 5;
        warnIfSuppressedOnFolia();
    }

    private void warnIfSuppressedOnFolia() {
        if (enabled && folia && foliaWarningLogged.compareAndSet(false, true)) {
            plugin.getLogger().warning("[EntityCulling] features.entity-culling.enabled is true, "
                    + "but Entity Culling is disabled on Folia because cross-chunk entity scanning is not region-safe.");
        }
    }

    public synchronized void startTask() {
        if (cullingTask != null) {
            cullingTask.cancel();
            cullingTask = null;
        }
        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        if (!enabled || folia || scheduler == null) {
            warnIfSuppressedOnFolia();
            restoreAndClearSafely();
            return;
        }
        cullingTask = scheduler.runGlobalTimer(this::processCullingTick, 20L, tickInterval);
    }

    public synchronized void stop() {
        if (cullingTask != null) {
            cullingTask.cancel();
            cullingTask = null;
        }
        restoreAndClearSafely();
    }

    private void restoreAndClearSafely() {
        if (Bukkit.getServer() == null || (!folia && Bukkit.isPrimaryThread())) {
            restoreAllEntities();
            clearTransientState();
            return;
        }
        if (hiddenEntitiesByPlayer.isEmpty() && playersByHiddenEntity.isEmpty()) {
            clearTransientState();
            return;
        }
        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        if (folia && scheduler != null) {
            for (UUID playerId : Set.copyOf(hiddenEntitiesByPlayer.keySet())) {
                Player player = Bukkit.getPlayer(playerId);
                if (player != null && player.isOnline()) {
                    scheduler.runEntity(player, () -> restoreForPlayer(player));
                } else {
                    clearPlayerHiddenState(playerId);
                }
            }
            playersByHiddenEntity.clear();
            toggleTimestampsByPlayer.clear();
            restoreFailuresByPlayer.clear();
            inspectionCursors.clear();
            restoreOffsets.clear();
            tickChunkCache.clear();
            tickExclusionCache.clear();
            tickPlayersBuffer.clear();
            playerRoundRobinIndex = 0;
            lastFailureLogNanos.set(Long.MIN_VALUE);
            lastCapWarningNanos.set(Long.MIN_VALUE);
            return;
        }
        if (scheduler != null && plugin.isEnabled()) {
            TaskHandle handle = scheduler.runGlobal(() -> {
                synchronized (EntityCullingModule.this) {
                    if (!isEnabled()) {
                        restoreAllEntities();
                        clearTransientState();
                    }
                }
            });
            if (handle != null && !handle.isCancelled()) {
                return;
            }
        }
        clearTransientState();
    }

    private void clearTransientState() {
        hiddenEntitiesByPlayer.clear();
        playersByHiddenEntity.clear();
        pendingShowOnReload.clear();
        inspectionCursors.clear();
        restoreOffsets.clear();
        toggleTimestampsByPlayer.clear();
        restoreFailuresByPlayer.clear();
        tickChunkCache.clear();
        tickExclusionCache.clear();
        tickPlayersBuffer.clear();
        playerRoundRobinIndex = 0;
        lastFailureLogNanos.set(Long.MIN_VALUE);
        lastCapWarningNanos.set(Long.MIN_VALUE);
    }

    public boolean isEnabled() {
        return enabled && !folia;
    }

    public long getTotalCulled() {
        return totalHideOperations.sum();
    }

    public long getTotalHideOperations() {
        return totalHideOperations.sum();
    }

    public long getShowFailureCount() {
        return showFailures.sum();
    }

    public long getHideFailureCount() {
        return hideFailures.sum();
    }

    public long getHiddenCapHitCount() {
        return hiddenCapHits.sum();
    }

    public int getMaxHiddenPerPlayer() {
        return MAX_HIDDEN_PER_PLAYER;
    }

    private synchronized void processCullingTick() {
        if (!isEnabled()) {
            return;
        }
        try {
            long startNanos = System.nanoTime();
            pruneToggleTimestamps(startNanos);
            tickPlayersBuffer.clear();
            tickPlayersBuffer.addAll(Bukkit.getOnlinePlayers());
            int totalPlayers = tickPlayersBuffer.size();
            if (totalPlayers == 0) {
                playerRoundRobinIndex = 0;
                return;
            }
            long deadlineNanos = startNanos + MAX_GLOBAL_TICK_NANOS;
            int startIndex = Math.floorMod(playerRoundRobinIndex, totalPlayers);
            int visited = 0;
            while (visited < totalPlayers) {
                if (visited > 0 && System.nanoTime() >= deadlineNanos) {
                    break;
                }
                Player player = tickPlayersBuffer.get((startIndex + visited) % totalPlayers);
                visited++;
                if (player != null && player.isOnline()) {
                    processPlayer(player);
                }
            }
            playerRoundRobinIndex = (startIndex + visited) % totalPlayers;
        } catch (RuntimeException failure) {
            plugin.getLogger().warning("Entity culling tick failed: " + failure.getMessage());
        } finally {
            tickChunkCache.clear();
            tickExclusionCache.clear();
            tickPlayersBuffer.clear();
        }
    }

    private void processPlayer(Player player) {
        UUID playerId = player.getUniqueId();
        if (player.getGameMode() == GameMode.SPECTATOR) {
            restoreForPlayer(player);
            return;
        }

        Set<UUID> hidden = hiddenEntitiesByPlayer.get(playerId);
        World world = player.getWorld();

        double eyeX = player.getX();
        double eyeY = player.getY() + player.getEyeHeight();
        double eyeZ = player.getZ();
        double yaw = Math.toRadians(player.getYaw());
        double pitch = Math.toRadians(player.getPitch());
        double cosPitch = Math.cos(pitch);
        double dirX = -Math.sin(yaw) * cosPitch;
        double dirY = -Math.sin(pitch);
        double dirZ = Math.cos(yaw) * cosPitch;

        long now = System.nanoTime();
        double hideThreshold = hideFovThreshold(fovDotThreshold);
        if (hidden != null && !hidden.isEmpty()) {
            restoreEntitiesThatAreVisible(player, eyeX, eyeY, eyeZ, dirX, dirY, dirZ, world, hidden, now);
        }

        int chunkRadius = Math.max(1, Math.min(8, (int) Math.ceil(maxDistance / 16.0D)));
        int gridDiameter = chunkRadius * 2 + 1;
        int totalChunks = gridDiameter * gridDiameter;
        int centerChunkX = ((int) Math.floor(player.getX())) >> 4;
        int centerChunkZ = ((int) Math.floor(player.getZ())) >> 4;

        PlayerScanCursor cursor = inspectionCursors.computeIfAbsent(playerId,
                ignored -> new PlayerScanCursor());
        int chunkIndex = Math.floorMod(cursor.chunkIndex, totalChunks);
        int entityIndex = Math.max(0, cursor.entityIndex);
        UUID resumeEntityId = cursor.lastEntityId;

        int inspected = 0;
        int visitedChunks = 0;
        int maxChunksThisTick = Math.min(totalChunks, MAX_CHUNKS_VISITED_PER_TICK);
        UUID lastEntityId = null;

        while (inspected < MAX_INSPECTED_PER_PLAYER && visitedChunks < maxChunksThisTick) {
            int dx = (chunkIndex / gridDiameter) - chunkRadius;
            int dz = (chunkIndex % gridDiameter) - chunkRadius;
            int cx = centerChunkX + dx;
            int cz = centerChunkZ + dz;

            Entity[] entities = chunkEntities(world, cx, cz);
            if (entities == null) {
                chunkIndex = (chunkIndex + 1) % totalChunks;
                entityIndex = 0;
                resumeEntityId = null;
                visitedChunks++;
                continue;
            }
            if (resumeEntityId != null) {
                entityIndex = indexAfter(entities, resumeEntityId);
                resumeEntityId = null;
            }
            if (entityIndex >= entities.length) {
                chunkIndex = (chunkIndex + 1) % totalChunks;
                entityIndex = 0;
                visitedChunks++;
                continue;
            }

            while (entityIndex < entities.length && inspected < MAX_INSPECTED_PER_PLAYER) {
                Entity entity = entities[entityIndex++];
                inspected++;
                if (entity == player) {
                    continue;
                }

                UUID entityId = entity.getUniqueId();
                lastEntityId = entityId;
                if (!entity.isValid() || entity.isDead()
                        || entity.getWorld() != world || isExcluded(entity)) {
                    if (hidden != null) {
                        restoreForPlayer(player, entity, entityId, hidden, now);
                    }
                    continue;
                }
                if (hidden != null && hidden.contains(entityId)) {
                    continue;
                }

                double odx = entity.getX() - eyeX;
                double ody = (entity.getY() + entity.getHeight() * 0.5D) - eyeY;
                double odz = entity.getZ() - eyeZ;
                if (shouldHide(odx, ody, odz, dirX, dirY, dirZ,
                        maxDistanceSquared, safetyDistanceSquared, hideThreshold)
                        && isToggleCooldownElapsed(playerId, entityId, now)) {
                    if (hidden != null && hidden.size() >= MAX_HIDDEN_PER_PLAYER) {
                        recordHiddenCapHit(player, now);
                        continue;
                    }
                    if (hidden == null) {
                        hidden = hiddenEntitiesByPlayer.computeIfAbsent(
                                playerId, ignored -> ConcurrentHashMap.newKeySet());
                    }
                    if (hidden.size() < MAX_HIDDEN_PER_PLAYER) {
                        hideForPlayer(player, entity, hidden, now);
                    } else {
                        recordHiddenCapHit(player, now);
                    }
                }
            }

            if (entityIndex >= entities.length) {
                chunkIndex = (chunkIndex + 1) % totalChunks;
                entityIndex = 0;
                visitedChunks++;
            }
        }

        cursor.chunkIndex = chunkIndex;
        cursor.entityIndex = entityIndex;
        cursor.lastEntityId = lastEntityId;

        if (hidden != null) {
            removeEmptyPlayerState(playerId, hidden);
        }
    }

    private Entity[] chunkEntities(World world, int chunkX, int chunkZ) {
        Map<Long, Entity[]> perWorld = tickChunkCache.computeIfAbsent(world, ignored -> new HashMap<>());
        long key = chunkKey(chunkX, chunkZ);
        Entity[] cached = perWorld.get(key);
        if (cached != null) {
            return cached;
        }
        if (!world.isChunkLoaded(chunkX, chunkZ)) {
            return null;
        }
        Chunk chunk = world.getChunkAt(chunkX, chunkZ);
        if (!chunk.isEntitiesLoaded()) {
            return null;
        }
        Entity[] entities = chunk.getEntities();
        perWorld.put(key, entities);
        return entities;
    }

    private static long chunkKey(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) ^ (chunkZ & 0xFFFFFFFFL);
    }

    private static int indexAfter(Entity[] entities, UUID entityId) {
        for (int i = 0; i < entities.length; i++) {
            if (entityId.equals(entities[i].getUniqueId())) {
                return i + 1;
            }
        }
        return 0;
    }

    private void restoreEntitiesThatAreVisible(Player player, double eyeX, double eyeY, double eyeZ,
                                               double dirX, double dirY, double dirZ,
                                               World world, Set<UUID> hidden, long now) {
        UUID playerId = player.getUniqueId();
        double showThreshold = showFovThreshold(fovDotThreshold);
        double restoreMaxDist = maxDistance + DISTANCE_HYSTERESIS_BLOCKS;
        double restoreMaxDistSq = restoreMaxDist * restoreMaxDist;

        int size = hidden.size();
        if (size == 0) {
            restoreOffsets.remove(playerId);
            return;
        }
        UUID[] snapshot = hidden.toArray(new UUID[0]);
        int total = snapshot.length;
        if (total == 0) {
            restoreOffsets.remove(playerId);
            return;
        }
        int start = Math.floorMod(restoreOffsets.getOrDefault(playerId, 0), total);
        int restored = 0;
        int keptFromStart = 0;
        int keptAfterWrap = 0;
        boolean wrapped = false;
        boolean hitShowCap = false;

        for (int offset = 0; offset < total; offset++) {
            int rawIndex = start + offset;
            boolean inWrappedHead = rawIndex >= total;
            if (inWrappedHead) {
                wrapped = true;
            }
            UUID entityId = snapshot[inWrappedHead ? rawIndex - total : rawIndex];
            if (!hidden.contains(entityId)) {
                continue;
            }
            Entity entity = world.getEntity(entityId);
            if (entity == null) {
                if (hidden.remove(entityId)) {
                    removeReverseWatcher(entityId, playerId);
                    markPendingShowOnReload(entityId, playerId);
                    clearToggleTimestamp(playerId, entityId);
                    clearRestoreFailure(playerId, entityId);
                }
                continue;
            }
            if (!entity.isValid() || entity.isDead() || isExcluded(entity)) {
                if (restoreForPlayer(player, entity, entityId, hidden, now)) {
                    restored++;
                }
                if (hidden.contains(entityId)) {
                    if (inWrappedHead) {
                        keptAfterWrap++;
                    } else {
                        keptFromStart++;
                    }
                }
                if (restored >= MAX_RESTORED_PER_PLAYER) {
                    hitShowCap = true;
                    break;
                }
                continue;
            }

            double dx = entity.getX() - eyeX;
            double dy = (entity.getY() + entity.getHeight() * 0.5D) - eyeY;
            double dz = entity.getZ() - eyeZ;
            double distSq = dx * dx + dy * dy + dz * dz;
            boolean shouldReveal = distSq <= safetyDistanceSquared
                    || !shouldHide(dx, dy, dz, dirX, dirY, dirZ,
                            restoreMaxDistSq, safetyDistanceSquared, showThreshold);
            if (shouldReveal && restoreForPlayer(player, entity, entityId, hidden, now)) {
                restored++;
            }
            if (hidden.contains(entityId)) {
                if (inWrappedHead) {
                    keptAfterWrap++;
                } else {
                    keptFromStart++;
                }
            }
            if (restored >= MAX_RESTORED_PER_PLAYER) {
                hitShowCap = true;
                break;
            }
        }

        int remaining = hidden.size();
        if (remaining == 0 || !hitShowCap) {
            restoreOffsets.remove(playerId);
        } else {
            restoreOffsets.put(playerId,
                    resolveNextRestoreOffset(start, keptFromStart, keptAfterWrap, wrapped, remaining));
        }
    }

    static int nextRestoreOffset(int start, int kept, int remaining) {
        return remaining <= 0 ? 0 : Math.floorMod(start + kept, remaining);
    }

    static int resolveNextRestoreOffset(int start, int keptFromStart, int keptAfterWrap,
                                        boolean wrapped, int remaining) {
        if (remaining <= 0) {
            return 0;
        }
        return wrapped
                ? Math.floorMod(keptAfterWrap, remaining)
                : nextRestoreOffset(start, keptFromStart, remaining);
    }

    static double hideFovThreshold(double configuredThreshold) {
        if (!Double.isFinite(configuredThreshold)) {
            return 0.15D - FOV_HIDE_MARGIN;
        }
        return Math.max(-1.0D, configuredThreshold - FOV_HIDE_MARGIN);
    }

    static double showFovThreshold(double configuredThreshold) {
        if (!Double.isFinite(configuredThreshold)) {
            return 0.15D + FOV_SHOW_MARGIN;
        }
        return Math.min(0.98D, configuredThreshold + FOV_SHOW_MARGIN);
    }

    static boolean isCooldownElapsed(long lastTransitionNanos, long nowNanos, long cooldownNanos) {
        return lastTransitionNanos == Long.MIN_VALUE
                || nowNanos < lastTransitionNanos
                || nowNanos - lastTransitionNanos >= cooldownNanos;
    }

    static long computeRestoreBackoffNanos(int consecutiveFailures, long baseNanos, long maxBackoffNanos) {
        if (consecutiveFailures <= 0) {
            return 0L;
        }
        int shift = Math.min(10, consecutiveFailures - 1);
        long shifted = baseNanos > (Long.MAX_VALUE >> shift)
                ? maxBackoffNanos
                : (baseNanos << shift);
        return Math.min(maxBackoffNanos, Math.max(baseNanos, shifted));
    }

    static boolean isRestoreRetryReady(long nextRetryNanos, long nowNanos) {
        return nextRetryNanos == Long.MIN_VALUE
                || (nowNanos - nextRetryNanos) >= 0L;
    }

    static RestoreAttemptDecision evaluateRestoreFailure(int previousFailures,
                                                       long nowNanos,
                                                       int maxFailures,
                                                       long baseNanos,
                                                       long maxBackoffNanos) {
        int nextCount = Math.max(1, previousFailures + 1);
        if (nextCount >= maxFailures) {
            return new RestoreAttemptDecision(true, null);
        }
        long backoffNanos = computeRestoreBackoffNanos(nextCount, baseNanos, maxBackoffNanos);
        return new RestoreAttemptDecision(false, new RestoreFailureState(nextCount, nowNanos + backoffNanos));
    }

    private boolean isRestoreRetryReadyFor(UUID playerId, UUID entityId, long now) {
        Map<UUID, RestoreFailureState> perPlayer = restoreFailuresByPlayer.get(playerId);
        if (perPlayer == null) {
            return true;
        }
        RestoreFailureState state = perPlayer.get(entityId);
        return state == null || isRestoreRetryReady(state.nextRetryNanos(), now);
    }

    private boolean isToggleCooldownElapsed(UUID playerId, UUID entityId, long now) {
        Map<UUID, Long> perPlayer = toggleTimestampsByPlayer.get(playerId);
        if (perPlayer == null) {
            return true;
        }
        Long last = perPlayer.get(entityId);
        return last == null || isCooldownElapsed(last, now, TOGGLE_COOLDOWN_NANOS);
    }

    private void recordToggleTimestamp(UUID playerId, UUID entityId, long now) {
        toggleTimestampsByPlayer.computeIfAbsent(playerId, ignored -> new ConcurrentHashMap<>())
                .put(entityId, now);
    }

    private void pruneToggleTimestamps(long now) {
        if (now - lastTogglePrune < TOGGLE_PRUNE_INTERVAL_NANOS) {
            return;
        }
        lastTogglePrune = now;
        prunePendingShowOnReload(now);
        if (!toggleTimestampsByPlayer.isEmpty()) {
            long staleCutoff = TOGGLE_COOLDOWN_NANOS * 2L;
            toggleTimestampsByPlayer.entrySet().removeIf(entry -> {
                entry.getValue().entrySet().removeIf(ts -> now >= ts.getValue()
                        && now - ts.getValue() > staleCutoff);
                return entry.getValue().isEmpty();
            });
        }
        if (!restoreFailuresByPlayer.isEmpty()) {
            long failureStaleCutoff = RESTORE_RETRY_MAX_BACKOFF_NANOS * 2L;
            restoreFailuresByPlayer.entrySet().removeIf(entry -> {
                entry.getValue().entrySet().removeIf(st -> st.getValue() == null
                        || (now >= st.getValue().nextRetryNanos()
                        && now - st.getValue().nextRetryNanos() > failureStaleCutoff));
                return entry.getValue().isEmpty();
            });
        }
    }

    private void clearToggleTimestamp(UUID playerId, UUID entityId) {
        toggleTimestampsByPlayer.computeIfPresent(playerId, (ignored, map) -> {
            map.remove(entityId);
            return map.isEmpty() ? null : map;
        });
    }

    private void clearRestoreFailure(UUID playerId, UUID entityId) {
        restoreFailuresByPlayer.computeIfPresent(playerId, (ignored, map) -> {
            map.remove(entityId);
            return map.isEmpty() ? null : map;
        });
    }

    static boolean shouldHide(double dx, double dy, double dz,
                              double directionX, double directionY, double directionZ,
                              double maxDistanceSquared, double safetyDistanceSquared,
                              double fovDotThreshold) {
        if (!Double.isFinite(dx) || !Double.isFinite(dy) || !Double.isFinite(dz)
                || !Double.isFinite(directionX) || !Double.isFinite(directionY)
                || !Double.isFinite(directionZ) || !Double.isFinite(maxDistanceSquared)
                || !Double.isFinite(safetyDistanceSquared) || !Double.isFinite(fovDotThreshold)
                || maxDistanceSquared < 0.0D || safetyDistanceSquared < 0.0D) {
            return false;
        }

        double distanceSquared = dx * dx + dy * dy + dz * dz;
        double directionLengthSquared = directionX * directionX
                + directionY * directionY + directionZ * directionZ;
        if (!Double.isFinite(distanceSquared) || distanceSquared <= safetyDistanceSquared
                || distanceSquared > maxDistanceSquared || directionLengthSquared <= 0.0) {
            return false;
        }

        double dot = (directionX * dx + directionY * dy + directionZ * dz)
                / Math.sqrt(distanceSquared * directionLengthSquared);
        return Double.isFinite(dot) && dot < fovDotThreshold;
    }

    private boolean isExcluded(Entity entity) {
        return tickExclusionCache.computeIfAbsent(entity.getUniqueId(), ignored -> computeExcluded(entity));
    }

    private boolean computeExcluded(Entity entity) {
        if (!(entity instanceof LivingEntity living) || entity instanceof Player
                || entity instanceof ArmorStand || entity instanceof Boss || entity instanceof NPC
                || entity.isGlowing() || entity.isPersistent() || entity.isInsideVehicle()
                || !entity.isEmpty() || living.isLeashed()) {
            return true;
        }
        if (living instanceof Tameable tameable && tameable.isTamed()) {
            return true;
        }
        if (living instanceof Mob mob && mob.getTarget() != null) {
            return true;
        }
        return living.customName() != null;
    }

    private void hideForPlayer(Player player, Entity entity, Set<UUID> hidden, long now) {
        UUID entityId = entity.getUniqueId();
        UUID playerId = player.getUniqueId();
        if (!hidden.add(entityId)) {
            return;
        }
        clearPendingShowOnReload(entityId, playerId);
        clearRestoreFailure(playerId, entityId);
        playersByHiddenEntity.computeIfAbsent(entityId, ignored -> ConcurrentHashMap.newKeySet()).add(playerId);
        try {
            player.hideEntity(plugin, entity);
            recordToggleTimestamp(playerId, entityId, now);
            totalHideOperations.increment();
        } catch (RuntimeException | LinkageError failure) {
            hidden.remove(entityId);
            removeReverseWatcher(entityId, playerId);
            recordToggleTimestamp(playerId, entityId, now);
            hideFailures.increment();
            noteFailure("hide", entityId, failure, hideFailures.sum());
        }
    }

    private boolean restoreForPlayer(Player player, Entity entity, UUID entityId, Set<UUID> hidden, long now) {
        return restoreForPlayer(player, entity, entityId, hidden, now, true);
    }

    private boolean restoreForPlayer(Player player,
                                     Entity entity,
                                     UUID entityId,
                                     Set<UUID> hidden,
                                     long now,
                                     boolean respectBackoff) {
        UUID playerId = player.getUniqueId();
        if (!hidden.contains(entityId)) {
            clearPendingShowOnReload(entityId, playerId);
            clearRestoreFailure(playerId, entityId);
            return false;
        }
        if (respectBackoff && !isRestoreRetryReadyFor(playerId, entityId, now)) {
            return false;
        }
        clearPendingShowOnReload(entityId, playerId);
        try {
            player.showEntity(plugin, entity);
        } catch (RuntimeException | LinkageError failure) {
            showFailures.increment();
            noteFailure("show", entityId, failure, showFailures.sum());
            Map<UUID, RestoreFailureState> perPlayer = restoreFailuresByPlayer.computeIfAbsent(
                    playerId, ignored -> new ConcurrentHashMap<>());
            RestoreFailureState prevState = perPlayer.get(entityId);
            int prevCount = prevState != null ? prevState.consecutiveFailures() : 0;
            RestoreAttemptDecision decision = evaluateRestoreFailure(
                    prevCount, now, MAX_RESTORE_FAILURES,
                    RESTORE_RETRY_BASE_NANOS, RESTORE_RETRY_MAX_BACKOFF_NANOS);
            if (!respectBackoff || decision.dropTracking()) {
                hidden.remove(entityId);
                removeReverseWatcher(entityId, playerId);
                clearRestoreFailure(playerId, entityId);
            } else {
                perPlayer.put(entityId, decision.nextState());
            }
            recordToggleTimestamp(playerId, entityId, now);
            return false;
        }
        boolean removed = hidden.remove(entityId);
        removeReverseWatcher(entityId, playerId);
        clearRestoreFailure(playerId, entityId);
        recordToggleTimestamp(playerId, entityId, now);
        return removed;
    }

    private void recordHiddenCapHit(Player player, long now) {
        hiddenCapHits.increment();
        long previous = lastCapWarningNanos.get();
        if ((previous == Long.MIN_VALUE || now - previous >= CAP_WARNING_COOLDOWN_NANOS)
                && lastCapWarningNanos.compareAndSet(previous, now)) {
            plugin.getLogger().warning("[EntityCulling] Per-player hidden entity cap ("
                    + MAX_HIDDEN_PER_PLAYER + ") reached for " + player.getName()
                    + "; remaining nearby entities stay visible.");
        }
    }

    private void noteFailure(String action, UUID entityId, Throwable failure, long total) {
        long now = System.nanoTime();
        long last = lastFailureLogNanos.get();
        if (total <= FAILURE_IMMEDIATE_LOGS) {
            lastFailureLogNanos.set(now);
            plugin.getLogger().warning("Entity culling could not " + action + " entity " + entityId
                    + " (" + total + " failures so far): " + failure.getMessage());
            return;
        }
        if ((last == Long.MIN_VALUE || now - last >= FAILURE_LOG_COOLDOWN_NANOS)
                && lastFailureLogNanos.compareAndSet(last, now)) {
            plugin.getLogger().warning("Entity culling could not " + action + " entity " + entityId
                    + " (" + total + " failures so far): " + failure.getMessage());
        }
    }

    private void restoreForPlayer(Player player) {
        restoreForPlayer(player, player.getWorld(), true);
    }

    private void restoreForPlayer(Player player, World world, boolean respectBackoff) {
        UUID playerId = player.getUniqueId();
        Set<UUID> hidden = hiddenEntitiesByPlayer.get(playerId);
        inspectionCursors.remove(playerId);
        restoreOffsets.remove(playerId);
        if (hidden == null) {
            toggleTimestampsByPlayer.remove(playerId);
            restoreFailuresByPlayer.remove(playerId);
            return;
        }
        long now = System.nanoTime();
        for (UUID entityId : new LinkedHashSet<>(hidden)) {
            Entity entity = world.getEntity(entityId);
            if (entity == null) {
                entity = Bukkit.getEntity(entityId);
            }
            if (entity == null) {
                if (hidden.remove(entityId)) {
                    removeReverseWatcher(entityId, playerId);
                    markPendingShowOnReload(entityId, playerId);
                    clearToggleTimestamp(playerId, entityId);
                    clearRestoreFailure(playerId, entityId);
                }
                continue;
            }
            restoreForPlayer(player, entity, entityId, hidden, now, respectBackoff);
        }
        removeEmptyPlayerState(playerId, hidden);
    }

    private void restoreAllEntities() {
        for (UUID playerId : Set.copyOf(hiddenEntitiesByPlayer.keySet())) {
            Player player = Bukkit.getPlayer(playerId);
            if (player != null && player.isOnline()) {
                restoreForPlayer(player, player.getWorld(), false);
            } else {
                clearPlayerHiddenState(playerId);
                inspectionCursors.remove(playerId);
                restoreOffsets.remove(playerId);
            }
        }
        playersByHiddenEntity.clear();
        toggleTimestampsByPlayer.clear();
        restoreFailuresByPlayer.clear();
    }

    private void removeReverseWatcher(UUID entityId, UUID playerId) {
        playersByHiddenEntity.computeIfPresent(entityId, (ignored, watchers) -> {
            watchers.remove(playerId);
            return watchers.isEmpty() ? null : watchers;
        });
    }

    private void markPendingShowOnReload(UUID entityId, UUID playerId) {
        long now = System.nanoTime();
        if (pendingShowOnReload.size() >= PENDING_SHOW_LIMIT && !pendingShowOnReload.containsKey(entityId)) {
            prunePendingShowOnReload(now);
        }
        if (pendingShowOnReload.size() < PENDING_SHOW_LIMIT || pendingShowOnReload.containsKey(entityId)) {
            pendingShowOnReload.computeIfAbsent(entityId, ignored -> new ConcurrentHashMap<>()).put(playerId, now);
        }
    }

    private void clearPendingShowOnReload(UUID entityId, UUID playerId) {
        pendingShowOnReload.computeIfPresent(entityId, (ignored, watchers) -> {
            watchers.remove(playerId);
            return watchers.isEmpty() ? null : watchers;
        });
    }

    private void clearPlayerPendingShow(UUID playerId) {
        pendingShowOnReload.entrySet().removeIf(entry -> {
            entry.getValue().remove(playerId);
            return entry.getValue().isEmpty();
        });
    }

    private void prunePendingShowOnReload(long now) {
        prunePendingShowEntries(pendingShowOnReload, now, PENDING_SHOW_TTL_NANOS,
                playerId -> Bukkit.getPlayer(playerId) != null);
    }

    static int prunePendingShowEntries(Map<UUID, Map<UUID, Long>> pending,
                                       long nowNanos,
                                       long ttlNanos,
                                       Predicate<UUID> playerPresent) {
        if (pending == null || pending.isEmpty()) {
            return 0;
        }
        int before = pending.size();
        pending.entrySet().removeIf(entry -> {
            Map<UUID, Long> watchers = entry.getValue();
            watchers.entrySet().removeIf(watcher -> !playerPresent.test(watcher.getKey())
                    || (nowNanos - watcher.getValue() >= ttlNanos));
            return watchers.isEmpty();
        });
        return Math.max(0, before - pending.size());
    }

    private void clearPlayerHiddenState(UUID playerId) {
        toggleTimestampsByPlayer.remove(playerId);
        restoreFailuresByPlayer.remove(playerId);
        clearPlayerPendingShow(playerId);
        Set<UUID> removed = hiddenEntitiesByPlayer.remove(playerId);
        if (removed != null) {
            for (UUID entityId : Set.copyOf(removed)) {
                removeReverseWatcher(entityId, playerId);
            }
        }
    }

    private void removeEmptyPlayerState(UUID playerId, Set<UUID> hidden) {
        if (hidden.isEmpty()) {
            hiddenEntitiesByPlayer.remove(playerId, hidden);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGameModeChange(PlayerGameModeChangeEvent event) {
        if (event.getNewGameMode() == GameMode.SPECTATOR) {
            restoreForPlayer(event.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        clearPlayerHiddenState(playerId);
        inspectionCursors.remove(playerId);
        restoreOffsets.remove(playerId);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerChangedWorld(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        restoreForPlayer(player, event.getFrom(), false);
        toggleTimestampsByPlayer.remove(player.getUniqueId());
        restoreFailuresByPlayer.remove(player.getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerRespawn(PlayerRespawnEvent event) {
        restoreForPlayer(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityTarget(EntityTargetLivingEntityEvent event) {
        if (event.getTarget() == null || playersByHiddenEntity.isEmpty()) {
            return;
        }
        Entity entity = event.getEntity();
        UUID entityId = entity.getUniqueId();
        if (!playersByHiddenEntity.containsKey(entityId)) {
            return;
        }
        if (event.getTarget() instanceof Player targetPlayer
                && isEntityHiddenFromPlayer(entityId, targetPlayer.getUniqueId())) {
            event.setCancelled(true);
        }
        releaseHiddenEntity(entity, true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityDamageByEntity(EntityDamageByEntityEvent event) {
        if (playersByHiddenEntity.isEmpty()) {
            return;
        }
        Entity damager = event.getDamager();
        Entity attacker = resolveAttacker(damager);
        Entity victim = event.getEntity();

        if (victim instanceof Player victimPlayer) {
            UUID victimId = victimPlayer.getUniqueId();
            if (isEntityHiddenFromPlayer(damager.getUniqueId(), victimId)
                    || (attacker != null && isEntityHiddenFromPlayer(attacker.getUniqueId(), victimId))) {
                event.setCancelled(true);
            }
        }
        if (playersByHiddenEntity.containsKey(damager.getUniqueId())) {
            releaseHiddenEntity(damager, true);
        }
        if (attacker != null && attacker != damager && playersByHiddenEntity.containsKey(attacker.getUniqueId())) {
            releaseHiddenEntity(attacker, true);
        }
        if (playersByHiddenEntity.containsKey(victim.getUniqueId())) {
            releaseHiddenEntity(victim, true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onProjectileLaunch(ProjectileLaunchEvent event) {
        if (playersByHiddenEntity.isEmpty()) {
            return;
        }
        if (event.getEntity().getShooter() instanceof Entity shooter
                && playersByHiddenEntity.containsKey(shooter.getUniqueId())) {
            releaseHiddenEntity(shooter, true);
        }
    }

    private boolean isEntityHiddenFromPlayer(UUID entityId, UUID playerId) {
        Set<UUID> watchers = playersByHiddenEntity.get(entityId);
        return watchers != null && watchers.contains(playerId);
    }

    private static Entity resolveAttacker(Entity damager) {
        if (damager instanceof Projectile projectile && projectile.getShooter() instanceof Entity shooter) {
            return shooter;
        }
        return damager;
    }

    @EventHandler(priority = EventPriority.NORMAL)
    public void onEntityDeath(EntityDeathEvent event) {
        releaseHiddenEntity(event.getEntity(), true);
    }

    public Listener createPaperListenerIfSupported() {
        try {
            Class.forName("com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent",
                    false, plugin.getClass().getClassLoader());
            return new PaperEntityCullingListener(this);
        } catch (ClassNotFoundException | LinkageError ignored) {
            return null;
        }
    }

    void handleEntityRemoved(Entity entity) {
        if (entity instanceof LivingEntity && !(entity instanceof Player) && !(entity instanceof ArmorStand)) {
            releaseHiddenEntity(entity, true);
        }
    }

    @EventHandler(priority = EventPriority.NORMAL)
    public void onEntitiesUnload(EntitiesUnloadEvent event) {
        if (playersByHiddenEntity.isEmpty()) {
            return;
        }
        for (Entity entity : event.getEntities()) {
            if (!(entity instanceof LivingEntity) || entity instanceof Player || entity instanceof ArmorStand) {
                continue;
            }
            releaseHiddenEntity(entity, true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntitiesLoad(EntitiesLoadEvent event) {
        if (pendingShowOnReload.isEmpty()) {
            return;
        }
        for (Entity entity : event.getEntities()) {
            Map<UUID, Long> watchers = pendingShowOnReload.remove(entity.getUniqueId());
            if (watchers == null || watchers.isEmpty()) {
                continue;
            }
            for (UUID playerId : watchers.keySet()) {
                Player player = Bukkit.getPlayer(playerId);
                if (player != null && player.isOnline()) {
                    try {
                        player.showEntity(plugin, entity);
                    } catch (RuntimeException | LinkageError failure) {
                        showFailures.increment();
                    }
                }
            }
        }
    }

    private void releaseHiddenEntity(Entity entity, boolean sendShowPacket) {
        UUID entityId = entity.getUniqueId();
        pendingShowOnReload.remove(entityId);
        Set<UUID> watchers = playersByHiddenEntity.remove(entityId);
        if (watchers == null || watchers.isEmpty()) {
            return;
        }
        for (UUID playerId : watchers) {
            clearToggleTimestamp(playerId, entityId);
            clearRestoreFailure(playerId, entityId);
            Set<UUID> hidden = hiddenEntitiesByPlayer.get(playerId);
            if (hidden == null || !hidden.remove(entityId)) {
                continue;
            }
            if (sendShowPacket) {
                Player player = Bukkit.getPlayer(playerId);
                if (player != null && player.isOnline()) {
                    try {
                        player.showEntity(plugin, entity);
                    } catch (RuntimeException | LinkageError failure) {
                        showFailures.increment();
                    }
                }
            }
            removeEmptyPlayerState(playerId, hidden);
        }
    }

    public int trimCaches() {
        if (!Bukkit.isPrimaryThread()) {
            return 0;
        }
        int before = hiddenEntitiesByPlayer.size() + playersByHiddenEntity.size()
                + pendingShowOnReload.size() + inspectionCursors.size()
                + toggleTimestampsByPlayer.size() + restoreFailuresByPlayer.size()
                + restoreOffsets.size();
        if (!enabled) {
            restoreAllEntities();
        }
        List<UUID> stalePlayers = new ArrayList<>();
        for (Map.Entry<UUID, Set<UUID>> entry : hiddenEntitiesByPlayer.entrySet()) {
            if (entry.getValue().isEmpty() || Bukkit.getPlayer(entry.getKey()) == null) {
                stalePlayers.add(entry.getKey());
            }
        }
        for (UUID playerId : stalePlayers) {
            clearPlayerHiddenState(playerId);
            inspectionCursors.remove(playerId);
            restoreOffsets.remove(playerId);
        }
        playersByHiddenEntity.entrySet().removeIf(entry -> {
            entry.getValue().removeIf(playerId -> !hiddenEntitiesByPlayer.containsKey(playerId));
            return entry.getValue().isEmpty();
        });
        long now = System.nanoTime();
        prunePendingShowOnReload(now);
        long staleCutoffNanos = TOGGLE_COOLDOWN_NANOS * 2L;
        toggleTimestampsByPlayer.entrySet().removeIf(entry -> {
            if (Bukkit.getPlayer(entry.getKey()) == null) {
                return true;
            }
            entry.getValue().entrySet().removeIf(ts ->
                    now >= ts.getValue() && now - ts.getValue() > staleCutoffNanos);
            return entry.getValue().isEmpty();
        });
        long failureStaleCutoff = RESTORE_RETRY_MAX_BACKOFF_NANOS * 2L;
        restoreFailuresByPlayer.entrySet().removeIf(entry -> {
            if (Bukkit.getPlayer(entry.getKey()) == null) {
                return true;
            }
            entry.getValue().entrySet().removeIf(st -> st.getValue() == null
                    || (now >= st.getValue().nextRetryNanos()
                    && now - st.getValue().nextRetryNanos() > failureStaleCutoff));
            return entry.getValue().isEmpty();
        });
        inspectionCursors.keySet().removeIf(playerId -> Bukkit.getPlayer(playerId) == null);
        restoreOffsets.keySet().removeIf(playerId -> Bukkit.getPlayer(playerId) == null);
        int after = hiddenEntitiesByPlayer.size() + playersByHiddenEntity.size()
                + pendingShowOnReload.size() + inspectionCursors.size()
                + toggleTimestampsByPlayer.size() + restoreFailuresByPlayer.size()
                + restoreOffsets.size();
        return Math.max(0, before - after);
    }

    public int getCulledEntityCount() {
        int count = 0;
        for (Set<UUID> hidden : hiddenEntitiesByPlayer.values()) {
            count += hidden.size();
        }
        return count;
    }

    private static double finiteClamp(double value, double fallback, double min, double max) {
        if (!Double.isFinite(value)) {
            value = fallback;
        }
        return Math.max(min, Math.min(max, value));
    }

    public Map<UUID, Set<UUID>> getHiddenEntitiesSnapshot() {
        Map<UUID, Set<UUID>> snapshot = new HashMap<>();
        for (Map.Entry<UUID, Set<UUID>> entry : hiddenEntitiesByPlayer.entrySet()) {
            snapshot.put(entry.getKey(), Set.copyOf(entry.getValue()));
        }
        return Collections.unmodifiableMap(snapshot);
    }

    private static final class PlayerScanCursor {
        private int chunkIndex;
        private int entityIndex;
        private UUID lastEntityId;
    }

    record RestoreFailureState(int consecutiveFailures, long nextRetryNanos) {
    }

    record RestoreAttemptDecision(boolean dropTracking, RestoreFailureState nextState) {
    }
}
