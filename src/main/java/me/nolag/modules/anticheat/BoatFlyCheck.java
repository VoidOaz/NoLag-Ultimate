package me.nolag.modules.anticheat;

import me.nolag.NoLag;
import me.nolag.platform.SchedulerAdapter;
import org.bukkit.Bukkit;
import me.nolag.text.AdventureText;
import net.kyori.adventure.text.Component;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Boat;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.vehicle.VehicleEnterEvent;
import org.bukkit.event.vehicle.VehicleExitEvent;
import org.bukkit.event.vehicle.VehicleMoveEvent;
import org.bukkit.Location;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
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
import java.util.logging.Logger;

public final class BoatFlyCheck implements Listener {
    private static final String BYPASS_PERMISSION = "nolag.anticheat.bypass";
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1L);
    private static final long AIRTIME_LIMIT_NANOS = SECOND;
    private static final long TELEPORT_GRACE_NANOS = TimeUnit.SECONDS.toNanos(2L);
    private static final long IMPULSE_GRACE_NANOS = TimeUnit.SECONDS.toNanos(2L);
    private static final long SNAPSHOT_MAX_AGE_NANOS = TimeUnit.MILLISECONDS.toNanos(750L);
    private static final long VL_DECAY_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(15L);
    private static final long MIN_VERTICAL_WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(45L);
    private static final int HOVER_PACKET_THRESHOLD = 5;
    private static final int GRAVITY_SAMPLE_THRESHOLD = 4;
    private static final double TICK_NANOS = 50_000_000.0D;
    private static final double MAX_BOAT_SPEED_PER_SECOND = 90.0D;
    private static final double MIN_VERTICAL_MOVEMENT = 1.0E-7D;
    private static final double PISTON_GRACE_RADIUS_SQUARED = 36.0D;
    private static final double EXPLOSION_GRACE_RADIUS_SQUARED = 100.0D;
    private static final double[] ENV_OFFSETS = new double[]{0.0D, -0.70D, 0.70D};
    private static final MethodType DOUBLE_ACCESSOR_TYPE = MethodType.methodType(double.class, Object.class);
    private static final MethodType OBJECT_ACCESSOR_TYPE = MethodType.methodType(Object.class, Object.class);

    private static final ClassValue<PacketAccessors> PACKET_ACCESSORS = new ClassValue<>() {
        @Override
        protected PacketAccessors computeValue(Class<?> type) {
            if (!isVehicleMovePacket(type)) return PacketAccessors.UNSUPPORTED;
            try {
                MethodHandle x = findDoubleAccessor(type, new String[]{"getX", "x", "a"}, new String[]{"x", "b"});
                MethodHandle y = findDoubleAccessor(type, new String[]{"getY", "y", "e"}, new String[]{"y", "c"});
                MethodHandle z = findDoubleAccessor(type, new String[]{"getZ", "z", "f"}, new String[]{"z", "d"});
                if (x != null && y != null && z != null) {
                    return new PacketAccessors(x, y, z, null, null, null, null, true);
                }
                MethodHandle position = findObjectAccessor(type,
                        new String[]{"position", "getPosition", "b"}, new String[]{"position", "b"});
                if (position == null) return PacketAccessors.UNSUPPORTED;
                Class<?> vectorType = position.type().returnType();
                MethodHandle vectorX = findDoubleAccessor(vectorType,
                        new String[]{"x", "getX", "a"}, new String[]{"x", "d"});
                MethodHandle vectorY = findDoubleAccessor(vectorType,
                        new String[]{"y", "getY", "b"}, new String[]{"y", "e"});
                MethodHandle vectorZ = findDoubleAccessor(vectorType,
                        new String[]{"z", "getZ", "c"}, new String[]{"z", "f"});
                if (vectorX == null || vectorY == null || vectorZ == null) return PacketAccessors.UNSUPPORTED;
                return new PacketAccessors(null, null, null, position, vectorX, vectorY, vectorZ, true);
            } catch (IllegalAccessException | RuntimeException | LinkageError exception) {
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

    public BoatFlyCheck(NoLag plugin) {
        this(plugin, new NlacNettyBridge(plugin), new NlacLagGuard());
    }

    BoatFlyCheck(NoLag plugin, NlacNettyBridge nettyBridge, NlacLagGuard lagGuard) {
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
        snapshotRefreshTask = scheduler.runGlobalTimer(this::refreshActiveSnapshots, 8L, 8L);
    }

    public synchronized void stop() {
        enabled = false;
        SchedulerAdapter.TaskHandle refreshTask = snapshotRefreshTask;
        snapshotRefreshTask = null;
        if (refreshTask != null) refreshTask.cancel();
        for (Session session : sessions.values()) retire(session);
        sessions.clear();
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
        markTeleportGrace(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        markTeleportGrace(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onVehicleMove(VehicleMoveEvent event) {
        if (!(event.getVehicle() instanceof Boat boat)) return;
        java.util.List<Entity> passengers = boat.getPassengers();
        if (passengers.isEmpty() || !(passengers.get(0) instanceof Player player)) return;
        long now = System.nanoTime();
        Location from = event.getFrom();
        Location to = event.getTo();
        Session session = sessions.get(player.getUniqueId());
        if (session != null && session.active) {
            updateSnapshot(session);
            if (nettyBridge.isBukkitFallbackActive(player.getUniqueId())) {
                inspectBukkitMove(session, from, to, now);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerMove(PlayerMoveEvent event) {
        if (!event.hasChangedPosition() || !(event.getPlayer().getVehicle() instanceof Boat)) return;
        Session session = sessions.get(event.getPlayer().getUniqueId());
        if (session != null && session.active) {
            updateSnapshot(session);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onVehicleEnter(VehicleEnterEvent event) {
        if (event.getVehicle() instanceof Boat && event.getEntered() instanceof Player player) {
            Session session = sessions.get(player.getUniqueId());
            if (session != null && session.active) {
                session.inBoat = true;
                updateSnapshot(session);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityMount(org.bukkit.event.entity.EntityMountEvent event) {
        if (event.getMount() instanceof Boat && event.getEntity() instanceof Player player) {
            Session session = sessions.get(player.getUniqueId());
            if (session != null && session.active) {
                session.inBoat = true;
                updateSnapshot(session);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onVehicleExit(VehicleExitEvent event) {
        if (event.getExited() instanceof Player player) {
            Session session = sessions.get(player.getUniqueId());
            if (session != null && session.active) {
                session.inBoat = false;
                long now = System.nanoTime();
                NlacUtils.GraceState grace = session.graceState.get();
                boolean hasGrace = isGraceActive(grace, now);
                long graceUntil = hasGrace ? grace.untilNanos() : Long.MIN_VALUE;
                session.snapshot = Snapshot.inactive(now, graceUntil, hasGrace);
                resetMovementState(session);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        if (!isEnabled()) return;
        markImpulseGraceNearBlocks(event.getBlock(), event.getBlocks(), PISTON_GRACE_RADIUS_SQUARED);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        if (!isEnabled()) return;
        markImpulseGraceNearBlocks(event.getBlock(), event.getBlocks(), PISTON_GRACE_RADIUS_SQUARED);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityDamage(EntityDamageEvent event) {
        if (!isEnabled() || !isKnockbackDamageCause(event.getCause())) return;
        Entity entity = event.getEntity();
        if (entity instanceof Player player) {
            markImpulseGrace(player, IMPULSE_GRACE_NANOS, true);
        } else if (entity instanceof Boat boat) {
            for (Entity passenger : boat.getPassengers()) {
                if (passenger instanceof Player player) {
                    markImpulseGrace(player, IMPULSE_GRACE_NANOS, true);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        if (!isEnabled()) return;
        markImpulseGraceNearLocation(event.getLocation(), EXPLOSION_GRACE_RADIUS_SQUARED);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        if (!isEnabled()) return;
        Block block = event.getBlock();
        if (block != null) {
            markImpulseGraceNearLocation(block.getLocation(), EXPLOSION_GRACE_RADIUS_SQUARED);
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

    private void markTeleportGrace(Player player) {
        markImpulseGrace(player, TELEPORT_GRACE_NANOS, true);
    }

    private void markImpulseGrace(Player player, long durationNanos, boolean resetState) {
        if (player == null) return;
        Session session = sessions.get(player.getUniqueId());
        if (session == null || !session.active) return;
        extendGrace(session.graceState, System.nanoTime(), durationNanos);
        if (resetState) {
            resetMovementState(session);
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

    private void markImpulseGraceNearBlocks(Block origin, java.util.List<Block> movedBlocks, double maxDistSq) {
        if (origin == null || sessions.isEmpty()) return;
        markImpulseGraceNearLocation(origin.getLocation(), maxDistSq);
        if (movedBlocks != null) {
            for (Block moved : movedBlocks) {
                if (moved != null) {
                    markImpulseGraceNearLocation(moved.getLocation(), maxDistSq);
                }
            }
        }
    }

    private void markImpulseGraceNearLocation(Location location, double maxDistSq) {
        if (location == null || location.getWorld() == null || sessions.isEmpty()) return;
        UUID worldId = location.getWorld().getUID();
        double ox = location.getX() + 0.5D;
        double oy = location.getY() + 0.5D;
        double oz = location.getZ() + 0.5D;
        for (Session session : sessions.values()) {
            if (!session.active) continue;
            Snapshot snapshot = session.snapshot;
            if (snapshot == null || !snapshot.active() || !worldId.equals(snapshot.worldId())) continue;
            double dx = snapshot.x() - ox;
            double dy = snapshot.y() - oy;
            double dz = snapshot.z() - oz;
            if (dx * dx + dy * dy + dz * dz <= maxDistSq) {
                markImpulseGrace(session.player, IMPULSE_GRACE_NANOS, true);
            }
        }
    }

    private static boolean isKnockbackDamageCause(EntityDamageEvent.DamageCause cause) {
        return cause == EntityDamageEvent.DamageCause.ENTITY_EXPLOSION
                || cause == EntityDamageEvent.DamageCause.BLOCK_EXPLOSION
                || cause == EntityDamageEvent.DamageCause.ENTITY_ATTACK
                || cause == EntityDamageEvent.DamageCause.ENTITY_SWEEP_ATTACK
                || cause == EntityDamageEvent.DamageCause.PROJECTILE
                || cause == EntityDamageEvent.DamageCause.THORNS
                || cause == EntityDamageEvent.DamageCause.SONIC_BOOM;
    }

    private void refreshActiveSnapshots() {
        if (!isEnabled()) return;
        long now = System.nanoTime();
        long refreshIntervalNanos = SNAPSHOT_MAX_AGE_NANOS / 2L;
        boolean folia = scheduler.isFolia();
        for (Session session : sessions.values()) {
            if (!current(session)) continue;
            Snapshot snapshot = session.snapshot;
            boolean likelyInBoat = session.inBoat || (snapshot != null && snapshot.active());
            if (folia) {
                if (!likelyInBoat) continue;
            } else {
                if (!(session.player.getVehicle() instanceof Boat)) {
                    session.inBoat = false;
                    continue;
                }
                session.inBoat = true;
            }
            if (snapshot != null && snapshot.active()
                    && now - snapshot.capturedAtNanos() < refreshIntervalNanos) {
                continue;
            }
            if (folia) {
                scheduler.runEntity(session.player, () -> {
                    if (!current(session)) return;
                    Snapshot currentSnapshot = session.snapshot;
                    if ((currentSnapshot != null && currentSnapshot.active())
                            || (session.player.getVehicle() instanceof Boat boat
                            && isControllingDriver(session.player, boat))) {
                        updateSnapshot(session);
                    } else {
                        session.inBoat = false;
                    }
                });
            } else if ((snapshot != null && snapshot.active())
                    || (session.player.getVehicle() instanceof Boat boat
                    && isControllingDriver(session.player, boat))) {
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

    private static boolean isControllingDriver(Player player, Boat boat) {
        if (player == null || boat == null) return false;
        java.util.List<Entity> passengers = boat.getPassengers();
        return !passengers.isEmpty() && passengers.get(0) == player;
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
        nettyBridge.registerBoatFly(player, this, session);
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
        clearExpiredGrace(session.graceState, now);

        if (player.hasPermission(BYPASS_PERMISSION)
                || player.getGameMode() == GameMode.CREATIVE
                || player.getGameMode() == GameMode.SPECTATOR) {
            Snapshot previous = session.snapshot;
            NlacUtils.GraceState currentGrace = session.graceState.get();
            boolean hasGrace = isGraceActive(currentGrace, now);
            long graceUntil = hasGrace ? currentGrace.untilNanos() : Long.MIN_VALUE;
            session.snapshot = Snapshot.inactive(now, graceUntil, hasGrace);
            if (previous == null || previous.active()) resetMovementState(session);
            return;
        }

        Entity ridden = player.getVehicle();
        if (!(ridden instanceof Boat boat) || !isControllingDriver(player, boat)) {
            session.inBoat = false;
            Snapshot previous = session.snapshot;
            NlacUtils.GraceState currentGrace = session.graceState.get();
            boolean hasGrace = isGraceActive(currentGrace, now);
            long graceUntil = hasGrace ? currentGrace.untilNanos() : Long.MIN_VALUE;
            session.snapshot = Snapshot.inactive(now, graceUntil, hasGrace);
            if (previous == null || previous.active()) resetMovementState(session);
            return;
        }
        session.inBoat = true;

        Location location = boat.getLocation();
        World world = boat.getWorld();
        double x = location.getX();
        double y = location.getY();
        double z = location.getZ();
        Environment environment = inspectEnvironment(world, boat, x, y, z);
        now = System.nanoTime();
        clearExpiredGrace(session.graceState, now);
        NlacUtils.GraceState currentGrace = session.graceState.get();
        int ping = Math.max(0, player.getPing());
        Snapshot previous = session.snapshot;

        if (previous != null && previous.active() && previous.boatId() != null
                && previous.boatId().equals(boat.getUniqueId())
                && previous.worldId() != null && previous.worldId().equals(world.getUID())) {
            double serverDistance = distance(previous.x(), previous.y(), previous.z(), x, y, z);
            if (serverDistance > 6.0D) {
                currentGrace = extendGrace(session.graceState, now, TELEPORT_GRACE_NANOS);
            }
        }

        if (environment.slimeBounce()) {
            currentGrace = extendGrace(session.graceState, now, IMPULSE_GRACE_NANOS);
        }

        boolean graceActive = isGraceActive(currentGrace, now);
        boolean hasGrace = graceActive;
        long graceUntil = graceActive ? currentGrace.untilNanos() : Long.MIN_VALUE;
        if (previous != null && previous.hasTeleportGrace() && now - previous.teleportGraceUntilNanos() < 0L
                && (!hasGrace || previous.teleportGraceUntilNanos() - graceUntil > 0L)) {
            hasGrace = true;
            graceUntil = previous.teleportGraceUntilNanos();
        }

        Snapshot next = new Snapshot(true, boat.getUniqueId(), world.getUID(), x, y, z, ping,
                environment.waterOrBubble(), environment.solidOrLiquid(), environment.known(),
                now, graceUntil, hasGrace);
        session.snapshot = next;

        if (previous == null || !previous.active() || !boat.getUniqueId().equals(previous.boatId())
                || !world.getUID().equals(previous.worldId())) {
            resetMovementState(session);
        }
    }

    private Environment inspectEnvironment(World world, Boat boat, double x, double y, double z) {
        int centerX = floor(x);
        int minHeight = world.getMinHeight();
        int maxHeight = world.getMaxHeight() - 1;
        int centerY = Math.max(minHeight, Math.min(maxHeight, floor(y)));
        int standardMinimumY = Math.max(minHeight, Math.min(centerY, floor(y - 0.62D)));
        int tallMinimumY = Math.max(minHeight, Math.min(standardMinimumY, floor(y - 1.05D)));
        int centerZ = floor(z);
        if (!world.isChunkLoaded(centerX >> 4, centerZ >> 4)) {
            return new Environment(false, false, false, false);
        }

        boolean waterOrBubble = false;
        boolean solidOrLiquid = false;
        boolean slimeBounce = false;
        boolean known = false;

        int bx0 = centerX;
        int bx1 = floor(x + ENV_OFFSETS[1]);
        int bx2 = floor(x + ENV_OFFSETS[2]);
        int bz0 = centerZ;
        int bz1 = floor(z + ENV_OFFSETS[1]);
        int bz2 = floor(z + ENV_OFFSETS[2]);

        for (int xi = 0; xi < 3; xi++) {
            int blockX = xi == 0 ? bx0 : (xi == 1 ? bx1 : bx2);
            if ((xi == 1 && bx1 == bx0) || (xi == 2 && (bx2 == bx0 || bx2 == bx1))) {
                continue;
            }
            for (int zi = 0; zi < 3; zi++) {
                int blockZ = zi == 0 ? bz0 : (zi == 1 ? bz1 : bz2);
                if ((zi == 1 && bz1 == bz0) || (zi == 2 && (bz2 == bz0 || bz2 == bz1))) {
                    continue;
                }
                if (!world.isChunkLoaded(blockX >> 4, blockZ >> 4)) continue;
                for (int blockY = centerY; blockY >= tallMinimumY; blockY--) {
                    known = true;
                    Block block = world.getBlockAt(blockX, blockY, blockZ);
                    Material material = block.getType();
                    if (blockY < standardMinimumY) {
                        if (isTallBoatSupportMaterial(material)) {
                            solidOrLiquid = true;
                            if (waterOrBubble) {
                                return new Environment(true, true, slimeBounce, true);
                            }
                        }
                        continue;
                    }
                    boolean water = isWaterMaterial(material);
                    boolean solid = isBoatSupportMaterial(material);
                    boolean liquid = water || block.isLiquid();
                    if (material == Material.SLIME_BLOCK) {
                        slimeBounce = true;
                    }
                    if (!water && (!waterOrBubble || (!solid && !liquid))) {
                        boolean waterlogged = block.getBlockData() instanceof Waterlogged data && data.isWaterlogged();
                        water = waterlogged;
                        liquid |= waterlogged;
                    }
                    waterOrBubble |= water;
                    solidOrLiquid |= solid || liquid;
                    if (waterOrBubble && solidOrLiquid) return new Environment(true, true, slimeBounce, true);
                }
            }
        }

        if (!solidOrLiquid && known && boat != null) {
            try {
                for (Entity nearby : boat.getNearbyEntities(0.95D, 0.85D, 0.95D)) {
                    if (nearby != boat && (nearby instanceof Boat || nearby.getType().name().equals("SHULKER"))) {
                        solidOrLiquid = true;
                        break;
                    }
                }
            } catch (RuntimeException ignored) {
            }
        }

        return new Environment(waterOrBubble, solidOrLiquid, slimeBounce, known);
    }

    private static int clampInt(int value, int minimum, int maximum) {
        return NlacUtils.clampInt(value, minimum, maximum);
    }

    private static boolean isWaterMaterial(Material material) {
        return material == Material.WATER
                || material == Material.BUBBLE_COLUMN
                || material == Material.KELP
                || material == Material.KELP_PLANT
                || material == Material.SEAGRASS
                || material == Material.TALL_SEAGRASS
                || material == Material.SEA_PICKLE;
    }

    private static boolean isTallBoatSupportMaterial(Material material) {
        String name = material.name();
        return name.endsWith("_FENCE") || name.endsWith("_WALL") || name.endsWith("_FENCE_GATE");
    }

    private static boolean isBoatSupportMaterial(Material material) {
        if (material.isSolid()
                || material == Material.LILY_PAD
                || material == Material.SNOW
                || material == Material.SCAFFOLDING) {
            return true;
        }
        return (org.bukkit.Tag.CARPETS != null && org.bukkit.Tag.CARPETS.isTagged(material))
                || material.name().endsWith("_CARPET");
    }

    private boolean current(Session session) {
        return session != null && session.active && isEnabled() && sessions.get(session.id) == session;
    }

    private void retire(Session session) {
        session.active = false;
        session.inBoat = false;
        nettyBridge.unregisterBoatFly(session.id, session);
        session.graceState.set(NlacUtils.GraceState.NONE);
        session.snapshot = Snapshot.inactive(System.nanoTime(), Long.MIN_VALUE, false);
    }

    void handleChannelClosed(UUID playerId, Session session) {
        if (sessions.remove(playerId, session)) {
            session.active = false;
            session.inBoat = false;
            session.graceState.set(NlacUtils.GraceState.NONE);
            session.snapshot = Snapshot.inactive(System.nanoTime(), Long.MIN_VALUE, false);
        }
    }

    void onInboundVehicleMovePacket(Session session, Object message, long now) {
        if (!session.active || !isEnabled()) return;
        PacketAccessors accessors = PACKET_ACCESSORS.get(message.getClass());
        if (accessors.supported()) {
            inspectPacket(session, message, accessors, now);
        }
    }

    private void resetMovementState(Session session) {
        session.resetGeneration.incrementAndGet();
    }

    private void applyNettyReset(Session session) {
        session.lastPacketAtNanos = Long.MIN_VALUE;
        session.lastBukkitMoveNanos = Long.MIN_VALUE;
        session.lastInspectionMode = 0;
        session.lastX = 0.0D;
        session.lastY = 0.0D;
        session.lastZ = 0.0D;
        session.pendingElapsedNanos = 0L;
        session.pendingDeltaY = 0.0D;
        session.lastVerticalVelocity = 0.0D;
        session.hasVerticalVelocity = false;
        session.airtimeStartNanos = Long.MIN_VALUE;
        session.lastAirTimeViolationNanos = Long.MIN_VALUE;
        session.hoverPackets = 0;
        session.lastHoverViolationNanos = Long.MIN_VALUE;
        session.lowGravitySamples = 0;
        session.lastGravityViolationNanos = Long.MIN_VALUE;
        session.upwardSamples = 0;
        session.lastUpwardViolationNanos = Long.MIN_VALUE;
        session.packetTimes.clear();
        session.lastPacketRateViolationNanos = Long.MIN_VALUE;
    }

    private void inspectPacket(Session session, Object packet, PacketAccessors accessors, long now) {
        long generation = session.resetGeneration.get();
        if (session.appliedResetGeneration != generation || (session.lastInspectionMode != 0 && session.lastInspectionMode != 1)) {
            applyNettyReset(session);
            session.appliedResetGeneration = generation;
        }
        session.lastInspectionMode = 1;

        if (clearExpiredGrace(session.graceState, now)) {
            session.lastPacketAtNanos = Long.MIN_VALUE;
            resetFlightSamples(session);
        }
        Snapshot snapshot = session.snapshot;
        boolean underGrace = isGraceActive(session.graceState.get(), now)
                || (snapshot != null && snapshot.hasTeleportGrace() && now - snapshot.teleportGraceUntilNanos() < 0L);
        if (snapshot == null || !snapshot.active() || !snapshot.environmentKnown()
                || now - snapshot.capturedAtNanos() > SNAPSHOT_MAX_AGE_NANOS
                || underGrace) {
            if (snapshot != null && snapshot.active() && now - snapshot.capturedAtNanos() > SNAPSHOT_MAX_AGE_NANOS) {
                requestSnapshotRefresh(session, now);
            }
            return;
        }

        if (!accessors.supported()) {
            return;
        }

        double x;
        double y;
        double z;
        try {
            if (accessors.position() == null) {
                x = (double) accessors.x().invokeExact(packet);
                y = (double) accessors.y().invokeExact(packet);
                z = (double) accessors.z().invokeExact(packet);
            } else {
                Object position = accessors.position().invokeExact(packet);
                if (position == null) return;
                x = (double) accessors.vectorX().invokeExact(position);
                y = (double) accessors.vectorY().invokeExact(position);
                z = (double) accessors.vectorZ().invokeExact(position);
            }
        } catch (Throwable throwable) {
            return;
        }

        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || Math.abs(x) > 3.0E7D || Math.abs(y) > 3.0E7D || Math.abs(z) > 3.0E7D) return;

        if (session.lastPacketAtNanos == Long.MIN_VALUE) {
            setPreviousPosition(session, x, y, z, now);
            return;
        }

        long elapsedNanos = Math.max(1L, now - session.lastPacketAtNanos);
        double deltaX = x - session.lastX;
        double deltaY = y - session.lastY;
        double deltaZ = z - session.lastZ;
        double distance = Math.sqrt(deltaX * deltaX + deltaY * deltaY + deltaZ * deltaZ);
        double pingAllowance = Math.min(4.0D, snapshot.ping() * 0.02D);
        double maximumDistance = MAX_BOAT_SPEED_PER_SECOND * Math.max(0.05D, elapsedNanos / (double) SECOND)
                + 1.0D + pingAllowance;

        if (distance > maximumDistance) {
            registerViolation(session, "VehicleDesync", now);
            setPreviousPosition(session, x, y, z, now);
            resetFlightSamples(session);
            return;
        }

        checkPacketRate(session, snapshot.ping(), now);
        setPreviousPosition(session, x, y, z, now);

        boolean unsupported = !snapshot.solidOrLiquid() && !snapshot.waterOrBubble();
        if (!unsupported) {
            resetFlightSamples(session);
            session.pendingElapsedNanos = 0L;
            session.pendingDeltaY = 0.0D;
            session.lastVerticalVelocity = 0.0D;
            session.hasVerticalVelocity = false;
            return;
        }

        session.pendingElapsedNanos += elapsedNanos;
        session.pendingDeltaY += deltaY;
        if (session.pendingElapsedNanos < MIN_VERTICAL_WINDOW_NANOS) {
            return;
        }

        double windowTicks = Math.max(0.90D, Math.min(4.0D, session.pendingElapsedNanos / TICK_NANOS));
        double windowDeltaY = session.pendingDeltaY;
        session.pendingElapsedNanos = 0L;
        session.pendingDeltaY = 0.0D;

        evaluateUnsupportedVertical(session, snapshot.ping(), windowDeltaY, windowTicks, now);
    }

    private void inspectBukkitMove(Session session, Location from, Location to, long now) {
        if (!current(session) || from == null || to == null) return;
        long generation = session.resetGeneration.get();
        if (session.appliedResetGeneration != generation || (session.lastInspectionMode != 0 && session.lastInspectionMode != 2)) {
            applyNettyReset(session);
            session.appliedResetGeneration = generation;
        }
        session.lastInspectionMode = 2;

        if (clearExpiredGrace(session.graceState, now)) {
            session.lastBukkitMoveNanos = Long.MIN_VALUE;
            resetFlightSamples(session);
        }
        Snapshot snapshot = session.snapshot;
        boolean underGrace = isGraceActive(session.graceState.get(), now)
                || (snapshot != null && snapshot.hasTeleportGrace() && now - snapshot.teleportGraceUntilNanos() < 0L);
        if (snapshot == null || !snapshot.active() || !snapshot.environmentKnown()
                || now - snapshot.capturedAtNanos() > SNAPSHOT_MAX_AGE_NANOS || underGrace) {
            if (snapshot != null && snapshot.active()
                    && now - snapshot.capturedAtNanos() > SNAPSHOT_MAX_AGE_NANOS) {
                requestSnapshotRefresh(session, now);
            }
            return;
        }
        if (from.getWorld() != to.getWorld()) return;

        long elapsedNanos = session.lastBukkitMoveNanos == Long.MIN_VALUE
                ? (long) TICK_NANOS
                : Math.max((long) TICK_NANOS, Math.min(TimeUnit.MILLISECONDS.toNanos(500L), now - session.lastBukkitMoveNanos));
        session.lastBukkitMoveNanos = now;
        double elapsedSeconds = elapsedNanos / (double) SECOND;
        double elapsedTicks = Math.max(1.0D, Math.min(4.0D, elapsedNanos / TICK_NANOS));

        double deltaY = to.getY() - from.getY();
        double distance = from.distance(to);
        double pingAllowance = Math.min(4.0D, snapshot.ping() * 0.02D);
        double maximumDistance = MAX_BOAT_SPEED_PER_SECOND * elapsedSeconds + 1.0D + pingAllowance;
        if (distance > maximumDistance) {
            registerViolation(session, "VehicleDesync", now);
            resetFlightSamples(session);
            return;
        }

        boolean unsupported = !snapshot.solidOrLiquid() && !snapshot.waterOrBubble();
        if (!unsupported) {
            resetFlightSamples(session);
            return;
        }
        evaluateUnsupportedVertical(session, snapshot.ping(), deltaY, elapsedTicks, now);
    }

    private void evaluateUnsupportedVertical(Session session, int ping, double deltaY, double ticks, long now) {
        double verticalVelocity = deltaY / ticks;
        double verticalAcceleration = session.hasVerticalVelocity
                ? (verticalVelocity - session.lastVerticalVelocity) / ticks : 0.0D;

        boolean airTimeFailed = checkAirTime(session, ping, verticalVelocity, now);
        boolean hoverFailed = checkHover(session, deltaY, now);
        boolean gravityFailed = checkGravity(session, verticalVelocity, verticalAcceleration, now);
        boolean upwardFailed = checkUpwardMotion(session, verticalVelocity, verticalAcceleration, now);
        String flightCheck = upwardFailed ? "UpwardAcceleration"
                : (hoverFailed ? "Hover" : (airTimeFailed ? "AirTime" : (gravityFailed ? "Gravity" : null)));
        if (flightCheck != null) {
            registerViolation(session, flightCheck, now);
        }
        session.lastVerticalVelocity = verticalVelocity;
        session.hasVerticalVelocity = true;
    }

    private boolean checkAirTime(Session session, int ping, double verticalVelocity, long now) {
        if (verticalVelocity <= -0.50D) {
            session.airtimeStartNanos = now;
            return false;
        }
        if (session.airtimeStartNanos == Long.MIN_VALUE) session.airtimeStartNanos = now;
        long allowance = TimeUnit.MILLISECONDS.toNanos(Math.min(150L, ping / 2L));
        if (verticalVelocity > -0.12D
                && now - session.airtimeStartNanos > AIRTIME_LIMIT_NANOS + allowance
                && (session.lastAirTimeViolationNanos == Long.MIN_VALUE
                || now - session.lastAirTimeViolationNanos >= SECOND)) {
            session.lastAirTimeViolationNanos = now;
            return true;
        }
        return false;
    }

    private boolean checkHover(Session session, double deltaY, long now) {
        if (Math.abs(deltaY) <= MIN_VERTICAL_MOVEMENT) {
            session.hoverPackets++;
        } else {
            session.hoverPackets = 0;
            session.lastHoverViolationNanos = Long.MIN_VALUE;
        }
        if (session.hoverPackets >= HOVER_PACKET_THRESHOLD
                && (session.lastHoverViolationNanos == Long.MIN_VALUE
                || now - session.lastHoverViolationNanos >= SECOND)) {
            session.lastHoverViolationNanos = now;
            return true;
        }
        return false;
    }

    private boolean checkGravity(Session session, double verticalVelocity, double verticalAcceleration, long now) {
        if (verticalVelocity < -0.02D && verticalVelocity > -0.65D) {
            if (session.hasVerticalVelocity && verticalAcceleration > -0.012D) {
                session.lowGravitySamples++;
            } else {
                session.lowGravitySamples = 0;
                session.lastGravityViolationNanos = Long.MIN_VALUE;
            }
        } else {
            session.lowGravitySamples = 0;
            session.lastGravityViolationNanos = Long.MIN_VALUE;
        }

        if (session.lowGravitySamples >= GRAVITY_SAMPLE_THRESHOLD
                && (session.lastGravityViolationNanos == Long.MIN_VALUE
                || now - session.lastGravityViolationNanos >= SECOND)) {
            session.lastGravityViolationNanos = now;
            return true;
        }
        return false;
    }

    private boolean checkUpwardMotion(Session session, double verticalVelocity, double verticalAcceleration, long now) {
        if (verticalVelocity > 0.04D && verticalAcceleration > 0.015D) {
            session.upwardSamples++;
        } else {
            session.upwardSamples = 0;
            session.lastUpwardViolationNanos = Long.MIN_VALUE;
        }

        if (session.upwardSamples >= 2
                && (session.lastUpwardViolationNanos == Long.MIN_VALUE
                || now - session.lastUpwardViolationNanos >= SECOND)) {
            session.lastUpwardViolationNanos = now;
            return true;
        }
        return false;
    }

    private void checkPacketRate(Session session, int ping, long now) {
        ArrayDeque<Long> packetTimes = session.packetTimes;
        long cutoff = now - SECOND;
        while (!packetTimes.isEmpty() && packetTimes.peekFirst() - cutoff < 0L) packetTimes.removeFirst();
        int limit = 35 + Math.min(15, ping / 25);
        if (packetTimes.size() <= limit) packetTimes.addLast(now);

        if (packetTimes.size() > limit
                && (session.lastPacketRateViolationNanos == Long.MIN_VALUE
                || now - session.lastPacketRateViolationNanos >= SECOND)) {
            session.lastPacketRateViolationNanos = now;
            registerViolation(session, "VehiclePacketRate", now);
        }
    }

    private void resetFlightSamples(Session session) {
        session.airtimeStartNanos = Long.MIN_VALUE;
        session.lastAirTimeViolationNanos = Long.MIN_VALUE;
        session.hoverPackets = 0;
        session.lastHoverViolationNanos = Long.MIN_VALUE;
        session.lowGravitySamples = 0;
        session.lastGravityViolationNanos = Long.MIN_VALUE;
        session.upwardSamples = 0;
        session.lastUpwardViolationNanos = Long.MIN_VALUE;
        session.lastVerticalVelocity = 0.0D;
        session.hasVerticalVelocity = false;
    }

    private void setPreviousPosition(Session session, double x, double y, double z, long now) {
        session.lastX = x;
        session.lastY = y;
        session.lastZ = z;
        session.lastPacketAtNanos = now;
    }

    private void registerViolation(Session session, String check, long now) {
        if (!session.active || !isEnabled() || session.kickScheduled.get()) return;
        if (lagGuard.shouldSuppress(now)) {
            resetFlightSamples(session);
            return;
        }
        int updated;
        int previous;
        synchronized (session.violationLock) {
            if (!session.active || !isEnabled() || session.kickScheduled.get()) return;
            if (session.lastViolationAtNanos != Long.MIN_VALUE
                    && now - session.lastViolationAtNanos >= VL_DECAY_INTERVAL_NANOS) {
                long decayIntervals = (now - session.lastViolationAtNanos) / VL_DECAY_INTERVAL_NANOS;
                session.violationLevel.updateAndGet(v -> Math.max(0, v - (int) Math.min(10L, decayIntervals)));
            }
            updated = session.violationLevel.updateAndGet(v -> Math.min(100, v + 1));
            previous = Math.max(0, updated - 1);
            session.lastViolationAtNanos = now;
        }
        detections.increment();

        Settings currentSettings = settings;
        if (previous < currentSettings.alertViolationLevel()
                && updated >= currentSettings.alertViolationLevel()) {
            sendAlert(session, check, updated);
        }

        if (currentSettings.kickEnabled()
                && updated >= currentSettings.kickViolationLevel()
                && session.kickScheduled.compareAndSet(false, true)) {
            kick(session, check, updated);
        }
    }

    private void sendAlert(Session session, String check, int violationLevel) {
        Component message = color(settings.alertMessage()
                .replace("{type}", check)
                .replace("{vl}", Integer.toString(violationLevel)))
                .replaceText(builder -> builder.matchLiteral("{player}").replacement(Component.text(session.name)));
        NlacNettyBridge.dispatchAlert(scheduler, logger, message, "BoatFly", session.name);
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
            boolean kicked = false;
            try {
                kicks.increment();
                session.player.kick(reason);
                kicked = true;
            } finally {
                if (!kicked) {
                    session.kickScheduled.set(false);
                }
            }
        }, () -> session.kickScheduled.set(false));
        if (task == null || task.isCancelled()) {
            session.kickScheduled.set(false);
            logger.warning("[NLAC] BoatFly kick could not be scheduled for " + session.name + ".");
        }
    }

    private Component color(String message) {
        return AdventureText.deserialize(message);
    }

    private static boolean isVehicleMovePacket(Class<?> type) {
        Class<?> current = type;
        while (current != null && current != Object.class) {
            String name = current.getSimpleName();
            if (name.equals("ServerboundMoveVehiclePacket") || name.equals("PacketPlayInVehicleMove")) return true;
            current = current.getSuperclass();
        }
        return false;
    }

    private static MethodHandle unreflectMethod(Method method) throws IllegalAccessException {
        return NlacUtils.unreflectMethod(method);
    }

    private static MethodHandle findObjectAccessor(Class<?> type, String[] methodNames, String[] fieldNames)
            throws IllegalAccessException {
        for (String name : methodNames) {
            try {
                Method method = type.getMethod(name);
                if (method.getReturnType().isPrimitive()) continue;
                return unreflectMethod(method).asType(OBJECT_ACCESSOR_TYPE);
            } catch (NoSuchMethodException ignored) {
            }
            for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
                try {
                    Method method = current.getDeclaredMethod(name);
                    if (method.getReturnType().isPrimitive()) continue;
                    if (method.trySetAccessible() || java.lang.reflect.Modifier.isPublic(method.getModifiers())) {
                        return unreflectMethod(method).asType(OBJECT_ACCESSOR_TYPE);
                    }
                } catch (NoSuchMethodException | RuntimeException | LinkageError ignored) {
                }
            }
        }
        for (String name : fieldNames) {
            Class<?> current = type;
            while (current != null && current != Object.class) {
                try {
                    Field field = current.getDeclaredField(name);
                    if (field.getType().isPrimitive()) {
                        current = current.getSuperclass();
                        continue;
                    }
                    if (field.trySetAccessible()) {
                        return MethodHandles.lookup().unreflectGetter(field).asType(OBJECT_ACCESSOR_TYPE);
                    }
                } catch (NoSuchFieldException | RuntimeException | LinkageError ignored) {
                }
                current = current.getSuperclass();
            }
        }
        return null;
    }

    private static MethodHandle findDoubleAccessor(Class<?> type, String[] methodNames, String[] fieldNames)
            throws IllegalAccessException {
        for (String name : methodNames) {
            try {
                Method method = type.getMethod(name);
                if (method.getReturnType() != double.class && method.getReturnType() != Double.class) continue;
                return unreflectMethod(method).asType(DOUBLE_ACCESSOR_TYPE);
            } catch (NoSuchMethodException ignored) {
            }
            for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
                try {
                    Method method = current.getDeclaredMethod(name);
                    if (method.getReturnType() != double.class && method.getReturnType() != Double.class) continue;
                    if (method.trySetAccessible() || java.lang.reflect.Modifier.isPublic(method.getModifiers())) {
                        return unreflectMethod(method).asType(DOUBLE_ACCESSOR_TYPE);
                    }
                } catch (NoSuchMethodException | RuntimeException | LinkageError ignored) {
                }
            }
        }
        for (String name : fieldNames) {
            Class<?> current = type;
            while (current != null && current != Object.class) {
                try {
                    Field field = current.getDeclaredField(name);
                    if (field.getType() != double.class && field.getType() != Double.class) {
                        current = current.getSuperclass();
                        continue;
                    }
                    if (field.trySetAccessible()) {
                        return MethodHandles.lookup().unreflectGetter(field).asType(DOUBLE_ACCESSOR_TYPE);
                    }
                } catch (NoSuchFieldException | RuntimeException | LinkageError ignored) {
                }
                current = current.getSuperclass();
            }
        }
        return null;
    }

    private static int floor(double value) {
        return NlacUtils.floor(value);
    }

    private static double distance(double x1, double y1, double z1, double x2, double y2, double z2) {
        double x = x2 - x1;
        double y = y2 - y1;
        double z = z2 - z1;
        return Math.sqrt(x * x + y * y + z * z);
    }

    static final class Session {
        private final UUID id;
        private final Player player;
        private final String name;
        private final Object violationLock = new Object();
        private final AtomicBoolean kickScheduled = new AtomicBoolean();
        private final AtomicLong resetGeneration = new AtomicLong();
        private final AtomicLong lastSnapshotRefreshRequestNanos = new AtomicLong(Long.MIN_VALUE);
        private final AtomicInteger violationLevel = new AtomicInteger();
        private final ArrayDeque<Long> packetTimes = new ArrayDeque<>();
        private final AtomicReference<NlacUtils.GraceState> graceState = new AtomicReference<>(NlacUtils.GraceState.NONE);
        private volatile boolean active = true;
        private volatile boolean inBoat;
        private volatile Snapshot snapshot;
        private volatile long appliedResetGeneration;
        private volatile int lastInspectionMode;
        private volatile long lastViolationAtNanos = Long.MIN_VALUE;
        private volatile long lastPacketAtNanos = Long.MIN_VALUE;
        private volatile long lastBukkitMoveNanos = Long.MIN_VALUE;
        private volatile long lastPacketRateViolationNanos = Long.MIN_VALUE;
        private volatile long airtimeStartNanos = Long.MIN_VALUE;
        private volatile long lastAirTimeViolationNanos = Long.MIN_VALUE;
        private volatile long lastHoverViolationNanos = Long.MIN_VALUE;
        private volatile long lastGravityViolationNanos = Long.MIN_VALUE;
        private volatile long lastUpwardViolationNanos = Long.MIN_VALUE;
        private volatile double lastX;
        private volatile double lastY;
        private volatile double lastZ;
        private volatile long pendingElapsedNanos;
        private volatile double pendingDeltaY;
        private volatile double lastVerticalVelocity;
        private volatile boolean hasVerticalVelocity;
        private volatile int hoverPackets;
        private volatile int lowGravitySamples;
        private volatile int upwardSamples;

        private Session(Player player) {
            this.id = player.getUniqueId();
            this.player = player;
            this.name = player.getName();
        }
    }

    private record Snapshot(boolean active, UUID boatId, UUID worldId, double x, double y, double z,
                            int ping, boolean waterOrBubble, boolean solidOrLiquid, boolean environmentKnown,
                            long capturedAtNanos, long teleportGraceUntilNanos, boolean hasTeleportGrace) {
        private static Snapshot inactive(long now, long graceUntil, boolean hasGrace) {
            return new Snapshot(false, null, null, 0.0D, 0.0D, 0.0D, 0, false, false, false, now, graceUntil, hasGrace);
        }
    }

    private record Environment(boolean waterOrBubble, boolean solidOrLiquid, boolean slimeBounce, boolean known) {
    }

    private record PacketAccessors(MethodHandle x, MethodHandle y, MethodHandle z, MethodHandle position,
                                   MethodHandle vectorX, MethodHandle vectorY, MethodHandle vectorZ,
                                   boolean supported) {
        private static final PacketAccessors UNSUPPORTED =
                new PacketAccessors(null, null, null, null, null, null, null, false);
    }

    private record Settings(boolean enabled, boolean kickEnabled, int alertViolationLevel,
                            int kickViolationLevel, String alertMessage, String kickMessage) {
        private static Settings disabled() {
            return new Settings(false, false, 5, 10, "", "");
        }

        private static Settings load(FileConfiguration config, boolean pluginEnabled) {
            String root = "anticheat.boat-fly.";
            boolean checkEnabled = pluginEnabled && config.getBoolean(root + "enabled", true);
            boolean kickEnabled = config.getBoolean(root + "kick.enabled", false);
            int alertViolationLevel = clampInt(config.getInt(root + "alert-vl", 5), 1, 100);
            int kickViolationLevel = clampInt(config.getInt(root + "kick.vl", 10), 2, 100);
            String alertMessage = config.getString(root + "messages.alert",
                    "&8[&cNLAC&8] &e{player} &7failed BoatFly check &8(&c{type}&8) &7| &eVL: {vl}");
            String kickMessage = config.getString(root + "messages.kick",
                    "&c[NLAC] BoatFly detected.");
            return new Settings(checkEnabled, kickEnabled, alertViolationLevel, kickViolationLevel,
                    alertMessage, kickMessage);
        }
    }
}