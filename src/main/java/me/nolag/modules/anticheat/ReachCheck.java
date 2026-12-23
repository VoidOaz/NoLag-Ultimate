package me.nolag.modules.anticheat;

import me.nolag.NoLag;
import me.nolag.platform.SchedulerAdapter;
import me.nolag.text.AdventureText;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityTargetLivingEntityEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerToggleSneakEvent;
import org.bukkit.event.player.PlayerVelocityEvent;
import org.bukkit.event.world.EntitiesUnloadEvent;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.logging.Logger;

public final class ReachCheck implements Listener {
    private static final int MAX_CHANNEL_RECOVERIES = 5;
    private static final String BYPASS_PERMISSION = "nolag.anticheat.bypass";
    private static final long TICK_NANOS = TimeUnit.MILLISECONDS.toNanos(50L);
    private static final long ATTACK_PACKET_MAX_AGE_NANOS = TimeUnit.MILLISECONDS.toNanos(650L);
    private static final long TARGET_RING_EXPIRY_NANOS = TimeUnit.SECONDS.toNanos(5L);
    private static final long TARGET_RING_PRUNE_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(5L);
    private static final long TARGET_RING_PRUNE_INTERVAL_TICKS = 100L;
    private static final long TARGET_SNAPSHOT_MIN_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(35L);
    private static final double TARGET_SNAPSHOT_FAST_DELTA_SQ = 0.04D;
    private static final int TARGET_HISTORY_CAPACITY = 16;
    private static final int TARGET_RING_SOFT_MAX = 256;
    private static final int TARGET_RING_EVICT_BATCH = 64;
    private static final long TELEPORT_GRACE_NANOS = TimeUnit.MILLISECONDS.toNanos(1200L);

    private static final long DEFAULT_KNOCKBACK_GRACE_NANOS = TimeUnit.MILLISECONDS.toNanos(120L);
    private static final long ALERT_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(2L);
    private static final long CLEAN_DECAY_NANOS = TimeUnit.SECONDS.toNanos(3L);
    private static final long KEEP_ALIVE_EXPIRY_NANOS = TimeUnit.SECONDS.toNanos(30L);
    private static final long COMBAT_SNAPSHOT_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(5L);
    private static final long COMBAT_VIEW_HISTORY_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(3L);
    private static final int KEEP_ALIVE_CAPACITY = 8;
    private static final int PENDING_ATTACK_CAPACITY = 16;
    private static final int PING_SAMPLE_COUNT = 5;
    private static final int MIN_PING_SAMPLES = 3;
    private static final int GROSS_CANCEL_MAX_PING = 150;
    private static final double DEFAULT_GROSS_REACH_MARGIN = 1.5D;
    private static final double DEFAULT_BASE_REACH = 3.05D;
    private static final double MAX_PING_COMPENSATION = 0.08D;
    private static final int ATTACKER_HISTORY_CAPACITY = 6;
    private static final long ATTACKER_VIEW_WINDOW_MAX_NANOS = TimeUnit.MILLISECONDS.toNanos(250L);
    private static final double VIEW_EXPAND_XZ = 0.28D;
    private static final double VIEW_EXPAND_Y = 0.40D;
    private static final Attribute INTERACTION_RANGE_ATTRIBUTE = resolveInteractionRangeAttribute();
    private static final AtomicBoolean ACCESSOR_FAILURE_LOGGED = new AtomicBoolean();
    private static final AtomicBoolean PACKET_READ_FAILURE_LOGGED = new AtomicBoolean();
    private static final MethodType OBJECT_ACCESSOR_TYPE = MethodType.methodType(Object.class, Object.class);
    private static final MethodType INT_ACCESSOR_TYPE = MethodType.methodType(int.class, Object.class);
    private static final MethodType LONG_ACCESSOR_TYPE = MethodType.methodType(long.class, Object.class);

    private final SchedulerAdapter scheduler;
    private final NlacNettyBridge nettyBridge;
    private final NlacLagGuard lagGuard;
    private final Logger logger;
    private final Map<UUID, PlayerData> playerData = new ConcurrentHashMap<>();
    private final Map<UUID, TargetHistoryRing> targetSnapshots = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<UUID> targetSnapshotOrder = new ConcurrentLinkedQueue<>();
    private final Map<UUID, Long> recentCombatVictims = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> totalCheckViolations = new ConcurrentHashMap<>();
    private final AtomicLong detections = new AtomicLong();
    private final AtomicLong kicks = new AtomicLong();
    private final AtomicLong lastTargetPruneNanos = new AtomicLong(Long.MIN_VALUE);
    private final AtomicBoolean targetPruneRunning = new AtomicBoolean();
    private final AtomicBoolean foliaCancelNoticeLogged = new AtomicBoolean();
    private volatile SchedulerAdapter.TaskHandle targetPruneTask;
    private volatile Settings settings = Settings.disabled();
    private volatile boolean enabled;

    ReachCheck(NoLag plugin, NlacNettyBridge nettyBridge, NlacLagGuard lagGuard) {
        this.scheduler = plugin.getSchedulerAdapter();
        this.nettyBridge = Objects.requireNonNull(nettyBridge, "nettyBridge cannot be null");
        this.lagGuard = Objects.requireNonNull(lagGuard, "lagGuard cannot be null");
        this.logger = plugin.getLogger();
    }

    public synchronized void reload(boolean anticheatEnabled, FileConfiguration config) {
        SchedulerAdapter.TaskHandle previousTask = targetPruneTask;
        targetPruneTask = null;
        if (previousTask != null) previousTask.cancel();
        settings = Settings.load(config, anticheatEnabled);
        enabled = settings.enabled();
        if (!enabled) {
            stop();
            return;
        }
        if (settings.cancelGrossReach() && isFolia() && foliaCancelNoticeLogged.compareAndSet(false, true)) {
            logger.info("[NLAC] Reach gross-reach pre-damage cancellation is disabled on Folia because "
                    + "attacker state cannot be safely read synchronously from the target region thread; "
                    + "reach detection and kicks remain active.");
        }
        if (!enabled || scheduler == null) return;
        targetPruneTask = scheduler.runGlobalTimer(
                () -> pruneTargetSnapshots(null, System.nanoTime()),
                TARGET_RING_PRUNE_INTERVAL_TICKS,
                TARGET_RING_PRUNE_INTERVAL_TICKS);
        scheduler.runGlobal(() -> {
            if (!isEnabled()) return;
            Player[] onlinePlayers = Bukkit.getOnlinePlayers().toArray(Player[]::new);
            for (Player player : onlinePlayers) {
                scheduler.runEntity(player, () -> {
                    if (isEnabled()) {
                        track(player);
                    }
                });
            }
        });
    }

    public synchronized void stop() {
        enabled = false;
        SchedulerAdapter.TaskHandle task = targetPruneTask;
        targetPruneTask = null;
        if (task != null) {
            task.cancel();
        }
        for (PlayerData data : playerData.values()) retire(data);
        playerData.clear();
        targetSnapshots.clear();
        targetSnapshotOrder.clear();
        recentCombatVictims.clear();
        lastTargetPruneNanos.set(Long.MIN_VALUE);
        targetPruneRunning.set(false);
    }

    public boolean isEnabled() {
        return enabled && settings.enabled();
    }

    public int getTrackedPlayerCount() {
        return playerData.size();
    }

    public int getInjectedPlayerCount() {
        int count = 0;
        for (PlayerData data : playerData.values()) {
            if (data.active && nettyBridge.isInstalled(data.playerId)) count++;
        }
        return count;
    }

    public long getDetectionCount() {
        return detections.get();
    }

    public Map<String, Integer> getCheckViolationCounts() {
        Map<String, Integer> totals = new TreeMap<>();
        for (Map.Entry<String, LongAdder> entry : totalCheckViolations.entrySet()) {
            totals.put(entry.getKey(), (int) Math.min(Integer.MAX_VALUE, entry.getValue().sum()));
        }
        return totals;
    }

    private void recordCheckViolation(PlayerData data, String check) {
        data.incrementCheck(check);
        totalCheckViolations.computeIfAbsent(check, ignored -> new LongAdder()).increment();
    }

    public long getKickCount() {
        return kicks.get();
    }

    public int getViolationLevel(UUID playerId) {
        PlayerData data = playerData.get(playerId);
        return data == null ? 0 : data.violationLevel.get();
    }

    public long getTotalViolationLevel() {
        long total = 0L;
        for (PlayerData data : playerData.values()) {
            if (data.active) {
                total += data.violationLevel.get();
            }
        }
        return total;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (scheduler != null) {
            scheduler.runEntity(player, () -> track(player));
        } else {
            track(player);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        removeTargetSnapshot(playerId);
        recentCombatVictims.remove(playerId);
        PlayerData data = playerData.remove(playerId);
        if (data != null) retire(data);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityDeath(EntityDeathEvent event) {
        if (!(event.getEntity() instanceof Player)) {
            UUID entityId = event.getEntity().getUniqueId();
            removeTargetSnapshot(entityId);
            recentCombatVictims.remove(entityId);
        }
    }

    public Listener createPaperListenerIfSupported() {
        try {
            ClassLoader loader = ReachCheck.class.getClassLoader();
            Class.forName("com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent", false, loader);
            Class.forName("io.papermc.paper.event.entity.EntityMoveEvent", false, loader);
            return new PaperReachCheckListener(this);
        } catch (ClassNotFoundException | LinkageError ignored) {
            return null;
        }
    }

    void handleEntityRemoved(Entity entity) {
        if (entity != null && !(entity instanceof Player)) {
            UUID entityId = entity.getUniqueId();
            removeTargetSnapshot(entityId);
            recentCombatVictims.remove(entityId);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntitiesUnload(EntitiesUnloadEvent event) {
        for (Entity entity : event.getEntities()) {
            if (!(entity instanceof Player)) {
                UUID entityId = entity.getUniqueId();
                removeTargetSnapshot(entityId);
                recentCombatVictims.remove(entityId);
            }
        }
    }

    private void removeTargetSnapshot(UUID targetId) {
        if (targetId != null && targetSnapshots.remove(targetId) != null) {
            targetSnapshotOrder.remove(targetId);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        PlayerData data = playerData.get(event.getPlayer().getUniqueId());
        if (data != null) resetTransientState(data, TELEPORT_GRACE_NANOS);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        PlayerData data = playerData.get(event.getPlayer().getUniqueId());
        if (data != null) resetTransientState(data, TELEPORT_GRACE_NANOS);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        PlayerData data = playerData.get(event.getPlayer().getUniqueId());
        if (data != null) resetTransientState(data, TELEPORT_GRACE_NANOS);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onVelocity(PlayerVelocityEvent event) {
        PlayerData data = playerData.get(event.getPlayer().getUniqueId());
        if (data == null) return;
        markGrace(data, settings.knockbackGraceNanos());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPreDamageCancel(EntityDamageByEntityEvent event) {
        if (!isEnabled() || !settings.cancelGrossReach() || isFolia()) return;
        if (!(event.getDamager() instanceof Player attacker)) return;
        PlayerData data = playerData.get(attacker.getUniqueId());
        if (data == null || !data.active || event.getCause() != EntityDamageEvent.DamageCause.ENTITY_ATTACK) return;
        long now = System.nanoTime();
        long graceUntil = data.graceUntilNanos;
        boolean inGrace = graceUntil != Long.MIN_VALUE && now - graceUntil < 0L;
        if (inGrace || lagGuard.isUnstable(now)) return;
        Entity victim = event.getEntity();
        if (!victim.getWorld().equals(attacker.getWorld())) return;
        if (victim instanceof org.bukkit.entity.ComplexEntityPart || victim instanceof org.bukkit.entity.EnderDragon) {
            return;
        }
        if (attacker.hasPermission(BYPASS_PERMISSION)
                || attacker.getGameMode() == GameMode.CREATIVE
                || attacker.getGameMode() == GameMode.SPECTATOR) {
            return;
        }
        boolean mounted = attacker.getVehicle() != null || victim.getVehicle() != null;
        if (mounted) {
            return;
        }
        int pingMillis = data.pingMillis(Math.max(0, Math.min(1000, attacker.getPing())));
        if (pingMillis > GROSS_CANCEL_MAX_PING) return;

        Location eye = attacker.getEyeLocation();
        double baseReach = resolveBaseReach(attacker);
        TargetSnapshot liveTarget = createTargetSnapshot(victim);
        long rewindNanos = Math.min(settings.rewindMaxNanos(),
                TimeUnit.MILLISECONDS.toNanos(pingMillis + 150L));
        List<TargetSnapshot> candidates = collectRewoundSnapshots(liveTarget, now, rewindNanos);
        double nearestDistance = Double.MAX_VALUE;
        for (int i = 0, size = candidates.size(); i < size; i++) {
            nearestDistance = Math.min(nearestDistance,
                    distanceToBox(eye.getX(), eye.getY(), eye.getZ(), candidates.get(i)));
        }
        double velocitySlack = Math.min(0.35D,
                Math.hypot(liveTarget.velocityX(), liveTarget.velocityZ()) * (pingMillis / 50.0D + 1.0D));
        double legalReach = baseReach + settings.distanceTolerance() + velocitySlack;
        if (!shouldCancelGrossReach(nearestDistance, legalReach, settings.grossReachMargin(), pingMillis)) {
            return;
        }
        event.setCancelled(true);
        handleAttack(data, attacker, victim, now);
    }

    static boolean shouldCancelGrossReach(double nearestRewoundDistance,
                                          double legalReach,
                                          double grossReachMargin,
                                          int pingMillis) {
        if (!Double.isFinite(nearestRewoundDistance) || !Double.isFinite(legalReach)
                || !Double.isFinite(grossReachMargin) || pingMillis > GROSS_CANCEL_MAX_PING) {
            return false;
        }
        return nearestRewoundDistance > legalReach + grossReachMargin;
    }

    private double resolveBaseReach(Player player) {
        AttributeInstance interactionRange = getInteractionRange(player);
        double configuredReach = settings.baseReach();
        double attributeReach = interactionRange == null ? configuredReach : interactionRange.getValue();
        return clamp(Math.max(configuredReach, attributeReach), configuredReach, 16.0D);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityDamage(EntityDamageByEntityEvent event) {
        if (event.isCancelled() || !(event.getDamager() instanceof Player attacker)) return;
        if (event.getCause() != EntityDamageEvent.DamageCause.ENTITY_ATTACK) return;
        handleAttack(playerData.get(attacker.getUniqueId()), attacker, event.getEntity(), System.nanoTime());
    }

    private void handleAttack(PlayerData data, Player attacker, Entity victim, long now) {
        if (data == null || !isEnabled() || !data.active) return;
        recentCombatVictims.put(victim.getUniqueId(), now);
        int targetEntityId = victim.getEntityId();
        AttackSample attack = data.consumeAttack(targetEntityId, now);
        if (attack == null) {
            if (!nettyBridge.isBukkitFallbackActive(attacker.getUniqueId())) return;
            attack = new AttackSample(targetEntityId, now, data.nextAttackSequence());
        }
        captureAttackSnapshots(data, attack, attacker, victim);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        if (!isEnabled() || !event.hasChangedPosition()) return;
        Player player = event.getPlayer();
        UUID playerId = player.getUniqueId();
        long now = System.nanoTime();
        Location to = event.getTo();
        maybeRecordCombatVictimSnapshot(player, playerId, event.getFrom(), to, now);
        PlayerData data = playerData.get(playerId);
        if (data != null) {
            updateMovementSnapshot(data, to, now);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onToggleSneak(PlayerToggleSneakEvent event) {
        if (!isEnabled()) return;
        Player player = event.getPlayer();
        PlayerData data = playerData.get(player.getUniqueId());
        if (!current(data)
                || player.hasPermission(BYPASS_PERMISSION)
                || player.getGameMode() == GameMode.SPECTATOR
                || player.getGameMode() == GameMode.CREATIVE) {
            return;
        }
        long now = System.nanoTime();
        long lastAttack = data.lastAttackAtNanos;
        if (lastAttack != Long.MIN_VALUE && now - lastAttack <= COMBAT_VIEW_HISTORY_WINDOW_NANOS) {
            Location eye = player.getEyeLocation();
            if (eye.getWorld() != null) {
                data.recordViewFromAngles(eye.getWorld().getUID(),
                        eye.getX(), eye.getY(), eye.getZ(), eye.getYaw(), eye.getPitch(), now);
            }
        }
    }

    void handleEntityMove(LivingEntity entity, Location from, Location to, boolean changedPosition) {
        if (!isEnabled() || recentCombatVictims.isEmpty() || !changedPosition || entity == null) return;
        maybeRecordCombatVictimSnapshot(entity, entity.getUniqueId(), from, to, System.nanoTime());
    }

    private void maybeRecordCombatVictimSnapshot(Entity target, UUID targetId, Location from, Location to, long now) {
        Long combatAt = recentCombatVictims.get(targetId);
        if (combatAt == null) return;
        if (now - combatAt > COMBAT_SNAPSHOT_WINDOW_NANOS) {
            recentCombatVictims.remove(targetId, combatAt);
            return;
        }
        TargetHistoryRing ring = targetSnapshots.get(targetId);
        if (ring != null && ring.lastUpdatedNanos() != Long.MIN_VALUE
                && now - ring.lastUpdatedNanos() < TARGET_SNAPSHOT_MIN_INTERVAL_NANOS
                && from.getWorld() == to.getWorld()
                && from.distanceSquared(to) < TARGET_SNAPSHOT_FAST_DELTA_SQ) {
            return;
        }
        recordTargetSnapshot(createTargetSnapshot(target));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityTarget(EntityTargetLivingEntityEvent event) {
        if (!isEnabled() || !(event.getTarget() instanceof Player)) return;
        Entity entity = event.getEntity();
        long now = System.nanoTime();
        recentCombatVictims.put(entity.getUniqueId(), now);
        recordTargetSnapshot(createTargetSnapshot(entity));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onKick(PlayerKickEvent event) {
        if (!event.isCancelled()) return;
        PlayerData data = playerData.get(event.getPlayer().getUniqueId());
        if (data != null) {
            data.lastKickCancelled = true;
            data.enforcementScheduled.set(false);
        }
    }

    private void track(Player player) {
        if (!isEnabled() || !player.isOnline()) return;
        UUID id = player.getUniqueId();
        PlayerData existing = playerData.get(id);
        if (existing != null && existing.active && existing.player == player) return;
        PlayerData data = new PlayerData(player);
        PlayerData previous = playerData.put(id, data);
        if (previous != null) retire(previous);
        updateMovementSnapshot(data, player.getLocation(), System.nanoTime());
        recordTargetSnapshot(createTargetSnapshot(player));
        nettyBridge.registerReach(player, this, data);
    }

    private void updateMovementSnapshot(PlayerData data, Location location, long now) {
        if (!current(data) || location == null || location.getWorld() == null) return;
        Player player = data.player;
        if (!player.isOnline()) {
            playerData.remove(data.playerId, data);
            retire(data);
            return;
        }
        if (player.hasPermission(BYPASS_PERMISSION)
                || player.getGameMode() == GameMode.SPECTATOR
                || player.getGameMode() == GameMode.CREATIVE) {
            data.clearMovementState();
            data.clearViewHistory();
            if (data.violationLevel.get() > 0 && isDecayDue(data, now)) decayViolationLevel(data, now);
            return;
        }
        UUID worldId = location.getWorld().getUID();
        double locX = location.getX();
        double locY = location.getY();
        double locZ = location.getZ();
        data.updateMovementState(worldId, locX, locY, locZ, now);
        long lastAttack = data.lastAttackAtNanos;
        if (lastAttack != Long.MIN_VALUE && now - lastAttack <= COMBAT_VIEW_HISTORY_WINDOW_NANOS) {
            data.recordViewFromAngles(worldId, locX, locY + player.getEyeHeight(), locZ,
                    location.getYaw(), location.getPitch(), now);
        }
        if (data.violationLevel.get() > 0 && isDecayDue(data, now)) decayViolationLevel(data, now);
    }

    private static boolean isDecayDue(PlayerData data, long now) {
        long lastDecay = data.lastCleanDecayNanos;
        return lastDecay == Long.MIN_VALUE || (now - lastDecay) >= CLEAN_DECAY_NANOS;
    }

    private void captureAttackSnapshots(PlayerData data, AttackSample attack, Player attacker, Entity target) {
        if (!current(data)) return;
        if (!isFolia()) {
            if (!attacker.isOnline() || attacker.hasPermission(BYPASS_PERMISSION)
                    || attacker.getGameMode() == GameMode.CREATIVE
                    || attacker.getGameMode() == GameMode.SPECTATOR) {
                return;
            }
            PlayerSnapshot source = createPlayerSnapshot(data, attacker);
            long attackAge = source.capturedAtNanos() - attack.receivedAtNanos();
            if (attackAge < 0L || attackAge > TimeUnit.MILLISECONDS.toNanos(450L)) {
                return;
            }
            if (!target.isValid()) return;
            TargetSnapshot victim = createTargetSnapshot(target);
            recordTargetSnapshot(victim);
            evaluateAttack(data, attack, source, victim, 0L);
            return;
        }

        UUID targetId = target.getUniqueId();
        UUID targetWorldId = target.getWorld().getUID();
        TargetSnapshot capturedVictim = target.isValid() ? createTargetSnapshot(target) : null;
        if (capturedVictim != null) {
            recordTargetSnapshot(capturedVictim);
        } else {
            TargetHistoryRing ring = targetSnapshots.get(targetId);
            capturedVictim = ring != null ? ring.latestInWorld(targetWorldId) : null;
        }
        if (capturedVictim == null) {
            return;
        }
        final TargetSnapshot victim = capturedVictim;
        scheduler.runEntity(attacker, () -> {
            if (!current(data) || !attacker.isOnline()
                    || attacker.hasPermission(BYPASS_PERMISSION)
                    || attacker.getGameMode() == GameMode.CREATIVE
                    || attacker.getGameMode() == GameMode.SPECTATOR) {
                return;
            }
            PlayerSnapshot source = createPlayerSnapshot(data, attacker);
            long attackAge = source.capturedAtNanos() - attack.receivedAtNanos();
            if (attackAge < 0L || attackAge > TimeUnit.MILLISECONDS.toNanos(450L)) {
                return;
            }
            long captureSkew = Math.max(0L, Math.abs(source.capturedAtNanos() - victim.capturedAtNanos()));
            if (captureSkew <= TimeUnit.MILLISECONDS.toNanos(250L)) {
                evaluateAttack(data, attack, source, victim, captureSkew);
            }
        });
    }

    private boolean isFolia() {
        return scheduler != null && scheduler.isFolia();
    }

    private PlayerSnapshot createPlayerSnapshot(PlayerData data, Player player) {
        long now = System.nanoTime();
        Location location = player.getLocation();
        UUID worldId = location.getWorld().getUID();
        double eyeX = location.getX();
        double eyeY = location.getY() + player.getEyeHeight();
        double eyeZ = location.getZ();
        float yaw = location.getYaw();
        float pitch = location.getPitch();
        double pitchRad = Math.toRadians(pitch);
        double yawRad = Math.toRadians(yaw);
        double xz = Math.cos(pitchRad);
        double dirX = -xz * Math.sin(yawRad);
        double dirY = -Math.sin(pitchRad);
        double dirZ = xz * Math.cos(yawRad);
        data.recordView(worldId, eyeX, eyeY, eyeZ, dirX, dirY, dirZ, now);
        Vector velocity = player.getVelocity();
        AttributeInstance interactionRange = getInteractionRange(player);
        double configuredReach = settings.baseReach();
        double attributeReach = interactionRange == null ? configuredReach : interactionRange.getValue();
        double baseReach = clamp(Math.max(configuredReach, attributeReach), configuredReach, 16.0D);
        int apiPing = Math.max(0, Math.min(1000, player.getPing()));
        MovementSnapshot movement = data.snapshotMovement();
        return new PlayerSnapshot(worldId, eyeX, eyeY, eyeZ, dirX, dirY, dirZ,
                location.getX(), location.getY(), location.getZ(), yaw, pitch,
                velocity.getX(), velocity.getZ(), player.getGameMode(),
                data.pingMillis(apiPing), movement, now, baseReach);
    }

    private TargetSnapshot createTargetSnapshot(Entity target) {
        BoundingBox box = target.getBoundingBox();
        UUID worldId = target.getWorld().getUID();
        double x = target.getX();
        double y = target.getY();
        double z = target.getZ();
        long now = System.nanoTime();
        TargetHistoryRing ring = targetSnapshots.get(target.getUniqueId());
        TargetSnapshot previous = ring == null ? null : ring.latestInWorld(worldId);
        double velocityX;
        double velocityY;
        double velocityZ;
        if (previous != null && (now - previous.capturedAtNanos()) > TimeUnit.MILLISECONDS.toNanos(5L)) {
            double ticks = clamp((now - previous.capturedAtNanos()) / (double) TICK_NANOS, 0.5D, 20.0D);
            velocityX = clamp((x - previous.x()) / ticks, -1.5D, 1.5D);
            velocityY = clamp((y - previous.y()) / ticks, -1.5D, 1.5D);
            velocityZ = clamp((z - previous.z()) / ticks, -1.5D, 1.5D);
        } else {
            Vector velocity = target.getVelocity();
            velocityX = velocity.getX();
            velocityY = velocity.getY();
            velocityZ = velocity.getZ();
        }
        return new TargetSnapshot(target.getUniqueId(), target.getEntityId(), worldId,
                box.getMinX(), box.getMinY(), box.getMinZ(), box.getMaxX(), box.getMaxY(), box.getMaxZ(),
                x, y, z, velocityX, velocityY, velocityZ, now);
    }

    private AttributeInstance getInteractionRange(Player player) {
        Attribute attribute = INTERACTION_RANGE_ATTRIBUTE;
        if (attribute == null) return null;
        try {
            return player.getAttribute(attribute);
        } catch (LinkageError | RuntimeException ignored) {
            return null;
        }
    }

    private static Attribute resolveInteractionRangeAttribute() {
        for (String fieldName : new String[]{"ENTITY_INTERACTION_RANGE", "PLAYER_ENTITY_INTERACTION_RANGE"}) {
            try {
                Field field = Attribute.class.getField(fieldName);
                Object value = field.get(null);
                if (value instanceof Attribute attribute) return attribute;
            } catch (ReflectiveOperationException | LinkageError | RuntimeException ignored) {
            }
        }
        return null;
    }

    private void evaluateAttack(PlayerData data, AttackSample attack, PlayerSnapshot attacker,
                                TargetSnapshot target, long captureSkewNanos) {
        if (!current(data) || !attacker.worldId().equals(target.worldId())) return;
        Verdict verdict;
        synchronized (data) {
            if (attack.sequence() <= data.lastEvaluatedAttackSequence.get()) return;
            data.lastEvaluatedAttackSequence.set(attack.sequence());
            long now = System.nanoTime();
            long graceUntil = data.graceUntilNanos;
            if (graceUntil != Long.MIN_VALUE && now - graceUntil < 0L) return;
            if (attacker.gameMode() == GameMode.SPECTATOR || attacker.gameMode() == GameMode.CREATIVE) return;
            if (now - attack.receivedAtNanos() > TimeUnit.MILLISECONDS.toNanos(1100L)) return;
            verdict = computeVerdict(data, attack, attacker, target, captureSkewNanos, now);
            data.lastAttackYaw = attacker.yaw();
            data.lastAttackPitch = attacker.pitch();
            data.lastAttackAtNanos = now;
        }
        if (verdict.weight() <= 0) return;
        if (!registerViolation(data, verdict.check(), verdict.weight(), verdict.rawFailure(), attacker,
                verdict.distance(), verdict.limit(), System.nanoTime())) {
            return;
        }
        recordCheckViolation(data, verdict.check());
        if (verdict.rawFailure()) recordCheckViolation(data, "EyeDistance");
        if (verdict.backward()) recordCheckViolation(data, "BackwardReach");
        if (verdict.staticAim()) recordCheckViolation(data, "StaticAim");
        if (verdict.lowPing()) recordCheckViolation(data, "LowPingReach");
        if (verdict.viewMismatch()) recordCheckViolation(data, "ViewMismatch");
        if (verdict.acceleration()) recordCheckViolation(data, "KnockbackDelta");
    }

    private Verdict computeVerdict(PlayerData data, AttackSample attack, PlayerSnapshot attacker,
                                   TargetSnapshot target, long captureSkewNanos, long now) {
        long rewindNanos = Math.min(settings.rewindMaxNanos(),
                Math.max(TimeUnit.MILLISECONDS.toNanos(100L),
                        TimeUnit.MILLISECONDS.toNanos(attacker.pingMillis() + 120L)
                                + Math.max(0L, captureSkewNanos)));
        TargetHistoryRing ring = targetSnapshots.get(target.uniqueId());
        List<TargetSnapshot> candidates = collectRewoundSnapshots(target, attack.receivedAtNanos(), rewindNanos);
        double nearestDistance = Double.MAX_VALUE;
        for (TargetSnapshot candidate : candidates) {
            nearestDistance = Math.min(nearestDistance,
                    distanceToBox(attacker.eyeX(), attacker.eyeY(), attacker.eyeZ(), candidate));
        }
        boolean rewound = ring != null && ring.sampleCount() > 1;

        double networkCompensation = rewound ? 0.0D : Math.min(MAX_PING_COMPENSATION,
                (settings.pingCompensation()
                        ? Math.min(MAX_PING_COMPENSATION, attacker.pingMillis() / 1000.0D * 0.75D) : 0.0D)
                        + Math.min(0.03D, Math.hypot(target.velocityX(), target.velocityZ())
                        * attacker.pingMillis() / 2500.0D));
        double legalReach = clamp(attacker.baseReach() + networkCompensation, 3.0D, 16.5D);
        boolean rawReachFailure = nearestDistance > legalReach + settings.distanceTolerance();
        boolean lowPingMismatch = !rawReachFailure && attacker.pingMillis() <= 35
                && nearestDistance > Math.max(3.30D,
                attacker.baseReach() + settings.distanceTolerance() + 0.04D);
        boolean nearReach = nearestDistance > legalReach - 0.05D;
        boolean backwardAttack = nearReach && isBackwardMovement(attacker, now)
                && nearestDistance >= 3.0D;
        boolean viewMismatch = isViewMismatch(data, attacker, candidates, legalReach, nearestDistance);
        boolean staticAim = nearReach && updateAimHistory(data, attacker, target, nearestDistance, now);
        boolean accelerationMismatch = nearReach
                && updateTargetMotionHistory(data, attacker, target, nearestDistance, now);

        int evidence = 0;
        String primaryCheck = "Reach";
        if (rawReachFailure) {
            evidence++;
            primaryCheck = "EyeDistance";
        }
        if (backwardAttack) {
            evidence++;
            if (primaryCheck.equals("Reach")) primaryCheck = "BackwardReach";
        }
        if (staticAim) {
            evidence++;
            if (primaryCheck.equals("Reach")) primaryCheck = "StaticAim";
        }
        if (lowPingMismatch) {
            evidence++;
            if (primaryCheck.equals("Reach")) primaryCheck = "LowPingReach";
        }
        if (viewMismatch) {
            evidence++;
            if (primaryCheck.equals("Reach")) primaryCheck = "ViewMismatch";
        }
        if (accelerationMismatch) {
            evidence++;
            if (primaryCheck.equals("Reach")) primaryCheck = "KnockbackDelta";
        }
        int weight = computeViolationWeight(rawReachFailure, lowPingMismatch, evidence,
                nearestDistance, legalReach);
        return new Verdict(weight, primaryCheck, nearestDistance, legalReach, rawReachFailure,
                backwardAttack, staticAim, lowPingMismatch, viewMismatch, accelerationMismatch);
    }

    private void recordTargetSnapshot(TargetSnapshot snapshot) {
        long now = snapshot.capturedAtNanos();
        targetSnapshots.computeIfAbsent(snapshot.uniqueId(), key -> {
            targetSnapshotOrder.add(key);
            return new TargetHistoryRing();
        }).record(snapshot);

        long lastPrune = lastTargetPruneNanos.get();
        boolean overSoftMax = targetSnapshots.size() > TARGET_RING_SOFT_MAX;
        boolean periodicDue = !overSoftMax && targetSnapshots.size() > 32
                && (lastPrune == Long.MIN_VALUE || now - lastPrune >= TARGET_RING_PRUNE_INTERVAL_NANOS);
        if (!overSoftMax && !periodicDue) {
            return;
        }
        pruneTargetSnapshots(snapshot.uniqueId(), now);
    }

    private void pruneTargetSnapshots(UUID protectedId, long now) {
        if (!targetPruneRunning.compareAndSet(false, true)) {
            return;
        }
        try {
            boolean prunedExpired = targetSnapshots.entrySet().removeIf(entry ->
                    (protectedId == null || !entry.getKey().equals(protectedId))
                            && entry.getValue().lastUpdatedNanos() != Long.MIN_VALUE
                            && now - entry.getValue().lastUpdatedNanos() > TARGET_RING_EXPIRY_NANOS);
            recentCombatVictims.entrySet().removeIf(
                    entry -> now - entry.getValue() > COMBAT_SNAPSHOT_WINDOW_NANOS);
            if (prunedExpired || targetSnapshotOrder.size() > targetSnapshots.size() + 32) {
                targetSnapshotOrder.removeIf(key -> !targetSnapshots.containsKey(key));
            }

            int excess = targetSnapshots.size() - TARGET_RING_SOFT_MAX;
            if (excess <= 0) return;

            int targetRemove = Math.min(excess, TARGET_RING_EVICT_BATCH);
            int removed = 0;
            int probes = Math.min(targetSnapshotOrder.size() + 8, TARGET_RING_SOFT_MAX * 2);
            while (removed < targetRemove && probes-- > 0) {
                UUID key = targetSnapshotOrder.poll();
                if (key == null) break;
                if (protectedId != null && key.equals(protectedId)) {
                    targetSnapshotOrder.add(key);
                    continue;
                }
                TargetHistoryRing ring = targetSnapshots.get(key);
                if (ring == null) continue;
                if (targetSnapshots.remove(key, ring)) {
                    removed++;
                }
            }
        } finally {
            lastTargetPruneNanos.set(now);
            targetPruneRunning.set(false);
        }
    }

    private List<TargetSnapshot> collectRewoundSnapshots(TargetSnapshot latest, long attackNanos, long rewindNanos) {
        TargetHistoryRing ring = targetSnapshots.get(latest.uniqueId());
        List<TargetSnapshot> samples = ring == null
                ? new ArrayList<>(List.of(latest))
                : ring.collectWindow(latest, attackNanos - rewindNanos,
                        NlacUtils.maxNanos(attackNanos, latest.capturedAtNanos()) + TimeUnit.MILLISECONDS.toNanos(50L));
        if (samples.size() <= 1 && (Math.abs(latest.velocityX()) > 0.02D
                || Math.abs(latest.velocityY()) > 0.04D
                || Math.abs(latest.velocityZ()) > 0.02D)) {
            double rewindTicks = clamp(rewindNanos / (double) TICK_NANOS, 0.5D, 6.0D);
            double maxOffsetX = clamp(-latest.velocityX() * rewindTicks, -0.45D, 0.45D);
            double maxOffsetY = clamp(-latest.velocityY() * rewindTicks, -0.35D, 0.35D);
            double maxOffsetZ = clamp(-latest.velocityZ() * rewindTicks, -0.45D, 0.45D);
            samples.add(latest.shifted(maxOffsetX * 0.5D, maxOffsetY * 0.5D, maxOffsetZ * 0.5D));
            samples.add(latest.shifted(maxOffsetX, maxOffsetY, maxOffsetZ));
        }
        return samples;
    }

    static int computeViolationWeight(boolean rawReachFailure, boolean lowPingMismatch,
                                      int evidence, double nearestDistance, double legalReach) {
        if (rawReachFailure) {
            int weight = nearestDistance > legalReach + 0.30D ? 2 : 1;
            return evidence >= 4 ? Math.max(weight, 2) : weight;
        }
        if (lowPingMismatch && evidence >= 2) {
            return 1;
        }
        if (evidence >= 3 && nearestDistance >= legalReach - 0.15D) {
            return 1;
        }
        return 0;
    }

    private boolean isBackwardMovement(PlayerSnapshot attacker, long now) {
        MovementSnapshot movement = attacker.movement();
        if (movement == null || !movement.worldId().equals(attacker.worldId())
                || now - movement.capturedAtNanos() > TimeUnit.MILLISECONDS.toNanos(200L)) return false;
        double moveX = movement.deltaX();
        double moveZ = movement.deltaZ();
        double moveLength = Math.hypot(moveX, moveZ);
        if (moveLength < 0.055D) return false;
        double yaw = Math.toRadians(attacker.yaw());
        double forwardX = -Math.sin(yaw);
        double forwardZ = Math.cos(yaw);
        double dot = (moveX * forwardX + moveZ * forwardZ) / moveLength;
        return dot < -0.35D;
    }

    private boolean isViewMismatch(PlayerData data, PlayerSnapshot attacker, List<TargetSnapshot> candidates,
                                   double legalReach, double nearestDistance) {
        if (nearestDistance > legalReach + 0.35D || attacker.pingMillis() > 180) return false;
        double dx = attacker.directionX();
        double dy = attacker.directionY();
        double dz = attacker.directionZ();
        if (!Double.isFinite(dx) || !Double.isFinite(dy) || !Double.isFinite(dz)) {
            return false;
        }
        double maxDist = legalReach + 0.35D;
        double ox = attacker.eyeX();
        double oy = attacker.eyeY();
        double oz = attacker.eyeZ();
        for (int i = 0, size = candidates.size(); i < size; i++) {
            if (intersectsExpandedBox(ox, oy, oz, dx, dy, dz, maxDist, candidates.get(i),
                    VIEW_EXPAND_XZ, VIEW_EXPAND_Y)) {
                return false;
            }
        }
        long viewWindowNanos = Math.min(ATTACKER_VIEW_WINDOW_MAX_NANOS,
                TimeUnit.MILLISECONDS.toNanos(attacker.pingMillis() + 120L));
        List<AttackerViewSample> recentViews = data.collectRecentViews(
                attacker.worldId(), attacker.capturedAtNanos(), viewWindowNanos);
        for (int v = 0, viewSize = recentViews.size(); v < viewSize; v++) {
            AttackerViewSample view = recentViews.get(v);
            if (!Double.isFinite(view.dirX()) || !Double.isFinite(view.dirY()) || !Double.isFinite(view.dirZ())) {
                continue;
            }
            for (int i = 0, size = candidates.size(); i < size; i++) {
                if (intersectsExpandedBox(view.eyeX(), view.eyeY(), view.eyeZ(),
                        view.dirX(), view.dirY(), view.dirZ(), maxDist, candidates.get(i),
                        VIEW_EXPAND_XZ, VIEW_EXPAND_Y)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean intersectsExpandedBox(double ox, double oy, double oz,
                                                 double dx, double dy, double dz,
                                                 double maxDist, TargetSnapshot target,
                                                 double expandXZ, double expandY) {
        double minX = target.minX() - expandXZ;
        double minY = target.minY() - expandY;
        double minZ = target.minZ() - expandXZ;
        double maxX = target.maxX() + expandXZ;
        double maxY = target.maxY() + expandY;
        double maxZ = target.maxZ() + expandXZ;
        double tMin = 0.0D;
        double tMax = maxDist;
        if (Math.abs(dx) < 1.0E-12D) {
            if (ox < minX || ox > maxX) return false;
        } else {
            double inv = 1.0D / dx;
            double t1 = (minX - ox) * inv;
            double t2 = (maxX - ox) * inv;
            if (t1 > t2) {
                double tmp = t1;
                t1 = t2;
                t2 = tmp;
            }
            if (t1 > tMin) tMin = t1;
            if (t2 < tMax) tMax = t2;
            if (tMin > tMax) return false;
        }
        if (Math.abs(dy) < 1.0E-12D) {
            if (oy < minY || oy > maxY) return false;
        } else {
            double inv = 1.0D / dy;
            double t1 = (minY - oy) * inv;
            double t2 = (maxY - oy) * inv;
            if (t1 > t2) {
                double tmp = t1;
                t1 = t2;
                t2 = tmp;
            }
            if (t1 > tMin) tMin = t1;
            if (t2 < tMax) tMax = t2;
            if (tMin > tMax) return false;
        }
        if (Math.abs(dz) < 1.0E-12D) {
            if (oz < minZ || oz > maxZ) return false;
        } else {
            double inv = 1.0D / dz;
            double t1 = (minZ - oz) * inv;
            double t2 = (maxZ - oz) * inv;
            if (t1 > t2) {
                double tmp = t1;
                t1 = t2;
                t2 = tmp;
            }
            if (t1 > tMin) tMin = t1;
            if (t2 < tMax) tMax = t2;
            if (tMin > tMax) return false;
        }
        return tMax >= 0.0D && tMin <= maxDist;
    }

    private boolean updateAimHistory(PlayerData data, PlayerSnapshot attacker, TargetSnapshot target,
                                     double distance, long now) {
        if (distance < 2.85D || distance > 3.65D) {
            data.staticAimCount.set(0);
            data.previousTargetForAim = target.uniqueId();
            data.previousAimTargetX = target.x();
            data.previousAimTargetZ = target.z();
            return false;
        }
        if (data.lastAttackAtNanos == Long.MIN_VALUE || !target.uniqueId().equals(data.previousTargetForAim)) {
            data.staticAimCount.set(0);
            data.previousTargetForAim = target.uniqueId();
            data.previousAimTargetX = target.x();
            data.previousAimTargetZ = target.z();
            return false;
        }
        long elapsed = now - data.lastAttackAtNanos;
        if (elapsed < TimeUnit.MILLISECONDS.toNanos(60L) || elapsed > TimeUnit.SECONDS.toNanos(2L)) {
            data.staticAimCount.set(0);
            data.previousAimTargetX = target.x();
            data.previousAimTargetZ = target.z();
            return false;
        }
        double yawDifference = angleDifference(attacker.yaw(), data.lastAttackYaw);
        double pitchDifference = Math.abs(attacker.pitch() - data.lastAttackPitch);
        double targetDelta = Math.hypot(target.x() - data.previousAimTargetX,
                target.z() - data.previousAimTargetZ);
        data.previousAimTargetX = target.x();
        data.previousAimTargetZ = target.z();
        boolean staticAngle = yawDifference < 0.012D && pitchDifference < 0.012D;
        if (staticAngle && targetDelta > 0.06D) {
            return data.staticAimCount.incrementAndGet() >= 5;
        }
        data.staticAimCount.set(0);
        return false;
    }

    private boolean updateTargetMotionHistory(PlayerData data, PlayerSnapshot attacker,
                                              TargetSnapshot target, double distance, long now) {
        TargetHistory previous = data.targetHistory.put(target.uniqueId(), new TargetHistory(
                target.x(), target.y(), target.z(), distance, now));
        if (data.targetHistory.size() > 64) {
            long ttlNanos = TimeUnit.SECONDS.toNanos(5L);
            data.targetHistory.entrySet().removeIf(entry -> now - entry.getValue().atNanos() > ttlNanos);
            if (data.targetHistory.size() > 64) {
                int excess = data.targetHistory.size() - 64;
                for (UUID key : data.targetHistory.keySet()) {
                    if (excess-- <= 0) break;
                    data.targetHistory.remove(key);
                }
            }
        }
        if (previous == null) return false;
        long elapsed = now - previous.atNanos();
        if (elapsed < TimeUnit.MILLISECONDS.toNanos(70L)
                || elapsed > TimeUnit.MILLISECONDS.toNanos(800L)) return false;
        double attackerSpeed = attacker.movement() == null ? Math.hypot(attacker.velocityX(), attacker.velocityZ())
                : Math.hypot(attacker.movement().deltaX(), attacker.movement().deltaZ());
        double targetSpeed = Math.hypot(target.velocityX(), target.velocityZ());
        double distanceIncrease = distance - previous.distance();
        return attackerSpeed > 0.22D && targetSpeed > 0.24D
                && distanceIncrease > 0.70D && distance > 3.05D;
    }

    static boolean shouldAllowKick(boolean rawReachFailure, int updatedViolationLevel,
                                   int kickViolationLevel, double distance, double legalReach,
                                   boolean heuristicKickEnabled) {
        if (updatedViolationLevel < kickViolationLevel) {
            return false;
        }
        if (rawReachFailure) {
            return true;
        }
        return heuristicKickEnabled
                && Double.isFinite(distance) && Double.isFinite(legalReach) && distance > legalReach;
    }

    private boolean registerViolation(PlayerData data, String check, int weight, boolean rawReachFailure,
                                      PlayerSnapshot attacker, double distance, double legalReach, long now) {
        if (!current(data) || data.enforcementScheduled.get()) return false;
        if (lagGuard.shouldSuppress(now)) {
            synchronized (data) {
                data.staticAimCount.set(0);
                data.lastViolationNanos = now;
            }
            return false;
        }
        int updated;
        boolean shouldAlert = false;
        boolean shouldKick = false;
        Settings currentSettings = settings;
        synchronized (data) {
            if (!current(data) || data.enforcementScheduled.get()) return false;
            if (data.lastViolationNanos != Long.MIN_VALUE
                    && now - data.lastViolationNanos < TimeUnit.MILLISECONDS.toNanos(90L)) {
                return false;
            }
            data.lastViolationNanos = now;
            data.lastCleanDecayNanos = now;
            int maxHeuristicCap = rawReachFailure || !currentSettings.kickEnabled()
                    || currentSettings.heuristicKickEnabled()
                    ? 100
                    : Math.max(1, currentSettings.kickViolationLevel() - 1);
            updated = data.violationLevel.updateAndGet(value ->
                    Math.min(maxHeuristicCap, Math.min(100, value + Math.max(1, weight))));
            if (updated >= currentSettings.alertViolationLevel()
                    && (data.lastAlertNanos == Long.MIN_VALUE || now - data.lastAlertNanos >= ALERT_COOLDOWN_NANOS)) {
                data.lastAlertNanos = now;
                shouldAlert = true;
            }
            if (currentSettings.kickEnabled()
                    && shouldAllowKick(rawReachFailure, updated, currentSettings.kickViolationLevel(),
                    distance, legalReach, currentSettings.heuristicKickEnabled())
                    && data.enforcementScheduled.compareAndSet(false, true)) {
                shouldKick = true;
            }
        }
        detections.incrementAndGet();
        if (shouldAlert) {
            sendAlert(data, check, updated, attacker, distance, legalReach);
        }
        if (shouldKick) {
            kick(data, check, updated);
        }
        return true;
    }

    private void decayViolationLevel(PlayerData data, long now) {
        synchronized (data) {
            int current = data.violationLevel.get();
            if (current <= 0) {
                data.lastCleanDecayNanos = now;
                return;
            }
            if (data.lastCleanDecayNanos == Long.MIN_VALUE) {
                data.lastCleanDecayNanos = now;
                return;
            }
            long elapsed = now - data.lastCleanDecayNanos;
            if (elapsed >= CLEAN_DECAY_NANOS) {
                int decay = (int) Math.min(current, elapsed / CLEAN_DECAY_NANOS);
                int updated = data.violationLevel.updateAndGet(value -> Math.max(0, value - decay));
                data.lastCleanDecayNanos = updated <= 0
                        ? now
                        : data.lastCleanDecayNanos + decay * CLEAN_DECAY_NANOS;
            }
        }
    }

    private void sendAlert(PlayerData data, String check, int violationLevel, PlayerSnapshot attacker,
                           double distance, double legalReach) {
        Component message = color(settings.alertMessage()
                .replace("{check}", check)
                .replace("{vl}", Integer.toString(violationLevel))
                .replace("{x}", format(attacker.x()))
                .replace("{y}", format(attacker.y()))
                .replace("{z}", format(attacker.z()))
                .replace("{ping}", Integer.toString(attacker.pingMillis()))
                .replace("{distance}", format(distance))
                .replace("{limit}", format(legalReach)))
                .replaceText(builder -> builder.matchLiteral("{player}").replacement(Component.text(data.playerName)));
        nettyBridge.dispatchAlert(scheduler, logger, message, "Reach", data.playerName);
    }

    private void kick(PlayerData data, String check, int violationLevel) {
        if (scheduler == null) {
            data.enforcementScheduled.set(false);
            return;
        }
        Component reason = color(settings.kickMessage()
                .replace("{check}", check)
                .replace("{vl}", Integer.toString(violationLevel))
                .replace("{distance}", "-")
                .replace("{limit}", "-"))
                .replaceText(builder -> builder.matchLiteral("{player}").replacement(Component.text(data.playerName)));
        SchedulerAdapter.TaskHandle task = scheduler.runEntity(data.player, () -> {
            if (!data.active || playerData.get(data.playerId) != data || !data.player.isOnline()
                    || data.player.hasPermission(BYPASS_PERMISSION)) {
                data.enforcementScheduled.set(false);
                return;
            }
            boolean kicked = false;
            try {
                data.lastKickCancelled = false;
                data.player.kick(reason);
                if (!data.lastKickCancelled) {
                    kicks.incrementAndGet();
                    kicked = true;
                }
            } finally {
                if (!kicked) {
                    data.enforcementScheduled.set(false);
                }
            }
        }, () -> data.enforcementScheduled.set(false));
        if (task == null || task.isCancelled()) {
            data.enforcementScheduled.set(false);
            data.violationLevel.updateAndGet(value -> Math.min(value, settings.alertViolationLevel()));
            logger.warning("[NLAC] Reach kick could not be scheduled for " + data.playerName + ".");
        }
    }

    private void retire(PlayerData data) {
        data.active = false;
        nettyBridge.unregisterReach(data.playerId, data);
        clearSessionState(data);
    }

    boolean pauseForChannelClosed(UUID playerId, PlayerData data) {
        if (playerData.get(playerId) != data) {
            return false;
        }
        data.active = false;
        clearSessionState(data);
        if (data.channelRecoveries.incrementAndGet() > MAX_CHANNEL_RECOVERIES) {
            if (playerData.remove(playerId, data)) {
                logger.warning("[NLAC] Reach monitoring lost for " + data.playerName
                        + " after repeated channel closes.");
            }
            return false;
        }
        return true;
    }

    boolean restoreAfterChannelClosed(UUID playerId, PlayerData data) {
        if (!isEnabled() || playerData.get(playerId) != data || data.active || !data.player.isOnline()) {
            return false;
        }
        data.active = true;
        nettyBridge.registerReach(data.player, this, data);
        return true;
    }

    void discardClosedSession(UUID playerId, PlayerData data) {
        if (playerData.remove(playerId, data)) {
            data.active = false;
            clearSessionState(data);
        }
    }

    void handleChannelClosed(UUID playerId, PlayerData data) {
        discardClosedSession(playerId, data);
    }

    private static void clearSessionState(PlayerData data) {
        data.pendingAttacks.clear();
        data.pendingKeepAlives.clear();
        data.keepAliveOrder.clear();
        data.targetHistory.clear();
        data.clearMovementState();
        data.clearViewHistory();
    }

    void onInboundInteractPacket(PlayerData data, Object message, long now) {
        if (!data.active || !isEnabled()) return;
        AttackPacketAccess access = ATTACK_PACKET_ACCESS.get(message.getClass());
        if (access.supported && access.entityIdHandle == null) {
            warnAccessorFailure(logger, message.getClass().getName() + " entity id");
            return;
        }
        AttackSample sample = access.readAttack(message, now, data.nextAttackSequence(), logger);
        if (sample != null) {
            data.recordAttack(sample);
        } else if (access.supported) {
            warnReadFailure(logger, "interact packet " + message.getClass().getName());
        }
    }

    void onInboundKeepAlivePacket(PlayerData data, Object message, long now) {
        if (!data.active || !isEnabled()) return;
        long id = readLongPacketId(message, logger);
        if (id != Long.MIN_VALUE) data.recordKeepAliveResponse(id, now);
    }

    void onOutboundKeepAlivePacket(PlayerData data, Object message, long now) {
        if (!data.active || !isEnabled()) return;
        long id = readLongPacketId(message, logger);
        if (id != Long.MIN_VALUE) data.recordKeepAliveSent(id, now);
    }

    private static void warnReadFailure(Logger log, String what) {
        if (log != null && PACKET_READ_FAILURE_LOGGED.compareAndSet(false, true)) {
            log.warning("[NLAC] Could not read " + what + "; reach detection is reduced.");
        }
    }

    private static void warnAccessorFailure(Logger log, String what) {
        if (log != null && ACCESSOR_FAILURE_LOGGED.compareAndSet(false, true)) {
            log.warning("[NLAC] No supported accessor for " + what + "; reach detection cannot run.");
        }
    }

    private void markGrace(PlayerData data, long graceNanos) {
        if (!data.active) return;
        long next = System.nanoTime() + graceNanos;
        synchronized (data) {
            long currentGrace = data.graceUntilNanos;
            data.graceUntilNanos = currentGrace == Long.MIN_VALUE ? next : NlacUtils.maxNanos(currentGrace, next);
        }
    }

    private void resetTransientState(PlayerData data, long graceNanos) {
        if (!data.active) return;
        long next = System.nanoTime() + graceNanos;
        synchronized (data) {
            long currentGrace = data.graceUntilNanos;
            data.graceUntilNanos = currentGrace == Long.MIN_VALUE ? next : NlacUtils.maxNanos(currentGrace, next);
            data.pendingAttacks.clear();
            data.clearMovementState();
            data.clearViewHistory();
            data.lastAttackAtNanos = Long.MIN_VALUE;
            data.staticAimCount.set(0);
            data.previousTargetForAim = null;
            data.targetHistory.clear();
        }
    }

    private boolean current(PlayerData data) {
        return data != null && data.active && isEnabled() && playerData.get(data.playerId) == data;
    }

    private static double distanceToBox(double x, double y, double z, TargetSnapshot target) {
        double closestX = clamp(x, target.minX(), target.maxX());
        double closestY = clamp(y, target.minY(), target.maxY());
        double closestZ = clamp(z, target.minZ(), target.maxZ());
        return Math.sqrt(square(x - closestX) + square(y - closestY) + square(z - closestZ));
    }

    private static double angleDifference(float first, float second) {
        double difference = Math.abs(first - second) % 360.0D;
        return difference > 180.0D ? 360.0D - difference : difference;
    }

    private static double square(double value) {
        return value * value;
    }

    private static double clamp(double value, double minimum, double maximum) {
        return NlacUtils.clamp(value, minimum, maximum);
    }

    private static String format(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    private static Component color(String value) {
        return AdventureText.deserialize(value);
    }

    private static final ClassValue<AttackPacketAccess> ATTACK_PACKET_ACCESS = new ClassValue<>() {
        @Override
        protected AttackPacketAccess computeValue(Class<?> type) {
            boolean directAttack = false;
            boolean interact = false;
            for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
                String name = current.getSimpleName();
                if (name.equals("ServerboundAttackPacket")) {
                    directAttack = true;
                    break;
                }
                if (name.equals("ServerboundInteractPacket") || name.equals("PacketPlayInUseEntity")) {
                    interact = true;
                    break;
                }
            }
            if (!directAttack && !interact) {
                return AttackPacketAccess.UNSUPPORTED;
            }
            MethodHandle entityIdHandle = resolveIntHandle(type,
                    new String[]{"getEntityId", "entityId", "getId", "id"},
                    new String[]{"entityId", "id", "b", "a"});
            if (directAttack) {
                return new AttackPacketAccess(true, null, entityIdHandle, null, true);
            }
            Method actionMethod = findMethod(type, "getAction", "action", "getActionType");
            Field actionField = actionMethod == null ? findActionField(type) : null;
            MethodHandle actionHandle = null;
            Class<?> actionClass = null;
            try {
                if (actionMethod != null) {
                    actionHandle = NlacUtils.unreflectMethod(actionMethod).asType(OBJECT_ACCESSOR_TYPE);
                    actionClass = actionMethod.getReturnType();
                } else if (actionField != null) {
                    actionHandle = MethodHandles.lookup().unreflectGetter(actionField).asType(OBJECT_ACCESSOR_TYPE);
                    actionClass = actionField.getType();
                }
            } catch (IllegalAccessException | RuntimeException | LinkageError ignored) {
                actionHandle = null;
                actionClass = null;
            }

            MethodHandle typeHandle = null;
            if (actionClass != null && !actionClass.isEnum()) {
                Method typeMethod = findMethod(actionClass, "getType", "getActionType", "type");
                if (typeMethod != null) {
                    try {
                        typeHandle = NlacUtils.unreflectMethod(typeMethod).asType(OBJECT_ACCESSOR_TYPE);
                    } catch (IllegalAccessException | RuntimeException | LinkageError ignored) {
                        typeHandle = null;
                    }
                }
            }
            return new AttackPacketAccess(false, actionHandle, entityIdHandle, typeHandle, true);
        }
    };

    private record AttackPacketAccess(boolean directAttack, MethodHandle actionHandle,
                                      MethodHandle entityIdHandle, MethodHandle actionTypeHandle,
                                      boolean supported) {
        private static final AttackPacketAccess UNSUPPORTED =
                new AttackPacketAccess(false, null, null, null, false);

        private AttackSample readAttack(Object packet, long now, long sequence, Logger log) {
            if (!supported || entityIdHandle == null) return null;
            try {
                if (!directAttack) {
                    if (actionHandle == null) return null;
                    Object action = actionHandle.invokeExact(packet);
                    if (action == null) return null;
                    Object actionType = action;
                    if (!(action instanceof Enum<?>) && actionTypeHandle != null) {
                        actionType = actionTypeHandle.invokeExact(action);
                    }
                    if (!(actionType instanceof Enum<?> value) || !value.name().equals("ATTACK")) return null;
                }
                int entityId = (int) entityIdHandle.invokeExact(packet);
                return entityId < 0 ? null : new AttackSample(entityId, now, sequence);
            } catch (Error error) {
                throw error;
            } catch (Throwable exception) {
                warnReadFailure(log, "attack packet " + packet.getClass().getName());
                return null;
            }
        }
    }

    private static final ClassValue<MethodHandle> LONG_ID_HANDLES = new ClassValue<>() {
        @Override
        protected MethodHandle computeValue(Class<?> type) {
            return resolveLongHandle(type,
                    new String[]{"getId", "id", "getKeepAliveId", "getRandomId"},
                    new String[]{"id", "a", "b"});
        }
    };

    private static long readLongPacketId(Object packet, Logger log) {
        try {
            MethodHandle handle = LONG_ID_HANDLES.get(packet.getClass());
            if (handle != null) {
                return (long) handle.invokeExact(packet);
            }
        } catch (Error error) {
            throw error;
        } catch (Throwable exception) {
            warnReadFailure(log, "keep-alive packet " + packet.getClass().getName());
        }
        return Long.MIN_VALUE;
    }

    private static MethodHandle resolveIntHandle(Class<?> type, String[] methodNames, String[] fieldNames) {
        Method method = findMethod(type, methodNames);
        if (method != null) {
            try {
                Class<?> rt = method.getReturnType();
                if (rt == int.class || rt == short.class || rt == byte.class || rt == Integer.class) {
                    return NlacUtils.unreflectMethod(method).asType(INT_ACCESSOR_TYPE);
                }
                if (Number.class.isAssignableFrom(rt)) {
                    MethodHandle objHandle = NlacUtils.unreflectMethod(method).asType(OBJECT_ACCESSOR_TYPE);
                    MethodHandle unbox = MethodHandles.lookup().findStatic(ReachCheck.class, "numberToInt",
                            MethodType.methodType(int.class, Object.class));
                    return MethodHandles.filterReturnValue(objHandle, unbox);
                }
            } catch (IllegalAccessException | NoSuchMethodException | RuntimeException | LinkageError ignored) {
            }
        }
        Field field = findIntField(type, fieldNames);
        if (field != null) {
            try {
                return MethodHandles.lookup().unreflectGetter(field).asType(INT_ACCESSOR_TYPE);
            } catch (IllegalAccessException | RuntimeException | LinkageError ignored) {
            }
        }
        return null;
    }

    private static MethodHandle resolveLongHandle(Class<?> type, String[] methodNames, String[] fieldNames) {
        Method method = findMethod(type, methodNames);
        if (method != null) {
            try {
                Class<?> rt = method.getReturnType();
                if (rt == long.class || rt == int.class || rt == short.class || rt == byte.class
                        || rt == Long.class || rt == Integer.class) {
                    return NlacUtils.unreflectMethod(method).asType(LONG_ACCESSOR_TYPE);
                }
                if (Number.class.isAssignableFrom(rt)) {
                    MethodHandle objHandle = NlacUtils.unreflectMethod(method).asType(OBJECT_ACCESSOR_TYPE);
                    MethodHandle unbox = MethodHandles.lookup().findStatic(ReachCheck.class, "numberToLong",
                            MethodType.methodType(long.class, Object.class));
                    return MethodHandles.filterReturnValue(objHandle, unbox);
                }
            } catch (IllegalAccessException | NoSuchMethodException | RuntimeException | LinkageError ignored) {
            }
        }
        Field field = findField(type, long.class, fieldNames);
        if (field != null) {
            try {
                return MethodHandles.lookup().unreflectGetter(field).asType(LONG_ACCESSOR_TYPE);
            } catch (IllegalAccessException | RuntimeException | LinkageError ignored) {
            }
        }
        return null;
    }

    private static int numberToInt(Object value) {
        return value instanceof Number number ? number.intValue() : -1;
    }

    private static long numberToLong(Object value) {
        return value instanceof Number number ? number.longValue() : Long.MIN_VALUE;
    }

    private static Method findMethod(Class<?> type, String... names) {
        for (String name : names) {
            Class<?> current = type;
            while (current != null && current != Object.class) {
                try {
                    Method method = current.getDeclaredMethod(name);
                    if (method.getParameterCount() == 0 && method.trySetAccessible()) return method;
                } catch (NoSuchMethodException | RuntimeException ignored) {
                }
                current = current.getSuperclass();
            }
            try {
                Method method = type.getMethod(name);
                if (method.getParameterCount() == 0 && method.trySetAccessible()) return method;
            } catch (NoSuchMethodException | RuntimeException ignored) {
            }
        }
        return null;
    }

    private static Field findActionField(Class<?> type) {
        return findField(type, null, "action", "c", "b", "field");
    }

    private static Field findField(Class<?> type, Class<?> expectedType, String... names) {
        for (String name : names) {
            Class<?> current = type;
            while (current != null && current != Object.class) {
                try {
                    Field field = current.getDeclaredField(name);
                    if ((expectedType == null || field.getType() == expectedType) && field.trySetAccessible()) {
                        return field;
                    }
                } catch (NoSuchFieldException | RuntimeException ignored) {
                }
                current = current.getSuperclass();
            }
        }
        return null;
    }

    private static Field findIntField(Class<?> type, String... names) {
        return findField(type, int.class, names);
    }

    public static final class PlayerData {
        private final Player player;
        private final UUID playerId;
        private final String playerName;
        private final AtomicInteger violationLevel = new AtomicInteger();
        private final AtomicBoolean enforcementScheduled = new AtomicBoolean();
        private final AtomicInteger staticAimCount = new AtomicInteger();
        private final AtomicInteger channelRecoveries = new AtomicInteger();
        private final AtomicLong attackSequence = new AtomicLong();
        private final AtomicLong lastEvaluatedAttackSequence = new AtomicLong();
        private final Map<String, AtomicInteger> checkViolations = new ConcurrentHashMap<>();
        private final Map<Long, Long> pendingKeepAlives = new ConcurrentHashMap<>();
        private final ConcurrentLinkedQueue<KeepAliveSample> keepAliveOrder = new ConcurrentLinkedQueue<>();
        private final Map<UUID, TargetHistory> targetHistory = new ConcurrentHashMap<>();
        private final ConcurrentLinkedDeque<AttackSample> pendingAttacks = new ConcurrentLinkedDeque<>();
        private final Object pingLock = new Object();
        private final Object viewLock = new Object();
        private final Object movementLock = new Object();
        private final long[] pingSamples = new long[PING_SAMPLE_COUNT];
        private final MutableViewSample[] viewHistory = new MutableViewSample[ATTACKER_HISTORY_CAPACITY];
        private int pingSampleIndex;
        private int pingSampleCount;
        private int viewHead;
        private int viewCount;
        private boolean movementValid;
        private UUID movementWorldId;
        private double movementX;
        private double movementY;
        private double movementZ;
        private double movementDeltaX;
        private double movementDeltaZ;
        private long movementCapturedAtNanos;
        private volatile boolean active = true;
        private volatile long graceUntilNanos = Long.MIN_VALUE;
        private volatile long lastViolationNanos = Long.MIN_VALUE;
        private volatile long lastCleanDecayNanos = Long.MIN_VALUE;
        private volatile long lastAlertNanos = Long.MIN_VALUE;
        private volatile long lastAttackAtNanos = Long.MIN_VALUE;
        private volatile float lastAttackYaw;
        private volatile float lastAttackPitch;
        private volatile UUID previousTargetForAim;
        private volatile double previousAimTargetX;
        private volatile double previousAimTargetZ;
        private volatile boolean lastKickCancelled;

        private PlayerData(Player player) {
            this.player = player;
            this.playerId = player.getUniqueId();
            this.playerName = player.getName();
            for (int i = 0; i < viewHistory.length; i++) {
                viewHistory[i] = new MutableViewSample();
            }
        }

        private long nextAttackSequence() {
            return attackSequence.incrementAndGet();
        }

        private void incrementCheck(String check) {
            checkViolations.computeIfAbsent(check, ignored -> new AtomicInteger()).incrementAndGet();
        }

        private void recordAttack(AttackSample sample) {
            pendingAttacks.addLast(sample);
            while (pendingAttacks.size() > PENDING_ATTACK_CAPACITY) pendingAttacks.pollFirst();
        }

        private void updateMovementState(UUID worldId, double x, double y, double z, long now) {
            synchronized (movementLock) {
                double deltaX = 0.0D;
                double deltaZ = 0.0D;
                if (movementValid && worldId.equals(movementWorldId)) {
                    long elapsed = Math.max(1L, now - movementCapturedAtNanos);
                    double elapsedTicks = clamp(elapsed / (double) TICK_NANOS, 1.0D, 8.0D);
                    deltaX = (x - movementX) / elapsedTicks;
                    deltaZ = (z - movementZ) / elapsedTicks;
                }
                movementValid = true;
                movementWorldId = worldId;
                movementX = x;
                movementY = y;
                movementZ = z;
                movementDeltaX = deltaX;
                movementDeltaZ = deltaZ;
                movementCapturedAtNanos = now;
            }
        }

        private void clearMovementState() {
            synchronized (movementLock) {
                movementValid = false;
                movementWorldId = null;
                movementX = 0.0D;
                movementY = 0.0D;
                movementZ = 0.0D;
                movementDeltaX = 0.0D;
                movementDeltaZ = 0.0D;
                movementCapturedAtNanos = 0L;
            }
        }

        private MovementSnapshot snapshotMovement() {
            synchronized (movementLock) {
                if (!movementValid || movementWorldId == null) return null;
                return new MovementSnapshot(movementWorldId, movementX, movementY, movementZ,
                        movementDeltaX, movementDeltaZ, movementCapturedAtNanos);
            }
        }

        private void recordViewFromAngles(UUID worldId, double eyeX, double eyeY, double eyeZ,
                                          float yawDegrees, float pitchDegrees, long now) {
            double pitchRad = Math.toRadians(pitchDegrees);
            double yawRad = Math.toRadians(yawDegrees);
            double xz = Math.cos(pitchRad);
            recordView(worldId, eyeX, eyeY, eyeZ,
                    -xz * Math.sin(yawRad), -Math.sin(pitchRad), xz * Math.cos(yawRad), now);
        }

        private void recordView(UUID worldId, double eyeX, double eyeY, double eyeZ,
                                double dirX, double dirY, double dirZ, long now) {
            synchronized (viewLock) {
                MutableViewSample slot = viewHistory[viewHead];
                slot.worldId = worldId;
                slot.eyeX = eyeX;
                slot.eyeY = eyeY;
                slot.eyeZ = eyeZ;
                slot.dirX = dirX;
                slot.dirY = dirY;
                slot.dirZ = dirZ;
                slot.capturedAtNanos = now;
                viewHead = (viewHead + 1) % viewHistory.length;
                if (viewCount < viewHistory.length) viewCount++;
            }
        }

        private void clearViewHistory() {
            synchronized (viewLock) {
                for (MutableViewSample slot : viewHistory) {
                    slot.worldId = null;
                    slot.capturedAtNanos = 0L;
                }
                viewHead = 0;
                viewCount = 0;
            }
        }

        private List<AttackerViewSample> collectRecentViews(UUID worldId, long referenceNanos, long maxAgeNanos) {
            synchronized (viewLock) {
                if (viewCount == 0) return List.of();
                List<AttackerViewSample> out = new ArrayList<>(viewCount);
                for (int i = 0; i < viewCount; i++) {
                    MutableViewSample sample = viewHistory[(viewHead - 1 - i + viewHistory.length) % viewHistory.length];
                    if (sample.worldId == null || !worldId.equals(sample.worldId)) continue;
                    long age = referenceNanos - sample.capturedAtNanos;
                    if (age >= -TimeUnit.MILLISECONDS.toNanos(50L) && age <= maxAgeNanos) {
                        out.add(new AttackerViewSample(sample.worldId, sample.eyeX, sample.eyeY, sample.eyeZ,
                                sample.dirX, sample.dirY, sample.dirZ, sample.capturedAtNanos));
                    }
                }
                return out;
            }
        }

        private AttackSample consumeAttack(int targetEntityId, long now) {
            AttackSample match = null;
            Iterator<AttackSample> iterator = pendingAttacks.iterator();
            while (iterator.hasNext()) {
                AttackSample sample = iterator.next();
                long age = now - sample.receivedAtNanos();
                if (age < 0L || age > ATTACK_PACKET_MAX_AGE_NANOS) {
                    iterator.remove();
                    continue;
                }
                if (sample.targetEntityId() == targetEntityId) {
                    iterator.remove();
                    if (match == null || sample.receivedAtNanos() - match.receivedAtNanos() > 0L) {
                        match = sample;
                    }
                }
            }
            return match;
        }

        private void recordKeepAliveSent(long id, long now) {
            pendingKeepAlives.put(id, now);
            keepAliveOrder.add(new KeepAliveSample(id, now));
            while (pendingKeepAlives.size() > KEEP_ALIVE_CAPACITY) {
                KeepAliveSample oldest = keepAliveOrder.poll();
                if (oldest == null) break;
                pendingKeepAlives.remove(oldest.id(), oldest.sentAtNanos());
            }
            expireKeepAlives(now);
        }

        private void recordKeepAliveResponse(long id, long now) {
            Long sentAt = pendingKeepAlives.remove(id);
            if (sentAt == null || now - sentAt <= 0L || now - sentAt > KEEP_ALIVE_EXPIRY_NANOS) return;
            synchronized (pingLock) {
                pingSamples[pingSampleIndex] = now - sentAt;
                pingSampleIndex = (pingSampleIndex + 1) % pingSamples.length;
                if (pingSampleCount < pingSamples.length) pingSampleCount++;
            }
            expireKeepAlives(now);
        }

        private int pingMillis(int apiPing) {
            long[] copy;
            synchronized (pingLock) {
                if (pingSampleCount < MIN_PING_SAMPLES) {
                    return Math.min(1000, Math.max(0, apiPing));
                }
                copy = Arrays.copyOf(pingSamples, pingSampleCount);
            }
            Arrays.sort(copy);
            return (int) Math.min(1000L, TimeUnit.NANOSECONDS.toMillis(copy[copy.length / 2]));
        }

        private void expireKeepAlives(long now) {
            while (true) {
                KeepAliveSample oldest = keepAliveOrder.peek();
                if (oldest == null) return;
                Long currentSentAt = pendingKeepAlives.get(oldest.id());
                if (currentSentAt == null || currentSentAt.longValue() != oldest.sentAtNanos()) {
                    keepAliveOrder.poll();
                    continue;
                }
                if (now - oldest.sentAtNanos() <= KEEP_ALIVE_EXPIRY_NANOS
                        && pendingKeepAlives.size() <= KEEP_ALIVE_CAPACITY) return;
                keepAliveOrder.poll();
                pendingKeepAlives.remove(oldest.id(), oldest.sentAtNanos());
            }
        }

        public int getViolationLevel() {
            return violationLevel.get();
        }

        public int getCheckViolationCount(String check) {
            AtomicInteger value = checkViolations.get(check);
            return value == null ? 0 : value.get();
        }

        public Map<String, Integer> snapshotCheckViolations() {
            Map<String, Integer> snapshot = new LinkedHashMap<>();
            for (Map.Entry<String, AtomicInteger> entry : checkViolations.entrySet()) {
                snapshot.put(entry.getKey(), entry.getValue().get());
            }
            return snapshot;
        }

        public int getPingMillis() {
            long[] copy;
            synchronized (pingLock) {
                if (pingSampleCount < MIN_PING_SAMPLES) return 0;
                copy = Arrays.copyOf(pingSamples, pingSampleCount);
            }
            Arrays.sort(copy);
            return (int) TimeUnit.NANOSECONDS.toMillis(copy[copy.length / 2]);
        }
    }

    private record Verdict(int weight, String check, double distance, double limit, boolean rawFailure,
                           boolean backward, boolean staticAim, boolean lowPing, boolean viewMismatch,
                           boolean acceleration) {
    }

    private record AttackSample(int targetEntityId, long receivedAtNanos, long sequence) {
    }

    private record KeepAliveSample(long id, long sentAtNanos) {
    }

    private record MovementSnapshot(UUID worldId, double x, double y, double z,
                                    double deltaX, double deltaZ, long capturedAtNanos) {
    }

    private static final class MutableViewSample {
        private UUID worldId;
        private double eyeX;
        private double eyeY;
        private double eyeZ;
        private double dirX;
        private double dirY;
        private double dirZ;
        private long capturedAtNanos;
    }

    private record AttackerViewSample(UUID worldId, double eyeX, double eyeY, double eyeZ,
                                      double dirX, double dirY, double dirZ, long capturedAtNanos) {
    }

    private record PlayerSnapshot(UUID worldId, double eyeX, double eyeY, double eyeZ,
                                  double directionX, double directionY, double directionZ,
                                  double x, double y, double z, float yaw, float pitch,
                                  double velocityX, double velocityZ, GameMode gameMode,
                                  int pingMillis, MovementSnapshot movement, long capturedAtNanos,
                                  double baseReach) {
    }

    private record TargetSnapshot(UUID uniqueId, int entityId, UUID worldId,
                                  double minX, double minY, double minZ,
                                  double maxX, double maxY, double maxZ,
                                  double x, double y, double z,
                                  double velocityX, double velocityY, double velocityZ,
                                  long capturedAtNanos) {
        private TargetSnapshot shifted(double offsetX, double offsetY, double offsetZ) {
            return new TargetSnapshot(uniqueId, entityId, worldId,
                    minX + offsetX, minY + offsetY, minZ + offsetZ,
                    maxX + offsetX, maxY + offsetY, maxZ + offsetZ,
                    x + offsetX, y + offsetY, z + offsetZ,
                    velocityX, velocityY, velocityZ, capturedAtNanos);
        }
    }

    private record TargetHistory(double x, double y, double z, double distance, long atNanos) {
    }

    private static final class TargetHistoryRing {
        private static final TargetSnapshot[] EMPTY_SNAPSHOTS = new TargetSnapshot[0];
        private final Object writeLock = new Object();
        private volatile TargetSnapshot[] snapshots = EMPTY_SNAPSHOTS;
        private volatile long lastUpdatedNanos = Long.MIN_VALUE;

        private void record(TargetSnapshot snapshot) {
            synchronized (writeLock) {
                TargetSnapshot[] current = snapshots;
                int length = current.length;
                TargetSnapshot[] next;
                if (length < TARGET_HISTORY_CAPACITY) {
                    next = Arrays.copyOf(current, length + 1);
                    next[length] = snapshot;
                } else {
                    next = new TargetSnapshot[TARGET_HISTORY_CAPACITY];
                    System.arraycopy(current, 1, next, 0, TARGET_HISTORY_CAPACITY - 1);
                    next[TARGET_HISTORY_CAPACITY - 1] = snapshot;
                }
                snapshots = next;
                lastUpdatedNanos = snapshot.capturedAtNanos();
            }
        }

        private long lastUpdatedNanos() {
            return lastUpdatedNanos;
        }

        private int sampleCount() {
            return snapshots.length;
        }

        private TargetSnapshot latestInWorld(UUID worldId) {
            TargetSnapshot[] current = snapshots;
            for (int i = current.length - 1; i >= 0; i--) {
                TargetSnapshot sample = current[i];
                if (worldId.equals(sample.worldId())) {
                    return sample;
                }
            }
            return null;
        }

        private List<TargetSnapshot> collectWindow(TargetSnapshot latest, long minNanos, long maxNanos) {
            TargetSnapshot[] current = snapshots;
            List<TargetSnapshot> out = new ArrayList<>(current.length + 4);
            out.add(latest);
            TargetSnapshot prev = null;
            for (int i = 0; i < current.length; i++) {
                TargetSnapshot sample = current[i];
                if (!sample.worldId().equals(latest.worldId())) continue;
                long ts = sample.capturedAtNanos();
                if (ts - minNanos < 0L || ts - maxNanos > 0L) continue;
                out.add(sample);
                if (prev != null && ts - prev.capturedAtNanos() > TimeUnit.MILLISECONDS.toNanos(15L)) {
                    out.add(new TargetSnapshot(sample.uniqueId(), sample.entityId(), sample.worldId(),
                            (prev.minX() + sample.minX()) * 0.5D, (prev.minY() + sample.minY()) * 0.5D,
                            (prev.minZ() + sample.minZ()) * 0.5D, (prev.maxX() + sample.maxX()) * 0.5D,
                            (prev.maxY() + sample.maxY()) * 0.5D, (prev.maxZ() + sample.maxZ()) * 0.5D,
                            (prev.x() + sample.x()) * 0.5D, (prev.y() + sample.y()) * 0.5D,
                            (prev.z() + sample.z()) * 0.5D,
                            (prev.velocityX() + sample.velocityX()) * 0.5D,
                            (prev.velocityY() + sample.velocityY()) * 0.5D,
                            (prev.velocityZ() + sample.velocityZ()) * 0.5D,
                            prev.capturedAtNanos() + ((ts - prev.capturedAtNanos()) / 2L)));
                }
                prev = sample;
            }
            return out;
        }
    }

    private record Settings(boolean enabled, boolean kickEnabled, boolean heuristicKickEnabled,
                            boolean pingCompensation, boolean cancelGrossReach, double grossReachMargin,
                            int alertViolationLevel, int kickViolationLevel,
                            double baseReach, double distanceTolerance, long rewindMaxNanos,
                            long knockbackGraceNanos, String alertMessage, String kickMessage) {
        private static Settings load(FileConfiguration config, boolean anticheatEnabled) {
            String root = "anticheat.reach.";
            int alertViolationLevel = clamp(config.getInt(root + "alert-vl", 5), 1, 100);
            int kickViolationLevel = clamp(config.getInt(root + "kick.vl", 12),
                    Math.min(100, alertViolationLevel + 1), 100);
            return new Settings(
                    anticheatEnabled && config.getBoolean(root + "enabled", true),
                    config.getBoolean(root + "kick.enabled", false),
                    config.getBoolean(root + "kick.heuristic-kick", false),
                    config.getBoolean(root + "ping-compensation", true),
                    config.getBoolean(root + "cancel-gross-reach", true),
                    finiteClamp(config.getDouble(root + "gross-reach-margin", DEFAULT_GROSS_REACH_MARGIN), 0.25D, 4.0D, DEFAULT_GROSS_REACH_MARGIN),
                    alertViolationLevel,
                    kickViolationLevel,
                    finiteClamp(config.getDouble(root + "basis-reach", DEFAULT_BASE_REACH), 2.5D, 4.5D, DEFAULT_BASE_REACH),
                    finiteClamp(config.getDouble(root + "distance-tolerance", 0.08D), 0.0D, 0.5D, 0.08D),
                    TimeUnit.MILLISECONDS.toNanos(clamp(config.getInt(root + "rewind-max-ms", 600), 100, 1000)),
                    DEFAULT_KNOCKBACK_GRACE_NANOS,
                    text(config.getString(root + "messages.alert"), DEFAULT_ALERT_MESSAGE),
                    text(config.getString(root + "messages.kick"), "&c[NLAC] Unfair reach detected."));
        }

        private static Settings disabled() {
            return new Settings(false, false, false, true, false, DEFAULT_GROSS_REACH_MARGIN,
                    5, 12, DEFAULT_BASE_REACH, 0.08D,
                    TimeUnit.MILLISECONDS.toNanos(600L), DEFAULT_KNOCKBACK_GRACE_NANOS,
                    DEFAULT_ALERT_MESSAGE, "&c[NLAC] Unfair reach detected.");
        }

        private static int clamp(int value, int minimum, int maximum) {
            return Math.max(minimum, Math.min(maximum, value));
        }

        private static double finiteClamp(double value, double minimum, double maximum, double fallback) {
            return Double.isFinite(value) ? Math.max(minimum, Math.min(maximum, value)) : fallback;
        }

        private static String text(String value, String fallback) {
            return value == null || value.isBlank() ? fallback : value;
        }
    }

    private static final String DEFAULT_ALERT_MESSAGE = "&8[&cNLAC&8] &e{player} &7failed Reach &8(&c{check}&8) "
            + "&7| &eVL &c{vl} &8| &7XYZ: &f{x}, {y}, {z} &8| &7Ping: &f{ping}ms "
            + "&8| &7Distance: &c{distance} &8>&7 limit &f{limit}";
}
