package me.nolag.modules.anticheat;

import me.nolag.NoLag;
import me.nolag.platform.SchedulerAdapter;
import org.bukkit.Bukkit;
import me.nolag.text.AdventureText;
import net.kyori.adventure.text.Component;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerRiptideEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerVelocityEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class SpeedCheck implements Listener {
    private static final String BYPASS_PERMISSION = "nolag.anticheat.bypass";
    private static final long TICK_NANOS = TimeUnit.MILLISECONDS.toNanos(50L);
    private static final long COALESCED_PACKET_MAX_NANOS = TimeUnit.MILLISECONDS.toNanos(38L);
    private static final long DELAYED_PACKET_MIN_NANOS = TimeUnit.MILLISECONDS.toNanos(60L);
    private static final long SNAPSHOT_MAX_AGE_NANOS = TimeUnit.MILLISECONDS.toNanos(900L);
    private static final long SNAPSHOT_REFRESH_THRESHOLD_NANOS = TimeUnit.MILLISECONDS.toNanos(450L);
    private static final long SNAPSHOT_REFRESH_INTERVAL_TICKS = 10L;
    private static final long TELEPORT_GRACE_NANOS = TimeUnit.MILLISECONDS.toNanos(2200L);
    private static final long VELOCITY_GRACE_NANOS = TimeUnit.MILLISECONDS.toNanos(1400L);
    private static final long FALL_DAMAGE_GRACE_NANOS = TimeUnit.MILLISECONDS.toNanos(350L);
    private static final long CHECK_COOLDOWN_NANOS = TimeUnit.MILLISECONDS.toNanos(750L);
    private static final long CLEAN_DECAY_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(3L);
    private static final long GRACE_BUDGET_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(10L);
    private static final long GRACE_BUDGET_NANOS = TimeUnit.SECONDS.toNanos(3L);
    private static final long GRACE_DAMAGE_BUDGET_NANOS = TimeUnit.SECONDS.toNanos(6L);
    private static final double STREAK_LIMIT = 2.0D;
    private static final double STREAK_LEAK_PER_CLEAN_PACKET = 0.25D;
    private static final long SNAPSHOT_REUSE_NANOS = TimeUnit.MILLISECONDS.toNanos(200L);
    private static final long IDLE_REFRESH_SKIP_NANOS = TimeUnit.SECONDS.toNanos(2L);
    private static final int ALERT_LEVEL_STEP = 5;
    private static final AtomicBoolean ACCESSOR_FAILURE_LOGGED = new AtomicBoolean();
    private static final AtomicBoolean POSITION_FAILURE_LOGGED = new AtomicBoolean();
    private static final AtomicBoolean COORDINATE_FAILURE_LOGGED = new AtomicBoolean();
    private static final double PACKET_RATE_REFILL_PER_SECOND = 21.2D;
    private static final double PACKET_RATE_BASE_BURST = 24.0D;
    private static final double PACKET_RATE_MAX_PING_BURST = 12.0D;
    private static final double[] FOOTPRINT_OFFSETS = new double[]{-0.29D, 0.29D};
    private static final Attribute MOVEMENT_SPEED_ATTRIBUTE = resolveMovementSpeedAttribute();
    private static final MethodType POSITION_FLAG_TYPE = MethodType.methodType(boolean.class, Object.class);
    private static final MethodType COORDINATE_ACCESSOR_TYPE = MethodType.methodType(double.class, Object.class, double.class);

    private static final ClassValue<PacketAccessors> PACKET_ACCESSORS = new ClassValue<>() {
        @Override
        protected PacketAccessors computeValue(Class<?> type) {
            if (!isMovementPacket(type)) return PacketAccessors.UNSUPPORTED;
            try {
                Method hasPositionMethod = findNamedMethodWithReturnType(type, boolean.class, "hasPosition", "hasPos");
                Method xMethod = findCoordinateMethod(type, "getX", "x");
                Method yMethod = findCoordinateMethod(type, "getY", "y");
                Method zMethod = findCoordinateMethod(type, "getZ", "z");
                if (hasPositionMethod == null || xMethod == null || yMethod == null || zMethod == null) {
                    warnAccessorFailure(type);
                    return PacketAccessors.UNSUPPORTED;
                }
                MethodHandle hasPosition = unreflectMethod(hasPositionMethod).asType(POSITION_FLAG_TYPE);
                MethodHandle isOnGround = resolveOnGroundHandle(type);
                MethodHandle x = unreflectMethod(xMethod).asType(COORDINATE_ACCESSOR_TYPE);
                MethodHandle y = unreflectMethod(yMethod).asType(COORDINATE_ACCESSOR_TYPE);
                MethodHandle z = unreflectMethod(zMethod).asType(COORDINATE_ACCESSOR_TYPE);
                return new PacketAccessors(hasPosition, isOnGround, x, y, z, true);
            } catch (IllegalAccessException | RuntimeException | LinkageError exception) {
                warnAccessorFailure(type);
                return PacketAccessors.UNSUPPORTED;
            }
        }
    };

    private final SchedulerAdapter scheduler;
    private final NlacNettyBridge nettyBridge;
    private final NlacLagGuard lagGuard;
    private final Logger logger;
    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();
    private final LongAdder detections = new LongAdder();
    private final LongAdder kicks = new LongAdder();
    private volatile Settings settings = Settings.disabled();
    private volatile boolean enabled;
    private volatile SchedulerAdapter.TaskHandle snapshotRefreshTask;

    public SpeedCheck(NoLag plugin) {
        this(plugin, new NlacNettyBridge(plugin), new NlacLagGuard());
    }

    SpeedCheck(NoLag plugin, NlacNettyBridge nettyBridge, NlacLagGuard lagGuard) {
        this.scheduler = plugin.getSchedulerAdapter();
        this.nettyBridge = Objects.requireNonNull(nettyBridge, "nettyBridge cannot be null");
        this.lagGuard = Objects.requireNonNull(lagGuard, "lagGuard cannot be null");
        this.logger = plugin.getLogger();
    }

    public synchronized void reload(boolean pluginEnabled, FileConfiguration config) {
        stop();
        settings = Settings.load(config, pluginEnabled);
        enabled = settings.enabled();
        if (!enabled || scheduler == null) return;
        scheduler.runGlobal(() -> {
            if (!isEnabled()) return;
            Player[] onlinePlayers = Bukkit.getOnlinePlayers().toArray(Player[]::new);
            for (Player player : onlinePlayers) {
                scheduler.runEntity(player, () -> track(player));
            }
        });
        snapshotRefreshTask = scheduler.runGlobalTimer(
                this::refreshStaleSnapshots, SNAPSHOT_REFRESH_INTERVAL_TICKS, SNAPSHOT_REFRESH_INTERVAL_TICKS);
    }

    public synchronized void stop() {
        enabled = false;
        SchedulerAdapter.TaskHandle refreshTask = snapshotRefreshTask;
        snapshotRefreshTask = null;
        if (refreshTask != null) {
            refreshTask.cancel();
        }
        for (Session session : sessions.values()) retire(session);
        sessions.clear();
    }

    private void refreshStaleSnapshots() {
        if (!isEnabled() || sessions.isEmpty()) return;
        long now = System.nanoTime();
        boolean folia = scheduler != null && scheduler.isFolia();
        for (Session session : sessions.values()) {
            if (!session.active) continue;
            Snapshot snap = session.snapshot;
            if (snap != null && snap.active() && now - snap.capturedAtNanos() < SNAPSHOT_REFRESH_THRESHOLD_NANOS) {
                continue;
            }
            long lastMove = session.lastMoveEventNanos;
            if (lastMove != Long.MIN_VALUE && now - lastMove > IDLE_REFRESH_SKIP_NANOS) {
                continue;
            }
            if (folia && scheduler != null) {
                scheduler.runEntity(session.player, () -> updateSnapshot(session));
            } else {
                updateSnapshot(session);
            }
        }
    }

    private void requestSnapshotRefresh(Session session, long now) {
        if (scheduler == null || !session.active || !isEnabled()) return;
        long lastRequest = session.lastSnapshotRefreshRequestNanos.get();
        if (lastRequest != Long.MIN_VALUE && now - lastRequest < 150_000_000L) {
            return;
        }
        if (session.lastSnapshotRefreshRequestNanos.compareAndSet(lastRequest, now)) {
            scheduler.runEntity(session.player, () -> updateSnapshot(session));
        }
    }

    public boolean isEnabled() {
        return enabled && settings.enabled();
    }

    public int getTrackedPlayerCount() {
        return sessions.size();
    }

    public long getPacketProtectedCount() {
        return sessions.values().stream()
                .filter(session -> session.active && nettyBridge.isInstalled(session.id))
                .count();
    }

    public long getDetectionCount() {
        return detections.sum();
    }

    public long getKickCount() {
        return kicks.sum();
    }

    public boolean isKickEnabled() {
        return isEnabled() && settings.kickEnabled();
    }

    public long getTotalViolationLevel() {
        long total = 0L;
        for (Session session : sessions.values()) {
            if (session.active) {
                total += session.violationLevel.get();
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
        Session session = sessions.remove(event.getPlayer().getUniqueId());
        if (session != null) retire(session);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        markGrace(event.getPlayer(), TELEPORT_GRACE_NANOS);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        markGrace(event.getPlayer(), TELEPORT_GRACE_NANOS);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        markGrace(event.getPlayer(), TELEPORT_GRACE_NANOS);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onVelocity(PlayerVelocityEvent event) {
        markGrace(event.getPlayer(), VELOCITY_GRACE_NANOS);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRiptide(PlayerRiptideEvent event) {
        markGrace(event.getPlayer(), VELOCITY_GRACE_NANOS, GRACE_BUDGET_NANOS);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onToggleGlide(org.bukkit.event.entity.EntityToggleGlideEvent event) {
        if (event.getEntity() instanceof Player player) {
            markGrace(player, VELOCITY_GRACE_NANOS, GRACE_BUDGET_NANOS);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player player)) return;
        EntityDamageEvent.DamageCause cause = event.getCause();
        if (cause == EntityDamageEvent.DamageCause.FALL) {
            markGrace(player, FALL_DAMAGE_GRACE_NANOS);
        } else if (isKnockbackDamageCause(cause)) {
            markGrace(player, VELOCITY_GRACE_NANOS,
                    cause == EntityDamageEvent.DamageCause.PROJECTILE ? GRACE_DAMAGE_BUDGET_NANOS : -1L);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        markPistonGrace(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        markPistonGrace(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        if (!isEnabled() || !event.hasChangedPosition()) return;
        Player player = event.getPlayer();
        Session session = sessions.get(player.getUniqueId());
        if (session == null) return;
        session.lastMoveEventNanos = System.nanoTime();
        updateSnapshot(session);
        if (nettyBridge.isBukkitFallbackActive(player.getUniqueId()) && event.getTo() != null) {
            inspectBukkitMove(session, event.getTo().getX(), event.getTo().getY(), event.getTo().getZ(),
                    System.nanoTime());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onKick(PlayerKickEvent event) {
        if (!event.isCancelled()) return;
        Session session = sessions.get(event.getPlayer().getUniqueId());
        if (session != null) {
            session.kickScheduled.set(false);
        }
    }

    private void track(Player player) {
        if (!isEnabled() || player == null || !player.isOnline()) return;
        UUID uuid = player.getUniqueId();
        Session existing = sessions.get(uuid);
        if (existing != null && existing.active && existing.player == player) return;
        Session session = new Session(player);
        Session previous = sessions.put(uuid, session);
        if (previous != null) retire(previous);
        updateSnapshot(session);
        nettyBridge.registerSpeed(player, this, session);
    }

    private void updateSnapshot(Session session) {
        if (!current(session)) return;
        Player player = session.player;
        if (!player.isOnline()) {
            sessions.remove(session.id, session);
            retire(session);
            return;
        }

        long now = System.nanoTime();
        Snapshot previous = session.snapshot;
        NlacUtils.GraceState currentGrace = session.graceState.get();
        boolean graceActive = isGraceActive(currentGrace, now);
        if (player.hasPermission(BYPASS_PERMISSION)
                || player.getGameMode() == GameMode.CREATIVE
                || player.getGameMode() == GameMode.SPECTATOR) {
            session.lastSnapshotPosition = null;
            session.lastBlockWorld = null;
            session.snapshot = Snapshot.inactive(now, currentGrace.untilNanos(), graceActive);
            return;
        }

        Location location = player.getLocation();
        World world = player.getWorld();
        double locX = location.getX();
        double locY = location.getY();
        double locZ = location.getZ();
        int blockX = floor(locX);
        int blockY = floor(locY);
        int blockZ = floor(locZ);
        if (!world.isChunkLoaded(blockX >> 4, blockZ >> 4)) {
            session.lastSnapshotPosition = null;
            session.lastBlockWorld = null;
            session.snapshot = Snapshot.inactive(now, currentGrace.untilNanos(), graceActive);
            return;
        }

        UUID worldId = world.getUID();
        boolean sprinting = player.isSprinting();
        if (previous != null && previous.active()
                && now - previous.capturedAtNanos() < SNAPSHOT_REUSE_NANOS
                && worldId.equals(session.lastBlockWorld)
                && session.lastBlockX == blockX && session.lastBlockY == blockY
                && session.lastBlockZ == blockZ
                && previous.sprinting() == sprinting) {
            return;
        }
        session.lastBlockWorld = worldId;
        session.lastBlockX = blockX;
        session.lastBlockY = blockY;
        session.lastBlockZ = blockZ;
        boolean gliding = player.isGliding();
        boolean riptiding = player.isRiptiding();
        boolean flying = player.isFlying();
        boolean inVehicle = player.isInsideVehicle();
        boolean levitating = player.hasPotionEffect(PotionEffectType.LEVITATION);
        boolean stateExempt = flying || gliding || riptiding || inVehicle || levitating;
        MovementProfile movement = readMovementSpeed(player);

        boolean solidSupport = false;
        boolean specialGeometry = false;
        boolean climbing = player.isClimbing();
        boolean inSpecialBlock = false;
        boolean inWater = player.isInWater() || player.isSwimming();
        boolean inLava = player.isInLava();
        double friction = 0.6D;
        double surfaceSpeedMultiplier = 1.0D;
        boolean lowCeiling = false;
        Material surfaceMaterial = Material.AIR;

        if (!stateExempt) {
            int minHeight = world.getMinHeight();
            int maxHeight = world.getMaxHeight() - 1;
            int surfaceY = Math.max(minHeight, Math.min(maxHeight, floor(locY - 0.05D)));
            int bodyY = Math.max(minHeight, Math.min(maxHeight, blockY));
            int lowerCeilingY = Math.max(minHeight, Math.min(maxHeight, floor(locY + 1.85D)));
            int upperCeilingY = Math.max(minHeight, Math.min(maxHeight, floor(locY + 2.05D)));
            Block surfaceBlock = world.getBlockAt(blockX, surfaceY, blockZ);
            Block bodyBlock = bodyY == surfaceY ? surfaceBlock : world.getBlockAt(blockX, bodyY, blockZ);
            surfaceMaterial = surfaceBlock.getType();
            Material bodyMaterial = bodyBlock.getType();
            BlockData blockData = surfaceBlock.getBlockData();
            specialGeometry = isSpecialGeometry(surfaceMaterial, blockData);
            climbing = climbing || isClimbingMaterial(bodyMaterial) || isClimbingMaterial(surfaceMaterial);
            inSpecialBlock = isSpecialMovementBlock(bodyMaterial) || isSpecialMovementBlock(surfaceMaterial);
            inWater = inWater || bodyMaterial == Material.WATER;
            inLava = inLava || bodyMaterial == Material.LAVA;
            int soulSpeedLevel = getBootEnchantmentLevel(player, Enchantment.SOUL_SPEED);
            solidSupport = isGroundSupport(surfaceMaterial, blockData);
            friction = getFriction(surfaceMaterial);
            surfaceSpeedMultiplier = getSurfaceSpeedMultiplier(surfaceMaterial, soulSpeedLevel,
                    movement.soulSpeedModifier());
            lowCeiling = world.getBlockAt(blockX, lowerCeilingY, blockZ).getType().isSolid()
                    || (upperCeilingY != lowerCeilingY
                    && world.getBlockAt(blockX, upperCeilingY, blockZ).getType().isSolid());

            int prevSampleX = Integer.MIN_VALUE;
            for (double ox : FOOTPRINT_OFFSETS) {
                int sx = floor(locX + ox);
                if (sx == prevSampleX) {
                    continue;
                }
                prevSampleX = sx;
                int prevSampleZ = Integer.MIN_VALUE;
                for (double oz : FOOTPRINT_OFFSETS) {
                    int sz = floor(locZ + oz);
                    if (sz == prevSampleZ || (sx == blockX && sz == blockZ)) {
                        continue;
                    }
                    prevSampleZ = sz;
                    if (!world.isChunkLoaded(sx >> 4, sz >> 4)) continue;
                    Block sampleSurface = world.getBlockAt(sx, surfaceY, sz);
                    Block sampleBody = bodyY == surfaceY ? sampleSurface : world.getBlockAt(sx, bodyY, sz);
                    Material sampleSurfaceType = sampleSurface.getType();
                    Material sampleBodyType = bodyY == surfaceY ? sampleSurfaceType : sampleBody.getType();
                    if (!specialGeometry) {
                        specialGeometry = isSpecialGeometry(sampleSurfaceType, sampleSurface.getBlockData());
                    }
                    climbing |= isClimbingMaterial(sampleBodyType) || isClimbingMaterial(sampleSurfaceType);
                    inSpecialBlock |= isSpecialMovementBlock(sampleBodyType) || isSpecialMovementBlock(sampleSurfaceType);
                    inWater |= sampleBodyType == Material.WATER;
                    inLava |= sampleBodyType == Material.LAVA;
                    solidSupport |= isGroundSupport(sampleSurfaceType, sampleSurface.getBlockData());
                    if (!lowCeiling) {
                        lowCeiling = world.getBlockAt(sx, lowerCeilingY, sz).getType().isSolid()
                                || (upperCeilingY != lowerCeilingY
                                && world.getBlockAt(sx, upperCeilingY, sz).getType().isSolid());
                    }
                }
            }
        }

        boolean exempt = stateExempt || inWater || inLava || climbing || inSpecialBlock;
        if (previous != null && previous.riptiding() && !riptiding) {
            NlacUtils.GraceState updated = extendGrace(session.graceState, now, VELOCITY_GRACE_NANOS);
            graceActive = true;
            currentGrace = updated;
        }
        double walkSpeedScale = clamp(player.getWalkSpeed() / 0.2D, 0.05D, 3.0D);
        int jumpBoostAmplifier = getAmplifier(player, PotionEffectType.JUMP_BOOST);
        int ping = Math.max(0, player.getPing());
        boolean hasGrace = graceActive;
        long graceUntil = graceActive ? currentGrace.untilNanos() : Long.MIN_VALUE;
        if (previous != null && previous.hasGrace() && now - previous.graceUntilNanos() < 0L
                && (!hasGrace || previous.graceUntilNanos() - graceUntil > 0L)) {
            hasGrace = true;
            graceUntil = previous.graceUntilNanos();
        }

        boolean onGround = player.isOnGround() && (solidSupport || stateExempt);
        Snapshot next = new Snapshot(true, worldId, ping, onGround, exempt, riptiding, specialGeometry,
                lowCeiling, friction, surfaceSpeedMultiplier,
                movement.speed(), sprinting, walkSpeedScale, jumpBoostAmplifier, now, graceUntil, hasGrace);
        session.snapshot = next;
        session.lastSnapshotPosition = new SnapshotPosition(worldId, locX, locY, locZ, now);

        if (previous == null || !previous.active() || previous.worldId() == null
                || !previous.worldId().equals(worldId) || previous.exempt() != exempt) {
            resetMovementState(session);
        }
    }

    private static Attribute resolveMovementSpeedAttribute() {
        for (String fieldName : new String[]{"MOVEMENT_SPEED", "GENERIC_MOVEMENT_SPEED"}) {
            try {
                java.lang.reflect.Field field = Attribute.class.getField(fieldName);
                Object value = field.get(null);
                if (value instanceof Attribute attribute) return attribute;
            } catch (ReflectiveOperationException | LinkageError | RuntimeException ignored) {
            }
        }
        return null;
    }

    private MovementProfile readMovementSpeed(Player player) {
        AttributeInstance attribute = null;
        if (MOVEMENT_SPEED_ATTRIBUTE != null) {
            try {
                attribute = player.getAttribute(MOVEMENT_SPEED_ATTRIBUTE);
            } catch (LinkageError | RuntimeException ignored) {
            }
        }
        PotionEffect speed = player.getPotionEffect(PotionEffectType.SPEED);
        PotionEffect slowness = player.getPotionEffect(PotionEffectType.SLOWNESS);
        if (attribute == null) {
            double fallback = 0.1D;
            if (speed != null) fallback *= 1.0D + 0.2D * (speed.getAmplifier() + 1);
            if (slowness != null) fallback *= Math.max(0.05D, 1.0D - 0.15D * (slowness.getAmplifier() + 1));
            return new MovementProfile(clamp(fallback, 0.01D, 2.0D), false);
        }
        double value = attribute.getValue();
        if (!Double.isFinite(value) || value <= 0.0D) value = 0.1D;
        boolean hasSpeedModifier = false;
        boolean hasSlownessModifier = false;
        boolean hasSprintingModifier = false;
        boolean hasSoulSpeedModifier = false;
        for (AttributeModifier modifier : attribute.getModifiers()) {
            String key = modifier.getKey().getKey().toLowerCase(Locale.ROOT);
            if (key.equals("effect.speed") || key.equals("speed")) {
                hasSpeedModifier = true;
            } else if (key.equals("effect.slowness") || key.equals("slowness")) {
                hasSlownessModifier = true;
            } else if (key.equals("sprinting")) {
                hasSprintingModifier = true;
            } else if (key.equals("soul_speed") || key.equals("effect.soul_speed")) {
                hasSoulSpeedModifier = true;
            }
        }
        if (hasSprintingModifier) {
            value /= 1.3D;
        }
        if (speed != null && !hasSpeedModifier) {
            value *= 1.0D + 0.2D * (speed.getAmplifier() + 1);
        }
        if (slowness != null && !hasSlownessModifier) {
            value *= Math.max(0.05D, 1.0D - 0.15D * (slowness.getAmplifier() + 1));
        }
        return new MovementProfile(clamp(value, 0.01D, 2.0D), hasSoulSpeedModifier);
    }

    private static void warnAccessorFailure(Class<?> type) {
        if (ACCESSOR_FAILURE_LOGGED.compareAndSet(false, true)) {
            Logger.getLogger(SpeedCheck.class.getName()).warning(
                    "[NLAC] Speed packet accessors are unavailable for " + type.getName()
                            + "; the speed check is running without packet data.");
        }
    }

    private boolean current(Session session) {
        return session != null && session.active && isEnabled() && sessions.get(session.id) == session;
    }

    private void retire(Session session) {
        session.active = false;
        nettyBridge.unregisterSpeed(session.id, session);
        session.graceState.set(NlacUtils.GraceState.NONE);
        session.snapshot = Snapshot.inactive(System.nanoTime(), Long.MIN_VALUE, false);
    }

    void handleChannelClosed(UUID playerId, Session session) {
        if (sessions.remove(playerId, session)) {
            session.active = false;
            session.graceState.set(NlacUtils.GraceState.NONE);
            session.snapshot = Snapshot.inactive(System.nanoTime(), Long.MIN_VALUE, false);
        }
    }

    void onInboundMovementPacket(Session session, Object message, long now) {
        if (!session.active || !isEnabled()) return;
        PacketAccessors accessors = PACKET_ACCESSORS.get(message.getClass());
        if (accessors.supported()) {
            inspectPacket(session, message, accessors, now);
        }
    }

    private void markGrace(Player player, long durationNanos) {
        markGrace(player, durationNanos, -1L);
    }

    private void markGrace(Player player, long durationNanos, long budgetNanos) {
        Session session = sessions.get(player.getUniqueId());
        if (session == null || !session.active) return;
        long now = System.nanoTime();
        if (budgetNanos > 0L && !consumeGraceBudget(session, now, durationNanos, budgetNanos)) return;
        extendGrace(session.graceState, now, durationNanos);
        resetMovementState(session);
    }

    private boolean consumeGraceBudget(Session session, long now, long durationNanos, long budgetNanos) {
        synchronized (session.graceBudgetLock) {
            if (session.graceBudgetWindowStartNanos == Long.MIN_VALUE
                    || now - session.graceBudgetWindowStartNanos >= GRACE_BUDGET_WINDOW_NANOS) {
                session.graceBudgetWindowStartNanos = now;
                session.graceBudgetUsedNanos = 0L;
            }
            if (session.graceBudgetUsedNanos + durationNanos > budgetNanos) {
                return false;
            }
            session.graceBudgetUsedNanos += durationNanos;
            return true;
        }
    }

    static NlacUtils.GraceState extendGrace(AtomicReference<NlacUtils.GraceState> stateRef, long now, long durationNanos) {
        return NlacUtils.extendGrace(stateRef, now, durationNanos);
    }

    static boolean clearExpiredGrace(AtomicReference<NlacUtils.GraceState> stateRef, long now) {
        return NlacUtils.clearExpiredGrace(stateRef, now);
    }

    static boolean isGraceActive(NlacUtils.GraceState state, long now) {
        return NlacUtils.isGraceActive(state, now);
    }

    private void resetMovementState(Session session) {
        session.resetGeneration.incrementAndGet();
    }

    private void applyNettyReset(Session session, long now) {
        session.lastPacketAtNanos = Long.MIN_VALUE;
        session.lastElapsedNanos = 0L;
        session.lastInspectionMode = 0;
        session.lastX = 0.0D;
        session.lastY = 0.0D;
        session.lastZ = 0.0D;
        session.lastDeltaX = 0.0D;
        session.lastDeltaZ = 0.0D;
        session.lastVelocityX = 0.0D;
        session.lastVelocityZ = 0.0D;
        session.lastHorizontalSpeed = 0.0D;
        session.lastGrounded = false;
        session.lastSpecialGeometry = false;
        session.lastFriction = 0.6D;
        session.airTicks = 0.0D;
        session.packetGroundTransitions = 0;
        session.violationPoints = 0.0D;
        session.lastCleanDecayNanos = now;
    }

    private void inspectPacket(Session session, Object packet, PacketAccessors accessors, long now) {
        if (!session.active || !isEnabled()) return;
        long generation = session.resetGeneration.get();
        if (session.appliedResetGeneration != generation) {
            applyNettyReset(session, now);
            session.appliedResetGeneration = generation;
        }
        if (!accessors.supported()) return;
        Snapshot snapshot = session.snapshot;
        if (snapshot == null || !snapshot.active()) return;
        boolean staleSnapshot = now - snapshot.capturedAtNanos() > SNAPSHOT_MAX_AGE_NANOS;
        if (staleSnapshot) {
            requestSnapshotRefresh(session, now);
        }

        if (clearExpiredGrace(session.graceState, now)) {
            resetPacketBaseline(session);
        }

        boolean hasPosition;
        try {
            hasPosition = (boolean) accessors.hasPosition().invokeExact(packet);
        } catch (Error error) {
            throw error;
        } catch (Throwable throwable) {
            if (POSITION_FAILURE_LOGGED.compareAndSet(false, true)) {
                logger.log(Level.WARNING, "[NLAC] Speed packets do not expose their position flag;"
                        + " falling back to the packet rate check only.", throwable);
            }
            return;
        }

        NlacUtils.GraceState currentGrace = session.graceState.get();
        boolean underGrace = (snapshot.hasGrace() && now - snapshot.graceUntilNanos() < 0L)
                || isGraceActive(currentGrace, now);

        if (!hasPosition) {
            if (underGrace) {
                session.lastPacketRateUpdateNanos = Long.MIN_VALUE;
                session.violationPoints = 0.0D;
                decayViolationLevel(session, now);
                return;
            }
            if (checkPacketRate(session, snapshot.ping(), now)) {
                registerViolation(session, "Timer", now);
            } else {
                decayViolationLevel(session, now);
            }
            return;
        }

        double x;
        double y;
        double z;
        boolean packetOnGround = snapshot.onGround();
        try {
            x = (double) accessors.x().invokeExact(packet, session.lastX);
            y = (double) accessors.y().invokeExact(packet, session.lastY);
            z = (double) accessors.z().invokeExact(packet, session.lastZ);
            if (accessors.isOnGround() != null) {
                packetOnGround = (boolean) accessors.isOnGround().invokeExact(packet);
            }
        } catch (Error error) {
            throw error;
        } catch (Throwable throwable) {
            if (COORDINATE_FAILURE_LOGGED.compareAndSet(false, true)) {
                logger.log(Level.WARNING, "[NLAC] Speed packet coordinates could not be read from "
                        + packet.getClass().getName() + "; movement checks are inactive.", throwable);
            }
            return;
        }

        evaluateCoordinates(session, snapshot, underGrace, staleSnapshot, x, y, z, packetOnGround, now, true);
    }

    private void inspectBukkitMove(Session session, double x, double y, double z, long now) {
        if (!session.active || !isEnabled()) return;
        long generation = session.resetGeneration.get();
        if (session.appliedResetGeneration != generation) {
            applyNettyReset(session, now);
            session.appliedResetGeneration = generation;
        }
        Snapshot snapshot = session.snapshot;
        if (snapshot == null || !snapshot.active()) return;
        boolean staleSnapshot = now - snapshot.capturedAtNanos() > SNAPSHOT_MAX_AGE_NANOS;
        if (staleSnapshot) {
            requestSnapshotRefresh(session, now);
        }
        if (clearExpiredGrace(session.graceState, now)) {
            resetPacketBaseline(session);
        }
        NlacUtils.GraceState currentGrace = session.graceState.get();
        boolean underGrace = (snapshot.hasGrace() && now - snapshot.graceUntilNanos() < 0L)
                || isGraceActive(currentGrace, now);
        evaluateCoordinates(session, snapshot, underGrace, staleSnapshot, x, y, z, snapshot.onGround(), now, false);
    }

    private void evaluateCoordinates(Session session, Snapshot snapshot, boolean underGrace,
                                     boolean staleSnapshot, double x, double y, double z,
                                     boolean packetOnGround, long now, boolean enforcePacketRate) {
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || Math.abs(x) > 3.0E7D || Math.abs(y) > 3.0E7D || Math.abs(z) > 3.0E7D) {
            return;
        }

        int mode = enforcePacketRate ? 1 : 2;
        if (session.lastInspectionMode != 0 && session.lastInspectionMode != mode) {
            resetPacketBaseline(session);
        }
        session.lastInspectionMode = mode;

        if (underGrace) {
            session.lastPacketRateUpdateNanos = Long.MIN_VALUE;
            session.violationPoints = 0.0D;
            decayViolationLevel(session, now);
            setBaseline(session, snapshot, x, y, z, packetOnGround, 0L, now);
            return;
        }

        boolean packetRateFailed = enforcePacketRate && checkPacketRate(session, snapshot.ping(), now);
        if (session.lastPacketAtNanos == Long.MIN_VALUE) {
            if (packetRateFailed) {
                registerViolation(session, "Timer", now);
            } else {
                decayViolationLevel(session, now);
            }
            setBaseline(session, snapshot, x, y, z, packetOnGround, 0L, now);
            return;
        }

        long elapsedNanos = Math.max(0L, now - session.lastPacketAtNanos);
        if (elapsedNanos > TimeUnit.SECONDS.toNanos(3L)) {
            session.violationPoints = 0.0D;
            if (packetRateFailed) {
                registerViolation(session, "Timer", now);
            } else {
                decayViolationLevel(session, now);
            }
            setBaseline(session, snapshot, x, y, z, packetOnGround, 0L, now);
            return;
        }
        double elapsedTicks = getElapsedTicks(elapsedNanos);

        double deltaX = x - session.lastX;
        double deltaY = y - session.lastY;
        double deltaZ = z - session.lastZ;
        double horizontalDistance = Math.hypot(deltaX, deltaZ);
        double totalDistance = Math.sqrt(deltaX * deltaX + deltaY * deltaY + deltaZ * deltaZ);
        double velocityX = deltaX / elapsedTicks;
        double velocityZ = deltaZ / elapsedTicks;
        double horizontalSpeed = Math.hypot(velocityX, velocityZ);
        double pingTolerance = Math.min(0.14D, 0.035D + snapshot.ping() * 0.00022D);
        boolean coalescedCatchUp = elapsedNanos < COALESCED_PACKET_MAX_NANOS
                && session.lastElapsedNanos > DELAYED_PACKET_MIN_NANOS;

        String immediateFailure = null;
        String streakFailure = null;
        double violationSpeedCap = -1.0D;

        boolean exempt = snapshot.exempt();
        if (checkExploitDelta(session, totalDistance, elapsedTicks, snapshot, pingTolerance)) {
            immediateFailure = "TeleportDelta";
        } else if (packetRateFailed) {
            immediateFailure = "Timer";
        } else if (!exempt && !staleSnapshot && coalescedCatchUp) {
            double windowTicks = getElapsedTicks(elapsedNanos + session.lastElapsedNanos);
            double windowDistance = Math.hypot(deltaX + session.lastDeltaX, deltaZ + session.lastDeltaZ);
            if (checkHorizontalSpeed(session, windowDistance, deltaY, windowTicks, snapshot, pingTolerance)) {
                streakFailure = "HorizontalSpeedWindow";
            }
        } else if (!exempt && !staleSnapshot && !coalescedCatchUp
                && checkHorizontalSpeed(session, horizontalDistance, deltaY, elapsedTicks, snapshot, pingTolerance)) {
            streakFailure = "HorizontalSpeed";
        } else if (!exempt && !staleSnapshot && !coalescedCatchUp
                && checkFrictionMomentum(session, velocityX, velocityZ, deltaY, elapsedTicks, snapshot, pingTolerance)) {
            streakFailure = "FrictionMomentum";
        } else if (!exempt && !staleSnapshot && !coalescedCatchUp
                && checkAirConsistency(session, velocityX, velocityZ, horizontalSpeed, elapsedTicks,
                snapshot, packetOnGround, pingTolerance)) {
            streakFailure = "AirSpeed";
        }

        if (immediateFailure != null) {
            session.violationPoints = 0.0D;
            registerViolation(session, immediateFailure, now);
        } else if (streakFailure != null) {
            session.violationPoints = Math.min(STREAK_LIMIT, session.violationPoints + 1.0D);
            if (session.violationPoints >= STREAK_LIMIT) {
                session.violationPoints = 0.0D;
                registerViolation(session, streakFailure, now);
            }
        } else {
            session.violationPoints = Math.max(0.0D, session.violationPoints - STREAK_LEAK_PER_CLEAN_PACKET);
            decayViolationLevel(session, now);
        }
        if (immediateFailure != null || streakFailure != null) {
            violationSpeedCap = getMaximumHorizontalSpeed(snapshot, session, elapsedTicks, pingTolerance)
                    / Math.max(1.0D, elapsedTicks);
        }
        setBaseline(session, snapshot, x, y, z, packetOnGround, elapsedNanos, now);
        if (violationSpeedCap >= 0.0D) {
            clampBaselineSpeed(session, violationSpeedCap);
        }
    }

    private void clampBaselineSpeed(Session session, double perTickAllowance) {
        double speed = session.lastHorizontalSpeed;
        if (speed <= perTickAllowance || speed <= 0.0D) return;
        double scale = perTickAllowance / speed;
        session.lastVelocityX *= scale;
        session.lastVelocityZ *= scale;
        session.lastHorizontalSpeed = perTickAllowance;
    }

    private boolean checkExploitDelta(Session session, double distance, double elapsedTicks,
                                      Snapshot snapshot, double pingTolerance) {
        double horizontalAllowance = getMaximumHorizontalSpeed(snapshot, session, elapsedTicks, pingTolerance);
        double verticalAllowance = 4.1D * elapsedTicks + 1.2D + snapshot.ping() * 0.012D;
        double maximumDistance = Math.max(5.5D, Math.sqrt(horizontalAllowance * horizontalAllowance
                + verticalAllowance * verticalAllowance));
        return distance > maximumDistance;
    }

    private boolean checkHorizontalSpeed(Session session, double horizontalDistance, double verticalDelta,
                                         double elapsedTicks, Snapshot snapshot, double pingTolerance) {
        double maximumDistance = getMaximumHorizontalSpeed(snapshot, session, elapsedTicks, pingTolerance);
        double safetyMargin = Math.max(0.025D, pingTolerance * 0.35D);
        double sprintJumpAllowance = snapshot.sprinting() ? 0.22D * snapshot.walkSpeedScale() : 0.0D;
        double jumpTransitionAllowance = session.lastGrounded && verticalDelta > 0.08D
                ? Math.min(0.20D, verticalDelta * 0.45D) + sprintJumpAllowance
                : 0.0D;
        return horizontalDistance > maximumDistance * 1.10D + safetyMargin + jumpTransitionAllowance;
    }

    private double getMaximumHorizontalSpeed(Snapshot snapshot, Session session,
                                             double elapsedTicks, double pingTolerance) {
        double sprintMultiplier = snapshot.sprinting() ? 1.3D : 1.0D;
        double basePerTick = snapshot.movementSpeed() * 2.15D * sprintMultiplier * snapshot.walkSpeedScale();
        basePerTick *= snapshot.surfaceSpeedMultiplier();
        if (snapshot.specialGeometry()) basePerTick *= 1.14D;
        if (snapshot.lowCeiling()) basePerTick *= 1.25D;
        if (session.lastHorizontalSpeed > 0.0D) {
            if (snapshot.onGround()) {
                double friction = clamp(session.lastFriction, 0.35D, 0.995D);
                double retention = Math.pow(friction * 0.91D, elapsedTicks);
                double acceleration = snapshot.movementSpeed() * 0.216D
                        / Math.pow(friction, 3.0D) * sprintMultiplier * elapsedTicks;
                acceleration *= snapshot.surfaceSpeedMultiplier();
                double retainedMomentum = session.lastHorizontalSpeed * retention;
                basePerTick = Math.max(basePerTick, retainedMomentum + acceleration + pingTolerance * 0.2D);
            } else {
                double retainedMomentum = session.lastHorizontalSpeed * Math.pow(0.91D, elapsedTicks);
                double airAcceleration = snapshot.movementSpeed() * 0.45D * elapsedTicks;
                basePerTick = Math.max(basePerTick * 0.92D, retainedMomentum + airAcceleration);
            }
        }
        if (snapshot.jumpBoostAmplifier() >= 0) {
            basePerTick *= 1.0D + Math.min(0.12D, (snapshot.jumpBoostAmplifier() + 1) * 0.025D);
        }
        return basePerTick * elapsedTicks + pingTolerance;
    }

    private boolean checkFrictionMomentum(Session session, double velocityX, double velocityZ,
                                          double verticalDelta, double elapsedTicks,
                                          Snapshot snapshot, double pingTolerance) {
        if (Math.abs(verticalDelta) > 0.08D || !snapshot.onGround() || !session.lastGrounded
                || snapshot.specialGeometry()
                || session.lastSpecialGeometry || session.lastHorizontalSpeed < 0.08D) {
            return false;
        }
        double previousSpeed = session.lastHorizontalSpeed;
        double previousDirectionX = session.lastVelocityX / previousSpeed;
        double previousDirectionZ = session.lastVelocityZ / previousSpeed;
        double projectedVelocity = velocityX * previousDirectionX + velocityZ * previousDirectionZ;
        if (projectedVelocity <= 0.0D) return false;

        double friction = clamp(session.lastFriction, 0.35D, 0.995D);
        double frictionRetention = Math.pow(friction * 0.91D, elapsedTicks);
        double sprintMultiplier = snapshot.sprinting() ? 1.3D : 1.0D;
        double inputAcceleration = snapshot.movementSpeed() * 0.216D
                / Math.pow(friction, 3.0D) * sprintMultiplier * elapsedTicks;
        double tolerance = 0.04D + pingTolerance * 0.5D;
        double expectedMaximum = previousSpeed * frictionRetention + inputAcceleration + tolerance;
        return projectedVelocity > expectedMaximum * 1.10D + 0.015D;
    }

    private boolean checkAirConsistency(Session session, double velocityX, double velocityZ,
                                        double horizontalSpeed, double elapsedTicks,
                                        Snapshot snapshot, boolean packetOnGround, double pingTolerance) {
        if (snapshot.onGround()) {
            session.packetGroundTransitions = 0;
            session.airTicks = 0.0D;
            return false;
        }
        if (packetOnGround && session.packetGroundTransitions < 3) {
            session.packetGroundTransitions++;
            session.airTicks = 0.0D;
            return false;
        }
        session.packetGroundTransitions = 0;
        session.airTicks += elapsedTicks;
        double jumpGraceTicks = snapshot.jumpBoostAmplifier() < 0
                ? 3.0D : 3.5D + snapshot.jumpBoostAmplifier() * 1.5D;
        if (session.airTicks <= jumpGraceTicks) {
            return false;
        }
        double drag = Math.pow(0.91D, elapsedTicks);
        double expectedX = session.lastVelocityX * drag;
        double expectedZ = session.lastVelocityZ * drag;
        double acceleration = Math.hypot(velocityX - expectedX, velocityZ - expectedZ);
        double geometryAllowance = snapshot.specialGeometry() ? 1.35D : 1.0D;
        double maximumAirAcceleration = snapshot.movementSpeed() * 0.55D * elapsedTicks
                * geometryAllowance + pingTolerance * 0.75D;
        double expectedSpeed = session.lastHorizontalSpeed * drag + maximumAirAcceleration;
        boolean excessiveAcceleration = acceleration > maximumAirAcceleration + 0.04D;
        boolean excessiveSpeed = horizontalSpeed > expectedSpeed + 0.06D + pingTolerance * 0.5D;
        return excessiveAcceleration || excessiveSpeed;
    }

    private boolean checkPacketRate(Session session, int ping, long now) {
        double burstCapacity = PACKET_RATE_BASE_BURST
                + Math.min(PACKET_RATE_MAX_PING_BURST, Math.max(0, ping) / 30.0D);
        if (session.lastPacketRateUpdateNanos == Long.MIN_VALUE) {
            session.lastPacketRateUpdateNanos = now;
            session.packetTokens = burstCapacity - 1.0D;
            return false;
        }

        long elapsedNanos = Math.max(0L, now - session.lastPacketRateUpdateNanos);
        double elapsedSeconds = elapsedNanos / (double) TimeUnit.SECONDS.toNanos(1L);
        session.packetTokens = Math.min(burstCapacity,
                session.packetTokens + elapsedSeconds * PACKET_RATE_REFILL_PER_SECOND);
        session.lastPacketRateUpdateNanos = now;
        session.packetTokens -= 1.0D;

        if (session.packetTokens >= 0.0D) return false;
        session.packetTokens = 0.0D;
        return true;
    }

    private boolean canFlag(Session session, long now) {
        long last = session.lastViolationNanos;
        if (last != Long.MIN_VALUE && now - last < CHECK_COOLDOWN_NANOS) return false;
        session.lastViolationNanos = now;
        return true;
    }

    static double getElapsedTicks(long elapsedNanos) {
        double elapsedTicks = elapsedNanos / (double) TICK_NANOS;
        return clamp(Math.max(1.0D, elapsedTicks), 1.0D, 40.0D);
    }

    private void registerViolation(Session session, String check, long now) {
        if (!session.active || !isEnabled() || session.kickScheduled.get()) return;
        if (lagGuard.shouldSuppress(now)) {
            session.violationPoints = 0.0D;
            decayViolationLevel(session, now);
            return;
        }
        if (!canFlag(session, now)) return;
        int updated = session.violationLevel.updateAndGet(v -> Math.min(100, v + 1));
        session.lastCleanDecayNanos = now;
        detections.increment();

        Settings currentSettings = settings;
        if (updated >= currentSettings.alertViolationLevel()
                && (session.lastAlertedViolationLevel == 0
                || updated - session.lastAlertedViolationLevel >= ALERT_LEVEL_STEP)) {
            session.lastAlertedViolationLevel = updated;
            sendAlert(session, check, updated);
        }
        if (currentSettings.kickEnabled()
                && updated >= currentSettings.kickViolationLevel()
                && session.kickScheduled.compareAndSet(false, true)) {
            kick(session, check, updated);
        }
    }

    private void decayViolationLevel(Session session, long now) {
        if (session.violationLevel.get() <= 0) {
            session.lastCleanDecayNanos = now;
            return;
        }
        if (session.lastCleanDecayNanos == Long.MIN_VALUE) {
            session.lastCleanDecayNanos = now;
            return;
        }
        if (now - session.lastCleanDecayNanos >= CLEAN_DECAY_INTERVAL_NANOS) {
            int decayed = session.violationLevel.updateAndGet(v -> Math.max(0, v - 1));
            session.lastCleanDecayNanos = now;
            if (decayed < settings.alertViolationLevel()) {
                session.lastAlertedViolationLevel = 0;
            }
        }
    }

    private void sendAlert(Session session, String check, int violationLevel) {
        Component message = color(settings.alertMessage()
                .replace("{type}", check)
                .replace("{vl}", Integer.toString(violationLevel)))
                .replaceText(builder -> builder.matchLiteral("{player}").replacement(Component.text(session.name)));
        NlacNettyBridge.dispatchAlert(scheduler, logger, message, "Speed", session.name);
    }

    private void kick(Session session, String check, int violationLevel) {
        if (scheduler == null) {
            session.kickScheduled.set(false);
            return;
        }
        Component reason = color(settings.kickMessage()
                .replace("{type}", check)
                .replace("{vl}", Integer.toString(violationLevel)))
                .replaceText(builder -> builder.matchLiteral("{player}").replacement(Component.text(session.name)));
        SchedulerAdapter.TaskHandle task = scheduler.runEntity(session.player, () -> {
            if (!session.player.isOnline() || !session.active || sessions.get(session.id) != session
                    || session.player.hasPermission(BYPASS_PERMISSION)) {
                session.kickScheduled.set(false);
                return;
            }
            Snapshot currentSnapshot = session.snapshot;
            long now = System.nanoTime();
            boolean underGrace = isGraceActive(session.graceState.get(), now)
                    || (currentSnapshot != null && currentSnapshot.hasGrace()
                    && now - currentSnapshot.graceUntilNanos() < 0L);
            if (underGrace) {
                cancelPendingKickForGrace(session);
                return;
            }
            SchedulerAdapter.TaskHandle kickTask = scheduler.runEntityLater(session.player,
                    () -> performKick(session, reason), () -> session.kickScheduled.set(false), 1L);
            if (kickTask == null || kickTask.isCancelled()) {
                performKick(session, reason);
            }
        }, () -> session.kickScheduled.set(false));
        if (task == null || task.isCancelled()) {
            session.lastViolationNanos = System.nanoTime();
            session.kickScheduled.set(false);
            logger.warning("[NLAC] Speed kick could not be scheduled for " + session.name + ".");
        }
    }

    private boolean performKick(Session session, Component reason) {
        if (!session.active || !session.player.isOnline() || sessions.get(session.id) != session) {
            session.kickScheduled.set(false);
            return false;
        }
        try {
            session.player.kick(reason);
            kicks.increment();
            return true;
        } catch (RuntimeException failure) {
            session.kickScheduled.set(false);
            logger.log(Level.WARNING, "[NLAC] Speed kick failed for " + session.name, failure);
            return false;
        }
    }

    private void cancelPendingKickForGrace(Session session) {
        if (session.active) {
            session.lastViolationNanos = System.nanoTime();
        }
        session.kickScheduled.set(false);
    }

    private void setBaseline(Session session, Snapshot snapshot, double x, double y, double z,
                             boolean packetOnGround, long elapsedNanos, long now) {
        double velocityTicks = session.lastPacketAtNanos == Long.MIN_VALUE
                ? 0.0D
                : getElapsedTicks(Math.max(0L, now - session.lastPacketAtNanos));
        if (session.lastPacketAtNanos == Long.MIN_VALUE) {
            session.lastDeltaX = 0.0D;
            session.lastDeltaZ = 0.0D;
            session.lastVelocityX = 0.0D;
            session.lastVelocityZ = 0.0D;
            session.lastHorizontalSpeed = 0.0D;
        } else {
            double dx = x - session.lastX;
            double dz = z - session.lastZ;
            session.lastDeltaX = dx;
            session.lastDeltaZ = dz;
            session.lastVelocityX = dx / velocityTicks;
            session.lastVelocityZ = dz / velocityTicks;
            session.lastHorizontalSpeed = Math.hypot(session.lastVelocityX, session.lastVelocityZ);
        }
        session.lastX = x;
        session.lastY = y;
        session.lastZ = z;
        session.lastElapsedNanos = elapsedNanos;
        session.lastPacketAtNanos = now;
        boolean effectiveGrounded = snapshot.onGround() || (packetOnGround && session.packetGroundTransitions <= 3);
        session.lastGrounded = effectiveGrounded;
        session.lastSpecialGeometry = snapshot.specialGeometry();
        session.lastFriction = snapshot.friction();
        if (effectiveGrounded) session.airTicks = 0.0D;
    }

    private void resetPacketBaseline(Session session) {
        session.lastPacketAtNanos = Long.MIN_VALUE;
        session.lastElapsedNanos = 0L;
        session.lastDeltaX = 0.0D;
        session.lastDeltaZ = 0.0D;
        session.lastVelocityX = 0.0D;
        session.lastVelocityZ = 0.0D;
        session.lastHorizontalSpeed = 0.0D;
        session.lastGrounded = false;
        session.lastSpecialGeometry = false;
        session.lastFriction = 0.6D;
        session.airTicks = 0.0D;
        session.packetGroundTransitions = 0;
        session.violationPoints = 0.0D;
    }

    private Component color(String message) {
        return AdventureText.deserialize(message);
    }

    private static boolean isMovementPacket(Class<?> type) {
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            String name = current.getName();
            String simpleName = current.getSimpleName();
            if (name.equals("net.minecraft.network.protocol.game.ServerboundMovePlayerPacket")
                    || simpleName.equals("ServerboundMovePlayerPacket")
                    || simpleName.equals("PacketPlayInFlying")) {
                return true;
            }
        }
        return false;
    }

    private static MethodHandle unreflectMethod(Method method) throws IllegalAccessException {
        return NlacUtils.unreflectMethod(method);
    }

    private static Method findCoordinateMethod(Class<?> type, String... names) {
        for (String name : names) {
            Method method = findMethodWithReturnType(type, double.class, name, double.class);
            if (method != null) return method;
        }
        return null;
    }

    private static Method findMethodWithReturnType(Class<?> type, Class<?> returnType, String name, Class<?>... parameterTypes) {
        try {
            Method method = type.getMethod(name, parameterTypes);
            if (method.getReturnType() == returnType) return method;
        } catch (NoSuchMethodException ignored) {
        }
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            try {
                Method method = current.getDeclaredMethod(name, parameterTypes);
                if (method.getReturnType() == returnType
                        && (method.trySetAccessible() || java.lang.reflect.Modifier.isPublic(method.getModifiers()))) {
                    return method;
                }
            } catch (NoSuchMethodException | RuntimeException ignoredMethod) {
            }
        }
        return null;
    }

    private static MethodHandle resolveOnGroundHandle(Class<?> type) throws IllegalAccessException {
        Method method = findNamedMethodWithReturnType(type, boolean.class, "isOnGround", "onGround");
        if (method != null) {
            return unreflectMethod(method).asType(POSITION_FLAG_TYPE);
        }
        java.lang.reflect.Field field = findBooleanField(type, "onGround");
        return field == null ? null : MethodHandles.lookup().unreflectGetter(field).asType(POSITION_FLAG_TYPE);
    }

    private static java.lang.reflect.Field findBooleanField(Class<?> type, String... names) {
        for (String name : names) {
            for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
                try {
                    java.lang.reflect.Field field = current.getDeclaredField(name);
                    if (field.getType() == boolean.class
                            && !java.lang.reflect.Modifier.isStatic(field.getModifiers())
                            && field.trySetAccessible()) {
                        return field;
                    }
                } catch (NoSuchFieldException | RuntimeException ignored) {
                }
            }
        }
        return null;
    }

    private static Method findNamedMethodWithReturnType(Class<?> type, Class<?> returnType, String... names) {
        for (String name : names) {
            Method method = findMethodWithReturnType(type, returnType, name, new Class<?>[0]);
            if (method != null) return method;
        }
        return null;
    }

    private static double getFriction(Material mat) {
        if (mat == Material.BLUE_ICE) return 0.989D;
        if (mat == Material.ICE || mat == Material.PACKED_ICE || mat == Material.FROSTED_ICE) return 0.98D;
        if (mat == Material.SLIME_BLOCK) return 0.8D;
        if (mat == Material.HONEY_BLOCK) return 0.6D;
        return 0.6D;
    }

    private void markPistonGrace(Block pistonBlock) {
        if (!isEnabled() || pistonBlock == null || sessions.isEmpty()) return;
        UUID worldId = pistonBlock.getWorld().getUID();
        double px = pistonBlock.getX() + 0.5D;
        double py = pistonBlock.getY() + 0.5D;
        double pz = pistonBlock.getZ() + 0.5D;
        for (Session session : sessions.values()) {
            if (!session.active) continue;
            SnapshotPosition pos = session.lastSnapshotPosition;
            if (pos == null || !worldId.equals(pos.worldId())) continue;
            double dx = pos.x() - px;
            double dy = pos.y() - py;
            double dz = pos.z() - pz;
            if (dx * dx + dy * dy + dz * dz <= 36.0D) {
                markGrace(session.player, VELOCITY_GRACE_NANOS);
            }
        }
    }

    private static boolean isKnockbackDamageCause(EntityDamageEvent.DamageCause cause) {
        return cause == EntityDamageEvent.DamageCause.ENTITY_EXPLOSION
                || cause == EntityDamageEvent.DamageCause.BLOCK_EXPLOSION
                || cause == EntityDamageEvent.DamageCause.PROJECTILE
                || cause == EntityDamageEvent.DamageCause.ENTITY_ATTACK
                || cause == EntityDamageEvent.DamageCause.ENTITY_SWEEP_ATTACK
                || cause == EntityDamageEvent.DamageCause.THORNS
                || cause == EntityDamageEvent.DamageCause.SONIC_BOOM;
    }

    private static int getBootEnchantmentLevel(Player player, Enchantment enchantment) {
        if (enchantment == null) return 0;
        EntityEquipment equipment = player.getEquipment();
        if (equipment == null) return 0;
        ItemStack boots = equipment.getBoots();
        return boots == null || boots.getType().isAir() ? 0 : boots.getEnchantmentLevel(enchantment);
    }

    private static double getSurfaceSpeedMultiplier(Material mat, int soulSpeedLevel,
                                                    boolean soulSpeedInAttribute) {
        if (mat == Material.BLUE_ICE) return 1.15D;
        if (mat == Material.ICE || mat == Material.PACKED_ICE || mat == Material.FROSTED_ICE) return 1.10D;
        if (mat == Material.SLIME_BLOCK) return 1.08D;
        if (mat == Material.HONEY_BLOCK) return 0.85D;
        if (mat == Material.SOUL_SAND || mat == Material.SOUL_SOIL) {
            if (soulSpeedLevel <= 0 || soulSpeedInAttribute) return 1.0D;
            return 1.30D + Math.min(3, soulSpeedLevel) * 0.12D;
        }
        return 1.0D;
    }

    private static boolean isGroundSupport(Material material, BlockData data) {
        return material.isSolid() || isSpecialGeometry(material, data)
                || material == Material.SNOW || material == Material.SCAFFOLDING
                || material == Material.LILY_PAD || material == Material.MOSS_CARPET;
    }

    private static boolean isSpecialGeometry(Material material, BlockData data) {
        if (data instanceof org.bukkit.block.data.type.Slab
                || data instanceof org.bukkit.block.data.type.Stairs
                || data instanceof org.bukkit.block.data.type.Snow
                || data instanceof org.bukkit.block.data.type.TrapDoor) {
            return true;
        }
        return (org.bukkit.Tag.CARPETS != null && org.bukkit.Tag.CARPETS.isTagged(material))
                || (org.bukkit.Tag.SLABS != null && org.bukkit.Tag.SLABS.isTagged(material))
                || (org.bukkit.Tag.STAIRS != null && org.bukkit.Tag.STAIRS.isTagged(material))
                || (org.bukkit.Tag.TRAPDOORS != null && org.bukkit.Tag.TRAPDOORS.isTagged(material));
    }

    private static boolean isClimbingMaterial(Material mat) {
        return (org.bukkit.Tag.CLIMBABLE != null && org.bukkit.Tag.CLIMBABLE.isTagged(mat))
                || mat == Material.SCAFFOLDING;
    }

    private static boolean isSpecialMovementBlock(Material mat) {
        return mat == Material.COBWEB || mat == Material.POWDER_SNOW
                || mat == Material.BUBBLE_COLUMN || mat == Material.WATER
                || mat == Material.LAVA;
    }

    private static int getAmplifier(Player player, PotionEffectType type) {
        PotionEffect effect = player.getPotionEffect(type);
        return effect == null ? -1 : effect.getAmplifier();
    }

    private static int floor(double value) {
        return NlacUtils.floor(value);
    }

    private static double clamp(double value, double minimum, double maximum) {
        return NlacUtils.clamp(value, minimum, maximum);
    }

    private static int clampInt(int value, int minimum, int maximum) {
        return NlacUtils.clampInt(value, minimum, maximum);
    }

    static final class Session {
        private final UUID id;
        private final Player player;
        private final String name;
        private final AtomicBoolean kickScheduled = new AtomicBoolean();
        private final AtomicLong resetGeneration = new AtomicLong();
        private final AtomicInteger violationLevel = new AtomicInteger();
        private volatile boolean active = true;
        private volatile Snapshot snapshot;
        private final AtomicReference<NlacUtils.GraceState> graceState = new AtomicReference<>(NlacUtils.GraceState.NONE);
        private final AtomicLong lastSnapshotRefreshRequestNanos = new AtomicLong(Long.MIN_VALUE);
        private volatile long appliedResetGeneration;
        private volatile int lastInspectionMode;
        private volatile long lastPacketAtNanos = Long.MIN_VALUE;
        private volatile long lastElapsedNanos;
        private volatile long lastCleanDecayNanos = Long.MIN_VALUE;
        private volatile long lastViolationNanos = Long.MIN_VALUE;
        private volatile long lastPacketRateUpdateNanos = Long.MIN_VALUE;
        private volatile double packetTokens = PACKET_RATE_BASE_BURST;
        private volatile SnapshotPosition lastSnapshotPosition;
        private volatile double lastX;
        private volatile double lastY;
        private volatile double lastZ;
        private volatile double lastDeltaX;
        private volatile double lastDeltaZ;
        private volatile double lastVelocityX;
        private volatile double lastVelocityZ;
        private volatile double lastHorizontalSpeed;
        private volatile double lastFriction = 0.6D;
        private volatile double airTicks;
        private volatile int packetGroundTransitions;
        private volatile double violationPoints;
        private volatile int lastAlertedViolationLevel;
        private volatile boolean lastGrounded;
        private volatile boolean lastSpecialGeometry;
        private volatile long lastMoveEventNanos = Long.MIN_VALUE;
        private final Object graceBudgetLock = new Object();
        private long graceBudgetWindowStartNanos = Long.MIN_VALUE;
        private long graceBudgetUsedNanos;
        private volatile UUID lastBlockWorld;
        private volatile int lastBlockX;
        private volatile int lastBlockY;
        private volatile int lastBlockZ;

        private Session(Player player) {
            this.id = player.getUniqueId();
            this.player = player;
            this.name = player.getName();
        }
    }

    private record Snapshot(boolean active, UUID worldId, int ping, boolean onGround,
                            boolean exempt, boolean riptiding, boolean specialGeometry, boolean lowCeiling,
                            double friction, double surfaceSpeedMultiplier, double movementSpeed,
                            boolean sprinting, double walkSpeedScale, int jumpBoostAmplifier,
                            long capturedAtNanos, long graceUntilNanos, boolean hasGrace) {
        private static Snapshot inactive(long now, long graceUntil, boolean hasGrace) {
            return new Snapshot(false, null, 0, false, true, false, false, false,
                    0.6D, 1.0D, 0.1D, false, 1.0D, -1, now, graceUntil, hasGrace);
        }
    }

    private record SnapshotPosition(UUID worldId, double x, double y, double z, long atNanos) {
    }

    private record MovementProfile(double speed, boolean soulSpeedModifier) {
    }

    private record PacketAccessors(MethodHandle hasPosition, MethodHandle isOnGround, MethodHandle x,
                                   MethodHandle y, MethodHandle z, boolean supported) {
        private static final PacketAccessors UNSUPPORTED = new PacketAccessors(null, null, null, null, null, false);
    }

    private record Settings(boolean enabled, boolean kickEnabled, int alertViolationLevel,
                            int kickViolationLevel, String alertMessage, String kickMessage) {
        private static Settings disabled() {
            return new Settings(false, false, 5, 12, "", "");
        }

        private static Settings load(FileConfiguration config, boolean pluginEnabled) {
            String root = "anticheat.speed.";
            boolean checkEnabled = pluginEnabled && config.getBoolean(root + "enabled", true);
            boolean kickEnabled = config.getBoolean(root + "kick.enabled", false);
            int alertViolationLevel = clampInt(config.getInt(root + "alert-vl", 5), 1, 100);
            int kickViolationLevel = clampInt(config.getInt(root + "kick.vl", 12),
                    Math.min(100, alertViolationLevel + 1), 100);
            String alertMessage = text(config.getString(root + "messages.alert"),
                    "&8[&cNLAC&8] &e{player} &7failed Speed check &8(&c{type}&8) &7| &eVL: {vl}");
            String kickMessage = text(config.getString(root + "messages.kick"),
                    "&c[NLAC] Speed detected.");
            return new Settings(checkEnabled, kickEnabled, alertViolationLevel, kickViolationLevel,
                    alertMessage, kickMessage);
        }

        private static String text(String value, String fallback) {
            return value == null || value.isBlank() ? fallback : value;
        }
    }
}