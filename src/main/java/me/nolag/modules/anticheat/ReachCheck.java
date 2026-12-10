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
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerVelocityEvent;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class ReachCheck implements Listener {
    private static final String BYPASS_PERMISSION = "nolag.anticheat.bypass";
    private static final long TICK_NANOS = TimeUnit.MILLISECONDS.toNanos(50L);
    private static final long BYPASS_CACHE_NANOS = TimeUnit.SECONDS.toNanos(2L);
    private static final long ATTACK_PACKET_MAX_AGE_NANOS = TimeUnit.MILLISECONDS.toNanos(650L);
    private static final long TARGET_RING_EXPIRY_NANOS = TimeUnit.SECONDS.toNanos(5L);
    private static final int TARGET_HISTORY_CAPACITY = 16;
    private static final int TARGET_RING_SOFT_MAX = 256;
    private static final int TARGET_RING_EVICT_BATCH = 64;
    private static final long TELEPORT_GRACE_NANOS = TimeUnit.MILLISECONDS.toNanos(1200L);

    private static final long DEFAULT_KNOCKBACK_GRACE_NANOS = TimeUnit.MILLISECONDS.toNanos(120L);
    private static final long ALERT_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(2L);
    private static final long CLEAN_DECAY_NANOS = TimeUnit.SECONDS.toNanos(3L);
    private static final long KEEP_ALIVE_EXPIRY_NANOS = TimeUnit.SECONDS.toNanos(30L);
    private static final long COMBAT_SNAPSHOT_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(5L);
    private static final int KEEP_ALIVE_CAPACITY = 8;
    private static final int PENDING_ATTACK_CAPACITY = 16;
    private static final int PING_SAMPLE_COUNT = 5;
    private static final int MIN_PING_SAMPLES = 3;
    private static final int FALLBACK_PING_MILLIS = 60;
    private static final int GROSS_CANCEL_MAX_PING = 150;
    private static final double DEFAULT_GROSS_REACH_MARGIN = 1.5D;
    private static final double DEFAULT_BASE_REACH = 3.05D;
    private static final double MAX_PING_COMPENSATION = 0.08D;
    private static final Attribute INTERACTION_RANGE_ATTRIBUTE = resolveInteractionRangeAttribute();
    private static final AtomicBoolean ACCESSOR_FAILURE_LOGGED = new AtomicBoolean();
    private static final AtomicBoolean PACKET_READ_FAILURE_LOGGED = new AtomicBoolean();

    private final SchedulerAdapter scheduler;
    private final NlacNettyBridge nettyBridge;
    private final NlacLagGuard lagGuard;
    private final Logger logger;
    private final Map<UUID, PlayerData> playerData = new ConcurrentHashMap<>();
    private final Map<UUID, TargetHistoryRing> targetSnapshots = new ConcurrentHashMap<>();
    private final Map<UUID, Long> recentCombatVictims = new ConcurrentHashMap<>();
    private final AtomicLong detections = new AtomicLong();
    private final AtomicLong kicks = new AtomicLong();
    private volatile Settings settings = Settings.disabled();
    private volatile boolean enabled;

    public ReachCheck(NoLag plugin) {
        this(plugin, new NlacNettyBridge(plugin), new NlacLagGuard());
    }

    ReachCheck(NoLag plugin, NlacNettyBridge nettyBridge, NlacLagGuard lagGuard) {
        this.scheduler = plugin.getSchedulerAdapter();
        this.nettyBridge = Objects.requireNonNull(nettyBridge, "nettyBridge cannot be null");
        this.lagGuard = Objects.requireNonNull(lagGuard, "lagGuard cannot be null");
        this.logger = plugin.getLogger();
    }

    public synchronized void reload(boolean anticheatEnabled, FileConfiguration config) {
        stop();
        settings = Settings.load(config, anticheatEnabled);
        enabled = settings.enabled();
        if (!enabled || scheduler == null) return;
        scheduler.runGlobal(() -> {
            if (!isEnabled()) return;
            Player[] onlinePlayers = Bukkit.getOnlinePlayers().toArray(Player[]::new);
            for (Player player : onlinePlayers) {
                scheduler.runEntity(player, () -> track(player));
            }
        });
    }

    public synchronized void stop() {
        enabled = false;
        for (PlayerData data : playerData.values()) retire(data);
        playerData.clear();
        targetSnapshots.clear();
        recentCombatVictims.clear();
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
        Map<String, Integer> totals = new java.util.TreeMap<>();
        for (PlayerData data : playerData.values()) {
            for (Map.Entry<String, Integer> entry : data.snapshotCheckViolations().entrySet()) {
                totals.merge(entry.getKey(), entry.getValue(), Integer::sum);
            }
        }
        return totals;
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
        targetSnapshots.remove(playerId);
        recentCombatVictims.remove(playerId);
        PlayerData data = playerData.remove(playerId);
        if (data != null) retire(data);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityDeath(EntityDeathEvent event) {
        if (!(event.getEntity() instanceof Player)) {
            targetSnapshots.remove(event.getEntity().getUniqueId());
            recentCombatVictims.remove(event.getEntity().getUniqueId());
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
        if (data == null || !data.active || event.getCause()
                != org.bukkit.event.entity.EntityDamageEvent.DamageCause.ENTITY_ATTACK) return;
        long now = System.nanoTime();
        if (now - data.graceUntilNanos < 0L || lagGuard.shouldSuppress(now)) return;
        Entity victim = event.getEntity();
        if (!victim.getWorld().equals(attacker.getWorld())) return;
        PlayerSnapshot source = createPlayerSnapshot(data, attacker);
        if (source.pingMillis() > GROSS_CANCEL_MAX_PING) return;
        double distance = distanceToBox(source.eyeX(), source.eyeY(), source.eyeZ(),
                createTargetSnapshot(victim));
        double legalReach = source.baseReach() + settings.distanceTolerance();
        if (distance <= legalReach) return;
        double margin = settings.grossReachMargin();
        if (distance <= legalReach + margin) {
            // Suspicious but not conclusive: score it and let the hit through. Deleting the hit on
            // a marginal reading made laggy but legitimate attacks vanish without explanation.
            if (registerViolation(data, "Reach", 2, source, distance, legalReach, now)) {
                data.incrementCheck("Reach");
            }
            return;
        }
        event.setCancelled(true);
        handleAttack(data, attacker, victim, now);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityDamage(EntityDamageByEntityEvent event) {
        if (event.isCancelled() || !(event.getDamager() instanceof Player attacker)) return;
        if (event.getCause() != org.bukkit.event.entity.EntityDamageEvent.DamageCause.ENTITY_ATTACK) return;
        handleAttack(playerData.get(attacker.getUniqueId()), attacker, event.getEntity(), System.nanoTime());
    }

    private void handleAttack(PlayerData data, Player attacker, Entity victim, long now) {
        if (data == null || !isEnabled() || !data.active) return;
        if (victim instanceof Player playerVictim) {
            recentCombatVictims.put(playerVictim.getUniqueId(), now);
        }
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
        Long combatAt = recentCombatVictims.get(playerId);
        if (combatAt != null) {
            if (System.nanoTime() - combatAt <= COMBAT_SNAPSHOT_WINDOW_NANOS) {
                recordTargetSnapshot(createTargetSnapshot(player));
            } else {
                recentCombatVictims.remove(playerId, combatAt);
            }
        }
        PlayerData data = playerData.get(playerId);
        if (data != null) {
            updateMovementSnapshot(data);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onKick(PlayerKickEvent event) {
        if (!event.isCancelled()) return;
        PlayerData data = playerData.get(event.getPlayer().getUniqueId());
        if (data != null) {
            data.enforcementScheduled.set(false);
        }
    }

    private void track(Player player) {
        if (!isEnabled() || player == null || !player.isOnline()) return;
        UUID id = player.getUniqueId();
        PlayerData existing = playerData.get(id);
        if (existing != null && existing.active && existing.player == player) return;
        PlayerData data = new PlayerData(player);
        PlayerData previous = playerData.put(id, data);
        if (previous != null) retire(previous);
        updateMovementSnapshot(data);
        recordTargetSnapshot(createTargetSnapshot(player));
        nettyBridge.registerReach(player, this, data);
    }

    private void updateMovementSnapshot(PlayerData data) {
        if (!current(data)) return;
        Player player = data.player;
        if (!player.isOnline()) {
            playerData.remove(data.playerId, data);
            retire(data);
            return;
        }
        if (isBypassed(player, data)
                || player.getGameMode() == GameMode.SPECTATOR
                || player.getGameMode() == GameMode.CREATIVE) {
            data.movementSnapshot = null;
            if (data.violationLevel.get() > 0) decayViolationLevel(data, System.nanoTime());
            return;
        }
        Location location = player.getLocation();
        long now = System.nanoTime();
        MovementSnapshot previous = data.movementSnapshot;
        double deltaX = 0.0D;
        double deltaZ = 0.0D;
        double elapsedTicks = 1.0D;
        if (previous != null && previous.worldId().equals(player.getWorld().getUID())) {
            long elapsed = Math.max(1L, now - previous.capturedAtNanos());
            elapsedTicks = clamp(elapsed / (double) TICK_NANOS, 1.0D, 8.0D);
            deltaX = (location.getX() - previous.x()) / elapsedTicks;
            deltaZ = (location.getZ() - previous.z()) / elapsedTicks;
        }
        data.movementSnapshot = new MovementSnapshot(player.getWorld().getUID(), location.getX(),
                location.getY(), location.getZ(), deltaX, deltaZ, now);
        if (data.violationLevel.get() > 0) decayViolationLevel(data, now);
    }

    private boolean isBypassed(Player player, PlayerData data) {
        long now = System.nanoTime();
        long cachedAt = data.bypassCheckedAtNanos;
        if (cachedAt == Long.MIN_VALUE || now - cachedAt > BYPASS_CACHE_NANOS) {
            data.bypass = player.hasPermission(BYPASS_PERMISSION);
            data.bypassCheckedAtNanos = now;
        }
        return data.bypass;
    }

    private void captureAttackSnapshots(PlayerData data, AttackSample attack, Player attacker, Entity target) {
        if (!current(data) || !attacker.isOnline() || isBypassed(attacker, data)
                || attacker.getGameMode() == GameMode.CREATIVE
                || attacker.getGameMode() == GameMode.SPECTATOR) {
            return;
        }
        PlayerSnapshot source = createPlayerSnapshot(data, attacker);
        long attackAge = source.capturedAtNanos() - attack.receivedAtNanos();
        if (attackAge < 0L || attackAge > TimeUnit.MILLISECONDS.toNanos(450L)) {
            return;
        }
        if (!isFolia()) {
            if (!target.isValid()) return;
            TargetSnapshot victim = createTargetSnapshot(target);
            recordTargetSnapshot(victim);
            evaluateAttack(data, attack, source, victim, 0L);
            return;
        }
        UUID targetId = target.getUniqueId();
        UUID targetWorldId = target.getWorld().getUID();
        AtomicBoolean completed = new AtomicBoolean();
        Runnable evaluateFromRingFallback = () -> {
            if (!completed.compareAndSet(false, true)) return;
            TargetHistoryRing ring = targetSnapshots.get(targetId);
            if (ring == null) return;
            TargetSnapshot fallback = ring.latestInWorld(targetWorldId);
            if (fallback == null) return;
            long captureSkew = Math.max(0L, Math.abs(source.capturedAtNanos() - fallback.capturedAtNanos()));
            if (captureSkew <= TimeUnit.MILLISECONDS.toNanos(300L)) {
                evaluateAttack(data, attack, source, fallback, captureSkew);
            }
        };
        SchedulerAdapter.TaskHandle targetTask = scheduler.runEntity(target, () -> {
            if (!current(data) || !target.isValid()) {
                evaluateFromRingFallback.run();
                return;
            }
            if (!completed.compareAndSet(false, true)) return;
            TargetSnapshot victim = createTargetSnapshot(target);
            recordTargetSnapshot(victim);
            long captureSkew = Math.max(0L, victim.capturedAtNanos() - source.capturedAtNanos());
            if (captureSkew <= TimeUnit.MILLISECONDS.toNanos(250L)) {
                evaluateAttack(data, attack, source, victim, captureSkew);
            }
        }, evaluateFromRingFallback);
        if (targetTask == null || targetTask.isCancelled()) {
            evaluateFromRingFallback.run();
        }
    }

    private boolean isFolia() {
        return scheduler != null && scheduler.isFolia();
    }

    private PlayerSnapshot createPlayerSnapshot(PlayerData data, Player player) {
        Location eye = player.getEyeLocation();
        Location location = player.getLocation();
        Vector direction = eye.getDirection();
        if (direction.lengthSquared() > 1.0E-12D) {
            direction.normalize();
        } else {
            direction = new Vector(0.0D, 0.0D, 1.0D);
        }
        Vector velocity = player.getVelocity();
        AttributeInstance interactionRange = getInteractionRange(player);
        double configuredReach = settings.baseReach();
        double attributeReach = interactionRange == null ? configuredReach : interactionRange.getValue();
        double baseReach = clamp(Math.max(configuredReach, attributeReach), configuredReach, 16.0D);
        int apiPing = Math.max(0, Math.min(1000, player.getPing()));
        MovementSnapshot movement = data.movementSnapshot;
        return new PlayerSnapshot(player.getWorld().getUID(), eye.getX(), eye.getY(), eye.getZ(),
                direction.getX(), direction.getY(), direction.getZ(), location.getX(), location.getY(),
                location.getZ(), location.getYaw(), location.getPitch(), velocity.getX(), velocity.getZ(),
                player.getGameMode(), data.pingMillis(apiPing), movement, System.nanoTime(), baseReach);
    }

    private TargetSnapshot createTargetSnapshot(Entity target) {
        BoundingBox box = target.getBoundingBox();
        UUID worldId = target.getWorld().getUID();
        double x = target.getX();
        double y = target.getY();
        double z = target.getZ();
        long now = System.nanoTime();
        Vector velocity = target.getVelocity();
        double velocityX = velocity.getX();
        double velocityY = velocity.getY();
        double velocityZ = velocity.getZ();
        TargetHistoryRing ring = targetSnapshots.get(target.getUniqueId());
        TargetSnapshot previous = ring == null ? null : ring.latestInWorld(worldId);
        if (previous != null) {
            long delta = now - previous.capturedAtNanos();
            if (delta > TimeUnit.MILLISECONDS.toNanos(5L)) {
                double ticks = clamp(delta / (double) TICK_NANOS, 0.5D, 20.0D);
                velocityX = clamp((x - previous.x()) / ticks, -1.5D, 1.5D);
                velocityY = clamp((y - previous.y()) / ticks, -1.5D, 1.5D);
                velocityZ = clamp((z - previous.z()) / ticks, -1.5D, 1.5D);
            }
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
            if (now - data.graceUntilNanos < 0L) return;
            if (attacker.gameMode() == GameMode.SPECTATOR || attacker.gameMode() == GameMode.CREATIVE) return;
            if (now - attack.receivedAtNanos() > TimeUnit.MILLISECONDS.toNanos(1100L)) return;
            verdict = computeVerdict(data, attack, attacker, target, captureSkewNanos, now);
            data.lastAttackYaw = attacker.yaw();
            data.lastAttackPitch = attacker.pitch();
            data.lastAttackAtNanos = now;
        }
        if (verdict.weight() <= 0) return;
        if (!registerViolation(data, verdict.check(), verdict.weight(), attacker,
                verdict.distance(), verdict.limit(), System.nanoTime())) {
            return;
        }
        data.incrementCheck(verdict.check());
        if (verdict.rawFailure()) data.incrementCheck("EyeDistance");
        if (verdict.backward()) data.incrementCheck("BackwardReach");
        if (verdict.staticAim()) data.incrementCheck("StaticAim");
        if (verdict.lowPing()) data.incrementCheck("LowPingReach");
        if (verdict.viewMismatch()) data.incrementCheck("ViewMismatch");
        if (verdict.acceleration()) data.incrementCheck("KnockbackDelta");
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
        boolean viewMismatch = isViewMismatch(attacker, candidates, legalReach, nearestDistance);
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
        if (snapshot == null) return;
        long now = snapshot.capturedAtNanos();
        targetSnapshots.computeIfAbsent(snapshot.uniqueId(), ignored -> new TargetHistoryRing())
                .record(snapshot);
        if (targetSnapshots.size() <= TARGET_RING_SOFT_MAX) return;
        long cutoff = now - TARGET_RING_EXPIRY_NANOS;
        targetSnapshots.entrySet().removeIf(entry -> entry.getValue().lastUpdatedNanos() < cutoff);
        recentCombatVictims.entrySet().removeIf(
                entry -> now - entry.getValue() > COMBAT_SNAPSHOT_WINDOW_NANOS);
        int excess = targetSnapshots.size() - TARGET_RING_SOFT_MAX;
        if (excess <= 0) return;
        List<UUID> coldest = new ArrayList<>(targetSnapshots.entrySet().stream()
                .filter(entry -> !entry.getKey().equals(snapshot.uniqueId()))
                .sorted(Comparator.comparingLong(entry -> entry.getValue().lastUpdatedNanos()))
                .limit(Math.min(excess, TARGET_RING_EVICT_BATCH))
                .map(Map.Entry::getKey)
                .toList());
        for (UUID key : coldest) {
            targetSnapshots.remove(key);
        }
    }

    private List<TargetSnapshot> collectRewoundSnapshots(TargetSnapshot latest, long attackNanos, long rewindNanos) {
        TargetHistoryRing ring = targetSnapshots.get(latest.uniqueId());
        List<TargetSnapshot> samples = ring == null
                ? new ArrayList<>(List.of(latest))
                : ring.collectWindow(latest, attackNanos - rewindNanos,
                        Math.max(attackNanos, latest.capturedAtNanos()) + TimeUnit.MILLISECONDS.toNanos(50L));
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

    private boolean isViewMismatch(PlayerSnapshot attacker, List<TargetSnapshot> candidates,
                                   double legalReach, double nearestDistance) {
        if (nearestDistance > legalReach + 0.35D || attacker.pingMillis() > 180) return false;
        if (!Double.isFinite(attacker.directionX()) || !Double.isFinite(attacker.directionY())
                || !Double.isFinite(attacker.directionZ())) {
            return false;
        }
        Vector origin = new Vector(attacker.eyeX(), attacker.eyeY(), attacker.eyeZ());
        Vector direction = new Vector(attacker.directionX(), attacker.directionY(), attacker.directionZ());
        for (TargetSnapshot target : candidates) {
            BoundingBox box = new BoundingBox(target.minX(), target.minY(), target.minZ(),
                    target.maxX(), target.maxY(), target.maxZ());
            try {
                RayTraceResult result = box.expand(0.24D).rayTrace(origin, direction, legalReach + 0.35D);
                if (result != null) {
                    return false;
                }
            } catch (IllegalArgumentException exception) {
                return false;
            }
        }
        return true;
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
            long cutoff = now - TimeUnit.SECONDS.toNanos(5L);
            data.targetHistory.entrySet().removeIf(entry -> entry.getValue().atNanos() < cutoff);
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
                && distanceIncrease > 0.55D && distance > 2.75D;
    }

    private boolean registerViolation(PlayerData data, String check, int weight, PlayerSnapshot attacker,
                                      double distance, double legalReach, long now) {
        if (!current(data) || data.enforcementScheduled.get()) return false;
        if (lagGuard.shouldSuppress(now)) {
            data.staticAimCount.set(0);
            data.lastViolationNanos = now;
            return false;
        }
        if (data.lastViolationNanos != Long.MIN_VALUE
                && now - data.lastViolationNanos < TimeUnit.MILLISECONDS.toNanos(90L)) return false;
        data.lastViolationNanos = now;
        data.lastCleanDecayNanos = now;
        int updated = data.violationLevel.updateAndGet(value -> Math.min(100, value + Math.max(1, weight)));
        detections.incrementAndGet();
        if (updated >= settings.alertViolationLevel()
                && (data.lastAlertNanos == Long.MIN_VALUE || now - data.lastAlertNanos >= ALERT_COOLDOWN_NANOS)) {
            data.lastAlertNanos = now;
            sendAlert(data, check, updated, attacker, distance, legalReach);
        }
        if (settings.kickEnabled() && updated >= settings.kickViolationLevel()
                && data.enforcementScheduled.compareAndSet(false, true)) {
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
                data.violationLevel.updateAndGet(value -> Math.max(0, value - decay));
                data.lastCleanDecayNanos = now;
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
        NlacNettyBridge.dispatchAlert(scheduler, logger, message, "Reach", data.playerName);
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
            if (!data.active || playerData.get(data.playerId) != data || !data.player.isOnline()) {
                data.enforcementScheduled.set(false);
                return;
            }
            boolean kicked = false;
            try {
                data.player.kick(reason);
                kicks.incrementAndGet();
                kicked = true;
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

    void handleChannelClosed(UUID playerId, PlayerData data) {
        if (playerData.remove(playerId, data)) {
            data.active = false;
            clearSessionState(data);
        }
    }

    private static void clearSessionState(PlayerData data) {
        data.pendingAttacks.clear();
        data.pendingKeepAlives.clear();
        data.keepAliveOrder.clear();
        data.targetHistory.clear();
        data.movementSnapshot = null;
    }

    void onInboundInteractPacket(PlayerData data, Object message, long now) {
        if (!data.active || !isEnabled()) return;
        AttackPacketAccess access = ATTACK_PACKET_ACCESS.get(message.getClass());
        AttackSample sample = access.readAttack(message, now, data.nextAttackSequence());
        if (sample != null) {
            data.recordAttack(sample);
        } else if (access.supported) {
            warnReadFailure("interact packet " + message.getClass().getName());
        }
    }

    void onInboundKeepAlivePacket(PlayerData data, Object message, long now) {
        if (!data.active || !isEnabled()) return;
        long id = readLongPacketId(message);
        if (id != Long.MIN_VALUE) data.recordKeepAliveResponse(id, now);
    }

    void onOutboundKeepAlivePacket(PlayerData data, Object message, long now) {
        if (!data.active || !isEnabled()) return;
        long id = readLongPacketId(message);
        if (id != Long.MIN_VALUE) data.recordKeepAliveSent(id, now);
    }

    private static void warnReadFailure(String what) {
        if (PACKET_READ_FAILURE_LOGGED.compareAndSet(false, true)) {
            Logger.getLogger(ReachCheck.class.getName()).warning(
                    "[NLAC] Could not read " + what + "; reach detection is reduced.");
        }
    }

    private static void warnAccessorFailure(String what) {
        if (ACCESSOR_FAILURE_LOGGED.compareAndSet(false, true)) {
            Logger.getLogger(ReachCheck.class.getName()).warning(
                    "[NLAC] No supported accessor for " + what + "; reach detection cannot run.");
        }
    }

    private void markGrace(PlayerData data, long graceNanos) {
        if (!data.active) return;
        synchronized (data) {
            data.graceUntilNanos = Math.max(data.graceUntilNanos, System.nanoTime() + graceNanos);
        }
    }

    private void resetTransientState(PlayerData data, long graceNanos) {
        if (!data.active) return;
        synchronized (data) {
            data.graceUntilNanos = Math.max(data.graceUntilNanos, System.nanoTime() + graceNanos);
            data.pendingAttacks.clear();
            data.movementSnapshot = null;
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
            Method entityIdMethod = findMethod(type, "getEntityId", "entityId", "getId", "id");
            Field entityIdField = findIntField(type, "entityId", "id", "b", "a");
            if (directAttack) {
                if (entityIdMethod == null && entityIdField == null) {
                    warnAccessorFailure(type.getName() + " entity id");
                }
                return new AttackPacketAccess(true, null, null, entityIdMethod, entityIdField, null);
            }
            Method actionMethod = findMethod(type, "getAction", "action", "getActionType");
            Field actionField = findActionField(type);
            Method typeMethod = null;
            Class<?> actionClass = actionMethod == null ? (actionField == null ? null : actionField.getType())
                    : actionMethod.getReturnType();
            if (actionClass != null && !actionClass.isEnum()) {
                typeMethod = findMethod(actionClass, "getType", "getActionType", "type");
            }
            if (entityIdMethod == null && entityIdField == null) {
                warnAccessorFailure(type.getName() + " entity id");
            }
            return new AttackPacketAccess(false, actionMethod, actionField, entityIdMethod, entityIdField, typeMethod);
        }
    };

    private record AttackPacketAccess(boolean directAttack, Method actionMethod, Field actionField,
                                      Method entityIdMethod, Field entityIdField, Method actionTypeMethod,
                                      boolean supported) {
        private static final AttackPacketAccess UNSUPPORTED =
                new AttackPacketAccess(false, null, null, null, null, null, false);

        private AttackPacketAccess(boolean directAttack, Method actionMethod, Field actionField,
                                   Method entityIdMethod, Field entityIdField, Method actionTypeMethod) {
            this(directAttack, actionMethod, actionField, entityIdMethod, entityIdField, actionTypeMethod, true);
        }

        private AttackSample readAttack(Object packet, long now, long sequence) {
            try {
                if (!directAttack) {
                    Object action = actionMethod != null ? actionMethod.invoke(packet)
                            : actionField == null ? null : actionField.get(packet);
                    if (action == null) return null;
                    Object actionType = action;
                    if (!(action instanceof Enum<?>) && actionTypeMethod != null) {
                        actionType = actionTypeMethod.invoke(action);
                    }
                    if (!(actionType instanceof Enum<?> value) || !value.name().equals("ATTACK")) return null;
                }
                int entityId = -1;
                if (entityIdMethod != null) {
                    Object entityIdValue = entityIdMethod.invoke(packet);
                    if (entityIdValue instanceof Number number) entityId = number.intValue();
                } else if (entityIdField != null) {
                    entityId = entityIdField.getInt(packet);
                }
                return entityId < 0 ? null : new AttackSample(entityId, now, sequence);
            } catch (Error error) {
                throw error;
            } catch (ReflectiveOperationException | RuntimeException exception) {
                warnReadFailure("attack packet " + packet.getClass().getName());
                return null;
            }
        }
    }

    private static final ClassValue<Method> LONG_ID_METHODS = new ClassValue<>() {
        @Override
        protected Method computeValue(Class<?> type) {
            return findMethod(type, "getId", "id", "getKeepAliveId", "getRandomId");
        }
    };

    private static final ClassValue<Field> LONG_ID_FIELDS = new ClassValue<>() {
        @Override
        protected Field computeValue(Class<?> type) {
            return findField(type, long.class, "id", "a", "b");
        }
    };

    private static long readLongPacketId(Object packet) {
        try {
            Method method = LONG_ID_METHODS.get(packet.getClass());
            if (method != null) {
                Object value = method.invoke(packet);
                if (value instanceof Number number) return number.longValue();
            }
            Field field = LONG_ID_FIELDS.get(packet.getClass());
            if (field != null) return field.getLong(packet);
        } catch (Error error) {
            throw error;
        } catch (ReflectiveOperationException | RuntimeException exception) {
            warnReadFailure("keep-alive packet " + packet.getClass().getName());
        }
        return Long.MIN_VALUE;
    }

    private static Method findMethod(Class<?> type, String... names) {
        if (type == null) return null;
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
        if (type == null) return null;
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
        private final AtomicLong attackSequence = new AtomicLong();
        private final AtomicLong lastEvaluatedAttackSequence = new AtomicLong();
        private final Map<String, AtomicInteger> checkViolations = new ConcurrentHashMap<>();
        private final Map<Long, Long> pendingKeepAlives = new ConcurrentHashMap<>();
        private final ConcurrentLinkedQueue<KeepAliveSample> keepAliveOrder = new ConcurrentLinkedQueue<>();
        private final Map<UUID, TargetHistory> targetHistory = new ConcurrentHashMap<>();
        private final ConcurrentLinkedDeque<AttackSample> pendingAttacks = new ConcurrentLinkedDeque<>();
        private final Object pingLock = new Object();
        private final long[] pingSamples = new long[PING_SAMPLE_COUNT];
        private int pingSampleIndex;
        private int pingSampleCount;
        private volatile boolean active = true;
        private volatile MovementSnapshot movementSnapshot;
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
        private volatile boolean bypass;
        private volatile long bypassCheckedAtNanos = Long.MIN_VALUE;

        private PlayerData(Player player) {
            this.player = player;
            this.playerId = player.getUniqueId();
            this.playerName = player.getName();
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

        private AttackSample consumeAttack(int targetEntityId, long now) {
            AttackSample match = null;
            for (AttackSample sample : pendingAttacks) {
                long age = now - sample.receivedAtNanos();
                if (age < 0L || age > ATTACK_PACKET_MAX_AGE_NANOS) {
                    pendingAttacks.remove(sample);
                    continue;
                }
                if (sample.targetEntityId() == targetEntityId) {
                    pendingAttacks.remove(sample);
                    if (match == null || sample.receivedAtNanos() > match.receivedAtNanos()) {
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
            if (sentAt == null || now <= sentAt || now - sentAt > KEEP_ALIVE_EXPIRY_NANOS) return;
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
                    return Math.min(1000, Math.max(apiPing, FALLBACK_PING_MILLIS));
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
        private final TargetSnapshot[] ring = new TargetSnapshot[TARGET_HISTORY_CAPACITY];
        private int count;
        private int head;
        private volatile long lastUpdatedNanos;

        private synchronized void record(TargetSnapshot snapshot) {
            ring[head] = snapshot;
            head = (head + 1) % ring.length;
            if (count < ring.length) count++;
            lastUpdatedNanos = snapshot.capturedAtNanos();
        }

        private long lastUpdatedNanos() {
            return lastUpdatedNanos;
        }

        private synchronized int sampleCount() {
            return count;
        }

        private synchronized TargetSnapshot latestInWorld(UUID worldId) {
            if (count == 0) return null;
            int latestIdx = (head - 1 + ring.length) % ring.length;
            TargetSnapshot latest = ring[latestIdx];
            if (latest != null && worldId.equals(latest.worldId())) {
                return latest;
            }
            for (int i = 1; i < count; i++) {
                TargetSnapshot sample = ring[(head - 1 - i + ring.length) % ring.length];
                if (sample != null && worldId.equals(sample.worldId())) {
                    return sample;
                }
            }
            return null;
        }

        private synchronized List<TargetSnapshot> collectWindow(TargetSnapshot latest, long minNanos, long maxNanos) {
            List<TargetSnapshot> out = new ArrayList<>(count + 4);
            out.add(latest);
            TargetSnapshot prev = null;
            int start = (head - count + ring.length) % ring.length;
            for (int i = 0; i < count; i++) {
                TargetSnapshot sample = ring[(start + i) % ring.length];
                if (sample == null || !sample.worldId().equals(latest.worldId())) continue;
                long ts = sample.capturedAtNanos();
                if (ts < minNanos || ts > maxNanos) continue;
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
                            (prev.capturedAtNanos() + ts) / 2L));
                }
                prev = sample;
            }
            return out;
        }
    }

    private record Settings(boolean enabled, boolean kickEnabled, boolean pingCompensation,
                            boolean cancelGrossReach, double grossReachMargin,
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
                    config.getBoolean(root + "ping-compensation", true),
                    config.getBoolean(root + "cancel-gross-reach", true),
                    clamp(config.getDouble(root + "gross-reach-margin", DEFAULT_GROSS_REACH_MARGIN),
                            0.5D, 5.0D),
                    alertViolationLevel,
                    kickViolationLevel,
                    clamp(config.getDouble(root + "base-reach", DEFAULT_BASE_REACH), 3.0D, 3.5D),
                    clamp(config.getDouble(root + "distance-tolerance", 0.08D), 0.02D, 0.30D),
                    TimeUnit.MILLISECONDS.toNanos(clamp(config.getLong(root + "rewind-ms", 600L), 100L, 1500L)),
                    TimeUnit.MILLISECONDS.toNanos(clamp(config.getLong(root + "knockback-grace-ms", 120L),
                            50L, 1000L)),
                    text(config.getString(root + "messages.alert"), DEFAULT_ALERT_MESSAGE),
                    text(config.getString(root + "messages.kick"), "&c[NLAC] Unfair reach detected."));
        }

        private static Settings disabled() {
            return new Settings(false, false, true, false, DEFAULT_GROSS_REACH_MARGIN,
                    5, 12, DEFAULT_BASE_REACH, 0.08D,
                    TimeUnit.MILLISECONDS.toNanos(600L), DEFAULT_KNOCKBACK_GRACE_NANOS,
                    DEFAULT_ALERT_MESSAGE, "&c[NLAC] Unfair reach detected.");
        }

        private static int clamp(int value, int minimum, int maximum) {
            return Math.max(minimum, Math.min(maximum, value));
        }

        private static long clamp(long value, long minimum, long maximum) {
            return Math.max(minimum, Math.min(maximum, value));
        }

        private static double clamp(double value, double minimum, double maximum) {
            return Double.isFinite(value) ? Math.max(minimum, Math.min(maximum, value)) : minimum;
        }

        private static String text(String value, String fallback) {
            return value == null || value.isBlank() ? fallback : value;
        }
    }

    private static final String DEFAULT_ALERT_MESSAGE = "&8[&cNLAC&8] &e{player} &7failed Reach &8(&c{check}&8) "
            + "&7| &eVL &c{vl} &8| &7XYZ: &f{x}, {y}, {z} &8| &7Ping: &f{ping}ms "
            + "&8| &7Distance: &c{distance} &8>&7 limit &f{limit}";
}
