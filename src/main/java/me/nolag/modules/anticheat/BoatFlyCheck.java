package me.nolag.modules.anticheat;

import me.nolag.NoLag;
import me.nolag.platform.SchedulerAdapter;
import me.nolag.text.AdventureText;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Boat;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityMountEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.vehicle.VehicleEnterEvent;
import org.bukkit.event.vehicle.VehicleExitEvent;
import org.bukkit.event.vehicle.VehicleMoveEvent;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.logging.Logger;

public final class BoatFlyCheck implements Listener {
    private static final int MAX_CHANNEL_RECOVERIES = 5;
    private static final String BYPASS_PERMISSION = "nolag.anticheat.bypass";
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1L);
    private static final long ENV_CACHE_NANOS = TimeUnit.MILLISECONDS.toNanos(200L);
    private static final long SNAPSHOT_EVENT_MIN_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(80L);
    private static final long AIRTIME_LIMIT_NANOS = SECOND;
    private static final long TELEPORT_GRACE_NANOS = TimeUnit.SECONDS.toNanos(2L);
    private static final long IMPULSE_GRACE_NANOS = TimeUnit.SECONDS.toNanos(2L);
    private static final long SNAPSHOT_MAX_AGE_NANOS = TimeUnit.MILLISECONDS.toNanos(750L);
    private static final long VL_DECAY_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(15L);
    private static final long MIN_VERTICAL_WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(45L);
    private static final int HOVER_PACKET_THRESHOLD = 5;
    private static final int GRAVITY_SAMPLE_THRESHOLD = 4;
    private static final int PACKET_RING_CAPACITY = 64;
    private static final double TICK_NANOS = 50_000_000.0D;
    private static final double MAX_BOAT_SPEED_PER_SECOND = 90.0D;
    private static final double MIN_VERTICAL_MOVEMENT = 1.0E-7D;
    private static final double PISTON_GRACE_RADIUS_SQUARED = 36.0D;
    private static final double EXPLOSION_GRACE_RADIUS_SQUARED = 100.0D;
    private static final double[] ENV_OFFSETS = new double[]{0.0D, -0.70D, 0.70D};
    private static final MethodType DOUBLE_ACCESSOR_TYPE = MethodType.methodType(double.class, Object.class);
    private static final MethodType OBJECT_ACCESSOR_TYPE = MethodType.methodType(Object.class, Object.class);

    private static final long ENTITY_SUPPORT_SCAN_NANOS = TimeUnit.MILLISECONDS.toNanos(100L);
    private static final long PLAYER_MOVE_DEDUP_NANOS = TimeUnit.MILLISECONDS.toNanos(25L);
    private static final Set<Material> WATER_MATERIALS = EnumSet.of(
            Material.WATER,
            Material.BUBBLE_COLUMN,
            Material.KELP,
            Material.KELP_PLANT,
            Material.SEAGRASS,
            Material.TALL_SEAGRASS,
            Material.SEA_PICKLE
    );
    private static final Set<Material> TALL_SUPPORT_MATERIALS = buildTallSupportMaterials();
    private static final Set<Material> CARPET_MATERIALS = buildCarpetMaterials();
    private static final Object WATERLOGGABLE_INIT_LOCK = new Object();
    private static volatile EnumSet<Material> waterloggableMaterials;

    private static Set<Material> buildTallSupportMaterials() {
        EnumSet<Material> materials = EnumSet.noneOf(Material.class);
        if (Bukkit.getServer() != null) {
            materials.addAll(Tag.FENCES.getValues());
            materials.addAll(Tag.WALLS.getValues());
            materials.addAll(Tag.FENCE_GATES.getValues());
        }
        for (Material material : Material.values()) {
            String name = material.name();
            if (name.endsWith("_FENCE") || name.endsWith("_WALL") || name.endsWith("_FENCE_GATE")) {
                materials.add(material);
            }
        }
        return materials;
    }

    private static Set<Material> buildCarpetMaterials() {
        EnumSet<Material> materials = EnumSet.noneOf(Material.class);
        if (Bukkit.getServer() != null) {
            materials.addAll(Tag.CARPETS.getValues());
        }
        for (Material material : Material.values()) {
            if (material.name().endsWith("_CARPET")) {
                materials.add(material);
            }
        }
        return materials;
    }

    private static boolean isPotentiallyWaterlogged(Material material) {
        if (material.isAir() || Bukkit.getServer() == null) {
            return false;
        }
        EnumSet<Material> set = waterloggableMaterials;
        if (set == null) {
            synchronized (WATERLOGGABLE_INIT_LOCK) {
                set = waterloggableMaterials;
                if (set == null) {
                    EnumSet<Material> computed = EnumSet.noneOf(Material.class);
                    for (Material candidate : Material.values()) {
                        if (candidate.isLegacy() || candidate.isAir() || !candidate.isBlock()) continue;
                        try {
                            if (candidate.createBlockData() instanceof Waterlogged) {
                                computed.add(candidate);
                            }
                        } catch (RuntimeException | LinkageError ignored) {
                        }
                    }
                    waterloggableMaterials = computed;
                    set = computed;
                }
            }
        }
        return set.contains(material);
    }

    private static final ClassValue<PacketAccessors> PACKET_ACCESSORS = new ClassValue<>() {
        @Override
        protected PacketAccessors computeValue(Class<?> type) {
            if (!isVehicleMovePacket(type)) return PacketAccessors.UNSUPPORTED;
            try {
                MethodHandle x = findDoubleAccessor(type, new String[]{"getX", "x"}, new String[]{"x"});
                MethodHandle y = findDoubleAccessor(type, new String[]{"getY", "y"}, new String[]{"y"});
                MethodHandle z = findDoubleAccessor(type, new String[]{"getZ", "z"}, new String[]{"z"});
                if (x != null && y != null && z != null) {
                    return new PacketAccessors(x, y, z, null, null, null, null, true);
                }
                ObjectAccessor position = findObjectAccessor(type,
                        new String[]{"position", "getPosition"}, new String[]{"position"});
                if (position != null) {
                    Class<?> vectorType = position.valueType();
                    MethodHandle vectorX = findDoubleAccessor(vectorType, new String[]{"x", "getX"}, new String[]{"x"});
                    MethodHandle vectorY = findDoubleAccessor(vectorType, new String[]{"y", "getY"}, new String[]{"y"});
                    MethodHandle vectorZ = findDoubleAccessor(vectorType, new String[]{"z", "getZ"}, new String[]{"z"});
                    if (vectorX == null || vectorY == null || vectorZ == null) {
                        vectorX = findDoubleAccessor(vectorType, new String[]{"a"}, new String[]{"d"});
                        vectorY = findDoubleAccessor(vectorType, new String[]{"b"}, new String[]{"e"});
                        vectorZ = findDoubleAccessor(vectorType, new String[]{"c"}, new String[]{"f"});
                    }
                    if (vectorX != null && vectorY != null && vectorZ != null) {
                        return new PacketAccessors(null, null, null, position.handle(),
                                vectorX, vectorY, vectorZ, true);
                    }
                }
                if (isLegacyObfuscatedVehiclePacket(type)) {
                    MethodHandle obfX = findDoubleAccessor(type, new String[]{"a"}, new String[]{"b"});
                    MethodHandle obfY = findDoubleAccessor(type, new String[]{"e"}, new String[]{"c"});
                    MethodHandle obfZ = findDoubleAccessor(type, new String[]{"f"}, new String[]{"d"});
                    if (obfX != null && obfY != null && obfZ != null) {
                        return new PacketAccessors(obfX, obfY, obfZ, null, null, null, null, true);
                    }
                    ObjectAccessor obfPosition = findObjectAccessor(type, new String[]{"b"}, new String[]{"b"});
                    if (obfPosition != null) {
                        Class<?> vectorType = obfPosition.valueType();
                        MethodHandle vectorX = findDoubleAccessor(vectorType,
                                new String[]{"x", "getX", "a"}, new String[]{"x", "d"});
                        MethodHandle vectorY = findDoubleAccessor(vectorType,
                                new String[]{"y", "getY", "b"}, new String[]{"y", "e"});
                        MethodHandle vectorZ = findDoubleAccessor(vectorType,
                                new String[]{"z", "getZ", "c"}, new String[]{"z", "f"});
                        if (vectorX != null && vectorY != null && vectorZ != null) {
                            return new PacketAccessors(null, null, null, obfPosition.handle(),
                                    vectorX, vectorY, vectorZ, true);
                        }
                    }
                }
                return PacketAccessors.UNSUPPORTED;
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
        snapshotRefreshTask = scheduler.runGlobalTimer(this::refreshActiveSnapshots, 7L, 7L);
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
        long count = 0L;
        for (Session session : sessions.values()) {
            if (session.active && nettyBridge.isInstalled(session.id)) {
                count++;
            }
        }
        return count;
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
        List<Entity> passengers = boat.getPassengers();
        if (passengers.isEmpty() || !(passengers.get(0) instanceof Player player)) return;
        long now = System.nanoTime();
        Location from = event.getFrom();
        Location to = event.getTo();
        Session session = sessions.get(player.getUniqueId());
        if (session != null && session.active) {
            session.lastVehicleMoveEventNanos = now;
            if (shouldRefreshSnapshotOnEvent(session, to, now)) {
                updateSnapshot(session);
            }
            if (nettyBridge.isBukkitFallbackActive(player.getUniqueId())) {
                inspectBukkitMove(session, from, to, now);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerMove(PlayerMoveEvent event) {
        if (!event.hasChangedPosition() || !(event.getPlayer().getVehicle() instanceof Boat boat)) return;
        Session session = sessions.get(event.getPlayer().getUniqueId());
        if (session == null || !session.active) return;
        long now = System.nanoTime();
        long lastVehicleMove = session.lastVehicleMoveEventNanos;
        if (lastVehicleMove != Long.MIN_VALUE && now - lastVehicleMove < PLAYER_MOVE_DEDUP_NANOS) {
            return;
        }
        if (shouldRefreshSnapshotOnEvent(session, boat.getLocation(), now)) {
            updateSnapshot(session);
        }
    }

    private static boolean shouldRefreshSnapshotOnEvent(Session session, Location location, long now) {
        Snapshot snap = session.snapshot;
        if (snap == null || !snap.active() || !snap.environmentKnown()) {
            return true;
        }
        if (now - snap.capturedAtNanos() >= SNAPSHOT_EVENT_MIN_INTERVAL_NANOS) {
            return true;
        }
        World world = location.getWorld();
        if (world == null || !world.getUID().equals(snap.worldId())) {
            return true;
        }
        return NlacUtils.floor(location.getX()) != NlacUtils.floor(snap.x())
                || NlacUtils.floor(location.getY()) != NlacUtils.floor(snap.y())
                || NlacUtils.floor(location.getZ()) != NlacUtils.floor(snap.z());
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
    public void onEntityMount(EntityMountEvent event) {
        if (event.getMount() instanceof Boat && event.getEntity() instanceof Player player) {
            Session session = sessions.get(player.getUniqueId());
            if (session != null && session.active) {
                session.inBoat = true;
                updateSnapshot(session);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onVehicleExit(VehicleExitEvent event) {
        if (event.getExited() instanceof Player player) {
            Session session = sessions.get(player.getUniqueId());
            if (session != null && session.active) {
                session.inBoat = false;
                long now = System.nanoTime();
                long graceUntil = NlacUtils.activeGraceUntil(session.graceUntilNanos.get(), now);
                session.snapshot = Snapshot.inactive(now, graceUntil);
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
        markImpulseGraceNearLocation(event.getBlock().getLocation(), EXPLOSION_GRACE_RADIUS_SQUARED);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onKick(PlayerKickEvent event) {
        if (!event.isCancelled()) return;
        Session session = sessions.get(event.getPlayer().getUniqueId());
        if (session != null) {
            session.lastKickCancelled = true;
            session.kickScheduled.set(false);
        }
    }

    private void markTeleportGrace(Player player) {
        markImpulseGrace(player, TELEPORT_GRACE_NANOS, true);
    }

    private void markImpulseGrace(Player player, long durationNanos, boolean resetState) {
        Session session = sessions.get(player.getUniqueId());
        if (session == null || !session.active) return;
        NlacUtils.extendGrace(session.graceUntilNanos, System.nanoTime(), durationNanos);
        if (resetState) {
            resetMovementState(session);
        }
    }

    private void markImpulseGraceNearBlocks(Block origin, List<Block> movedBlocks, double maxDistSq) {
        if (sessions.isEmpty()) return;
        UUID worldId = origin.getWorld().getUID();
        double ox = origin.getX() + 0.5D;
        double oy = origin.getY() + 0.5D;
        double oz = origin.getZ() + 0.5D;
        for (Session session : sessions.values()) {
            if (!session.active) continue;
            Snapshot snapshot = session.snapshot;
            if (snapshot == null || !snapshot.active() || !worldId.equals(snapshot.worldId())) continue;
            if (withinDistanceSq(snapshot, ox, oy, oz, maxDistSq)) {
                markImpulseGrace(session.player, IMPULSE_GRACE_NANOS, true);
                continue;
            }
            for (int i = 0, size = movedBlocks.size(); i < size; i++) {
                Block moved = movedBlocks.get(i);
                if (withinDistanceSq(snapshot, moved.getX() + 0.5D, moved.getY() + 0.5D, moved.getZ() + 0.5D, maxDistSq)) {
                    markImpulseGrace(session.player, IMPULSE_GRACE_NANOS, true);
                    break;
                }
            }
        }
    }

    private void markImpulseGraceNearLocation(Location location, double maxDistSq) {
        if (sessions.isEmpty() || location.getWorld() == null) return;
        UUID worldId = location.getWorld().getUID();
        double ox = location.getX() + 0.5D;
        double oy = location.getY() + 0.5D;
        double oz = location.getZ() + 0.5D;
        for (Session session : sessions.values()) {
            if (!session.active) continue;
            Snapshot snapshot = session.snapshot;
            if (snapshot == null || !snapshot.active() || !worldId.equals(snapshot.worldId())) continue;
            if (withinDistanceSq(snapshot, ox, oy, oz, maxDistSq)) {
                markImpulseGrace(session.player, IMPULSE_GRACE_NANOS, true);
            }
        }
    }

    private static boolean withinDistanceSq(Snapshot snapshot, double x, double y, double z, double maxDistSq) {
        double dx = snapshot.x() - x;
        double dy = snapshot.y() - y;
        double dz = snapshot.z() - z;
        return dx * dx + dy * dy + dz * dz <= maxDistSq;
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
        boolean folia = scheduler != null && scheduler.isFolia();
        for (Session session : sessions.values()) {
            if (!current(session)) continue;
            decayViolationLevel(session, now);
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
                    if (session.player.getVehicle() instanceof Boat boat
                            && isControllingDriver(session.player, boat)) {
                        updateSnapshot(session);
                    } else {
                        session.inBoat = false;
                        session.envCacheValid = false;
                        long currentNow = System.nanoTime();
                        long graceUntil = NlacUtils.activeGraceUntil(session.graceUntilNanos.get(), currentNow);
                        Snapshot currentSnapshot = session.snapshot;
                        session.snapshot = Snapshot.inactive(currentNow, graceUntil);
                        if (currentSnapshot != null && currentSnapshot.active()) {
                            resetMovementState(session);
                        }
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
        List<Entity> passengers = boat.getPassengers();
        return !passengers.isEmpty() && passengers.get(0) == player;
    }

    private void track(Player player) {
        if (!isEnabled() || !player.isOnline()) return;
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
        NlacUtils.clearExpiredGrace(session.graceUntilNanos, now);

        if (player.hasPermission(BYPASS_PERMISSION)
                || player.getGameMode() == GameMode.CREATIVE
                || player.getGameMode() == GameMode.SPECTATOR) {
            Snapshot previous = session.snapshot;
            long graceUntil = NlacUtils.activeGraceUntil(session.graceUntilNanos.get(), now);
            session.envCacheValid = false;
            session.snapshot = Snapshot.inactive(now, graceUntil);
            if (previous == null || previous.active()) resetMovementState(session);
            return;
        }

        Entity ridden = player.getVehicle();
        if (!(ridden instanceof Boat boat) || !isControllingDriver(player, boat)) {
            session.inBoat = false;
            Snapshot previous = session.snapshot;
            long graceUntil = NlacUtils.activeGraceUntil(session.graceUntilNanos.get(), now);
            session.envCacheValid = false;
            session.snapshot = Snapshot.inactive(now, graceUntil);
            if (previous == null || previous.active()) resetMovementState(session);
            return;
        }
        session.inBoat = true;

        Location location = boat.getLocation();
        World world = location.getWorld();
        if (world == null) return;
        double x = location.getX();
        double y = location.getY();
        double z = location.getZ();
        Environment environment = inspectEnvironment(world, session, boat, x, y, z, now);
        now = System.nanoTime();
        NlacUtils.clearExpiredGrace(session.graceUntilNanos, now);
        long currentGrace = session.graceUntilNanos.get();
        int ping = Math.max(0, player.getPing());
        Snapshot previous = session.snapshot;

        if (previous != null && previous.active()
                && previous.boatId().equals(boat.getUniqueId())
                && previous.worldId().equals(world.getUID())) {
            double serverDistance = distance(previous.x(), previous.y(), previous.z(), x, y, z);
            if (serverDistance > 6.0D) {
                currentGrace = NlacUtils.extendGrace(session.graceUntilNanos, now, TELEPORT_GRACE_NANOS);
            }
        }

        if (environment.slimeBounce()) {
            currentGrace = NlacUtils.extendGrace(session.graceUntilNanos, now, IMPULSE_GRACE_NANOS);
        }

        long graceUntil = NlacUtils.activeGraceUntil(
                currentGrace, previous != null ? previous.teleportGraceUntilNanos() : Long.MIN_VALUE, now);

        Snapshot next = new Snapshot(true, boat.getUniqueId(), world.getUID(), x, y, z, ping,
                environment.waterOrBubble(), environment.solidOrLiquid(), environment.known(),
                now, graceUntil);
        session.snapshot = next;

        if (previous == null || !previous.active() || !boat.getUniqueId().equals(previous.boatId())
                || !world.getUID().equals(previous.worldId())) {
            resetMovementState(session);
        }
    }

    private Environment inspectEnvironment(World world, Session session, Boat boat,
                                           double x, double y, double z, long now) {
        UUID worldId = world.getUID();
        int centerX = NlacUtils.floor(x);
        int minHeight = world.getMinHeight();
        int maxHeight = world.getMaxHeight() - 1;
        int centerY = Math.max(minHeight, Math.min(maxHeight, NlacUtils.floor(y)));
        int standardMinimumY = Math.max(minHeight, Math.min(centerY, NlacUtils.floor(y - 0.62D)));
        int tallMinimumY = Math.max(minHeight, Math.min(standardMinimumY, NlacUtils.floor(y - 1.05D)));
        int centerZ = NlacUtils.floor(z);
        if (!world.isChunkLoaded(centerX >> 4, centerZ >> 4)) {
            session.envCacheValid = false;
            return new Environment(false, false, false, false);
        }

        int bx0 = centerX;
        int bx1 = NlacUtils.floor(x + ENV_OFFSETS[1]);
        int bx2 = NlacUtils.floor(x + ENV_OFFSETS[2]);
        int bz0 = centerZ;
        int bz1 = NlacUtils.floor(z + ENV_OFFSETS[1]);
        int bz2 = NlacUtils.floor(z + ENV_OFFSETS[2]);

        Environment cached = session.cachedEnvironment;
        if (session.envCacheValid && cached != null && cached.known()
                && now - session.envCacheNanos < ENV_CACHE_NANOS
                && worldId.equals(session.envCacheWorld)
                && session.envCacheBx0 == bx0 && session.envCacheBx1 == bx1 && session.envCacheBx2 == bx2
                && session.envCacheCenterY == centerY && session.envCacheStandardMinY == standardMinimumY
                && session.envCacheTallMinY == tallMinimumY
                && session.envCacheBz0 == bz0 && session.envCacheBz1 == bz1 && session.envCacheBz2 == bz2) {
            return cached;
        }

        boolean waterOrBubble = false;
        boolean solidOrLiquid = false;
        boolean slimeBounce = false;
        boolean known = false;

        outer:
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
                int chunkX = blockX >> 4;
                int chunkZ = blockZ >> 4;
                if (scheduler != null && scheduler.isFolia()
                        && !NlacUtils.isOwnedByCurrentRegion(world, chunkX, chunkZ)) {
                    known = false;
                    break outer;
                }
                if (!world.isChunkLoaded(chunkX, chunkZ)) continue;
                for (int blockY = centerY; blockY >= tallMinimumY; blockY--) {
                    known = true;
                    Material material = world.getType(blockX, blockY, blockZ);
                    if (blockY < standardMinimumY) {
                        if (isTallBoatSupportMaterial(material)) {
                            solidOrLiquid = true;
                            if (waterOrBubble) {
                                break outer;
                            }
                        }
                        continue;
                    }
                    boolean water = isWaterMaterial(material);
                    boolean solid = isBoatSupportMaterial(material);
                    boolean liquid = water || material == Material.LAVA;
                    if (material == Material.SLIME_BLOCK) {
                        slimeBounce = true;
                    }
                    if (!water && isPotentiallyWaterlogged(material)
                            && (!waterOrBubble || (!solid && !liquid))) {
                        boolean waterlogged = world.getBlockData(blockX, blockY, blockZ) instanceof Waterlogged data
                                && data.isWaterlogged();
                        water = waterlogged;
                        liquid |= waterlogged;
                    }
                    waterOrBubble |= water;
                    solidOrLiquid |= solid || liquid;
                    if (waterOrBubble && solidOrLiquid) {
                        break outer;
                    }
                }
            }
        }

        if (!solidOrLiquid && known) {
            long lastScan = session.lastEntitySupportScanNanos;
            if (lastScan != Long.MIN_VALUE && now - lastScan < ENTITY_SUPPORT_SCAN_NANOS) {
                solidOrLiquid = session.cachedEntitySupport;
            } else {
                boolean entitySupport = false;
                boolean scanComplete = areChunksOwnedByCurrentRegion(world, x, z, 0.95D);
                if (scanComplete) {
                    try {
                        for (Entity nearby : boat.getNearbyEntities(0.95D, 0.85D, 0.95D)) {
                            if (nearby != boat && (nearby instanceof Boat || nearby.getType() == EntityType.SHULKER)) {
                                entitySupport = true;
                                break;
                            }
                        }
                    } catch (RuntimeException ignored) {
                        scanComplete = false;
                    }
                }
                if (scanComplete) {
                    session.cachedEntitySupport = entitySupport;
                    session.lastEntitySupportScanNanos = now;
                    solidOrLiquid = entitySupport;
                } else {
                    known = false;
                }
            }
        }

        Environment result = new Environment(waterOrBubble, solidOrLiquid, slimeBounce, known);
        session.envCacheWorld = worldId;
        session.envCacheBx0 = bx0;
        session.envCacheBx1 = bx1;
        session.envCacheBx2 = bx2;
        session.envCacheCenterY = centerY;
        session.envCacheStandardMinY = standardMinimumY;
        session.envCacheTallMinY = tallMinimumY;
        session.envCacheBz0 = bz0;
        session.envCacheBz1 = bz1;
        session.envCacheBz2 = bz2;
        session.envCacheNanos = now;
        session.cachedEnvironment = result;
        session.envCacheValid = known;
        return result;
    }

    private static boolean areChunksOwnedByCurrentRegion(World world, double x, double z, double radius) {
        int minChunkX = NlacUtils.floor(x - radius) >> 4;
        int maxChunkX = NlacUtils.floor(x + radius) >> 4;
        int minChunkZ = NlacUtils.floor(z - radius) >> 4;
        int maxChunkZ = NlacUtils.floor(z + radius) >> 4;
        for (int cx = minChunkX; cx <= maxChunkX; cx++) {
            for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
                if (!NlacUtils.isOwnedByCurrentRegion(world, cx, cz)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isWaterMaterial(Material material) {
        return WATER_MATERIALS.contains(material);
    }

    private static boolean isTallBoatSupportMaterial(Material material) {
        return TALL_SUPPORT_MATERIALS.contains(material);
    }

    private static boolean isBoatSupportMaterial(Material material) {
        return material.isSolid()
                || material == Material.LILY_PAD
                || material == Material.SNOW
                || material == Material.SCAFFOLDING
                || CARPET_MATERIALS.contains(material);
    }

    private boolean current(Session session) {
        return session.active && isEnabled() && sessions.get(session.id) == session;
    }

    private void retire(Session session) {
        session.active = false;
        session.inBoat = false;
        session.lastEntitySupportScanNanos = Long.MIN_VALUE;
        session.cachedEntitySupport = false;
        nettyBridge.unregisterBoatFly(session.id, session);
        session.graceUntilNanos.set(NlacUtils.NO_GRACE);
        session.snapshot = Snapshot.inactive(System.nanoTime(), Long.MIN_VALUE);
        resetMovementState(session);
    }

    boolean pauseForChannelClosed(UUID playerId, Session session) {
        if (sessions.get(playerId) != session) {
            return false;
        }
        clearChannelCloseState(session);
        if (session.channelRecoveries.incrementAndGet() > MAX_CHANNEL_RECOVERIES) {
            if (sessions.remove(playerId, session)) {
                logger.warning("[NLAC] BoatFly monitoring lost for " + session.name
                        + " after repeated channel closes.");
            }
            return false;
        }
        return true;
    }

    boolean restoreAfterChannelClosed(UUID playerId, Session session) {
        if (!isEnabled() || sessions.get(playerId) != session || session.active || !session.player.isOnline()) {
            return false;
        }
        session.active = true;
        updateSnapshot(session);
        nettyBridge.registerBoatFly(session.player, this, session);
        return true;
    }

    void discardClosedSession(UUID playerId, Session session) {
        if (sessions.remove(playerId, session)) {
            clearChannelCloseState(session);
        }
    }

    void handleChannelClosed(UUID playerId, Session session) {
        discardClosedSession(playerId, session);
    }

    private void clearChannelCloseState(Session session) {
        session.active = false;
        session.inBoat = false;
        session.lastEntitySupportScanNanos = Long.MIN_VALUE;
        session.cachedEntitySupport = false;
        session.graceUntilNanos.set(NlacUtils.NO_GRACE);
        session.snapshot = Snapshot.inactive(System.nanoTime(), Long.MIN_VALUE);
        resetMovementState(session);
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
        session.packetTimeHead = 0;
        session.packetTimeCount = 0;
        session.lastPacketRateViolationNanos = Long.MIN_VALUE;
    }

    private void inspectPacket(Session session, Object packet, PacketAccessors accessors, long now) {
        Snapshot snapshot = session.snapshot;
        if (NlacUtils.clearExpiredGrace(session.graceUntilNanos, now)) {
            resetMovementState(session);
        }
        boolean underGrace = NlacUtils.isGraceActive(session.graceUntilNanos.get(), now)
                || (snapshot != null && snapshot.teleportGraceUntilNanos() != Long.MIN_VALUE
                && now - snapshot.teleportGraceUntilNanos() < 0L);
        boolean snapshotStale = snapshot != null && snapshot.active()
                && (!snapshot.environmentKnown() || now - snapshot.capturedAtNanos() > SNAPSHOT_MAX_AGE_NANOS);
        if (snapshot == null || !snapshot.active() || snapshotStale || underGrace) {
            if (underGrace && snapshot != null) {
                decayViolationLevel(session, now);
            }
            if (snapshotStale) {
                requestSnapshotRefresh(session, now);
            }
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
        } catch (Error error) {
            throw error;
        } catch (Throwable throwable) {
            return;
        }

        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || Math.abs(x) > 3.0E7D || Math.abs(y) > 3.0E7D || Math.abs(z) > 3.0E7D) return;

        synchronized (session.moveLock) {
            if (!session.active || !isEnabled()) return;
            long generation = session.resetGeneration.get();
            if (session.appliedResetGeneration != generation
                    || (session.lastInspectionMode != 0 && session.lastInspectionMode != 1)) {
                applyNettyReset(session);
                session.appliedResetGeneration = generation;
            }
            session.lastInspectionMode = 1;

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
            double maximumDistance = settings.maxBoatSpeedPerSecond() * Math.max(0.05D, elapsedNanos / (double) SECOND)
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
                decayViolationLevel(session, now);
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

            double windowTicks = Math.max(0.90D, Math.min(8.0D, session.pendingElapsedNanos / TICK_NANOS));
            double windowDeltaY = session.pendingDeltaY;
            session.pendingElapsedNanos = 0L;
            session.pendingDeltaY = 0.0D;

            evaluateUnsupportedVertical(session, snapshot.ping(), windowDeltaY, windowTicks, now);
        }
    }

    private void inspectBukkitMove(Session session, Location from, Location to, long now) {
        if (!current(session)) return;
        if (NlacUtils.clearExpiredGrace(session.graceUntilNanos, now)) {
            resetMovementState(session);
        }
        Snapshot snapshot = session.snapshot;
        boolean underGrace = NlacUtils.isGraceActive(session.graceUntilNanos.get(), now)
                || (snapshot != null && snapshot.teleportGraceUntilNanos() != Long.MIN_VALUE
                && now - snapshot.teleportGraceUntilNanos() < 0L);
        boolean snapshotStale = snapshot != null && snapshot.active()
                && (!snapshot.environmentKnown() || now - snapshot.capturedAtNanos() > SNAPSHOT_MAX_AGE_NANOS);
        if (snapshot == null || !snapshot.active() || snapshotStale || underGrace) {
            if (underGrace && snapshot != null) {
                decayViolationLevel(session, now);
            }
            if (snapshotStale) {
                requestSnapshotRefresh(session, now);
            }
            return;
        }
        if (from.getWorld() != to.getWorld()) return;

        synchronized (session.moveLock) {
            if (!current(session)) return;
            long generation = session.resetGeneration.get();
            if (session.appliedResetGeneration != generation
                    || (session.lastInspectionMode != 0 && session.lastInspectionMode != 2)) {
                applyNettyReset(session);
                session.appliedResetGeneration = generation;
            }
            session.lastInspectionMode = 2;

            long elapsedNanos = session.lastBukkitMoveNanos == Long.MIN_VALUE
                    ? (long) TICK_NANOS
                    : Math.max((long) TICK_NANOS,
                    Math.min(TimeUnit.MILLISECONDS.toNanos(500L), now - session.lastBukkitMoveNanos));
            session.lastBukkitMoveNanos = now;
            double elapsedSeconds = elapsedNanos / (double) SECOND;
            double elapsedTicks = Math.max(1.0D, Math.min(8.0D, elapsedNanos / TICK_NANOS));

            double deltaY = to.getY() - from.getY();
            double distance = from.distance(to);
            double pingAllowance = Math.min(4.0D, snapshot.ping() * 0.02D);
            double maximumDistance = settings.maxBoatSpeedPerSecond() * elapsedSeconds + 1.0D + pingAllowance;
            if (distance > maximumDistance) {
                registerViolation(session, "VehicleDesync", now);
                resetFlightSamples(session);
                return;
            }

            boolean unsupported = !snapshot.solidOrLiquid() && !snapshot.waterOrBubble();
            if (!unsupported) {
                decayViolationLevel(session, now);
                resetFlightSamples(session);
                return;
            }
            evaluateUnsupportedVertical(session, snapshot.ping(), deltaY, elapsedTicks, now);
        }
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
        } else {
            decayViolationLevel(session, now);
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
                && now - session.airtimeStartNanos > settings.airtimeLimitNanos() + allowance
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
        if (session.hoverPackets >= settings.hoverPacketThreshold()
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

        if (session.lowGravitySamples >= settings.gravitySampleThreshold()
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
        long cutoff = now - SECOND;
        long[] times = session.packetTimes;
        while (session.packetTimeCount > 0 && times[session.packetTimeHead] - cutoff < 0L) {
            session.packetTimeHead = (session.packetTimeHead + 1) & (PACKET_RING_CAPACITY - 1);
            session.packetTimeCount--;
        }
        int limit = 35 + Math.min(15, ping / 25);
        if (session.packetTimeCount <= limit && session.packetTimeCount < PACKET_RING_CAPACITY) {
            int tail = (session.packetTimeHead + session.packetTimeCount) & (PACKET_RING_CAPACITY - 1);
            times[tail] = now;
            session.packetTimeCount++;
        }

        if (session.packetTimeCount > limit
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
            decayViolationLevel(session, now);
            return;
        }
        int updated;
        int previous;
        synchronized (session.violationLock) {
            if (!session.active || !isEnabled() || session.kickScheduled.get()) return;
            decayViolationLevelLocked(session, now);
            updated = session.violationLevel.updateAndGet(v -> Math.min(100, v + 1));
            previous = Math.max(0, updated - 1);
            session.lastViolationAtNanos = now;
            session.lastDecayAtNanos = now;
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
        nettyBridge.dispatchAlert(scheduler, logger, message, "BoatFly", session.name);
    }

    private void decayViolationLevel(Session session, long now) {
        if (session.violationLevel.get() <= 0) {
            return;
        }
        synchronized (session.violationLock) {
            decayViolationLevelLocked(session, now);
        }
    }

    private void decayViolationLevelLocked(Session session, long now) {
        int current = session.violationLevel.get();
        if (current <= 0) {
            session.lastDecayAtNanos = now;
            return;
        }
        long reference = session.lastDecayAtNanos != Long.MIN_VALUE
                ? session.lastDecayAtNanos
                : session.lastViolationAtNanos;
        if (reference == Long.MIN_VALUE) {
            session.lastDecayAtNanos = now;
            return;
        }
        long elapsed = now - reference;
        int decayed = computeDecayedViolationLevel(current, elapsed, VL_DECAY_INTERVAL_NANOS, 10);
        if (decayed < current) {
            session.violationLevel.updateAndGet(v -> Math.max(0, v - (current - decayed)));
            session.lastDecayAtNanos = now - (elapsed % VL_DECAY_INTERVAL_NANOS);
        }
    }

    static int computeDecayedViolationLevel(int current, long elapsedNanos,
                                            long decayIntervalNanos, int maxStepsPerDecay) {
        if (current <= 0 || decayIntervalNanos <= 0L || elapsedNanos < decayIntervalNanos) {
            return Math.max(0, current);
        }
        long intervals = elapsedNanos / decayIntervalNanos;
        int step = (int) Math.min(current, Math.min(maxStepsPerDecay, intervals));
        return Math.max(0, current - step);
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
                session.lastKickCancelled = false;
                session.player.kick(reason);
                if (!session.lastKickCancelled) {
                    kicks.increment();
                    kicked = true;
                }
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

    private static boolean isLegacyObfuscatedVehiclePacket(Class<?> type) {
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            if (current.getSimpleName().equals("PacketPlayInVehicleMove")) {
                return true;
            }
        }
        return false;
    }

    private static ObjectAccessor findObjectAccessor(Class<?> type, String[] methodNames, String[] fieldNames)
            throws IllegalAccessException {
        for (String name : methodNames) {
            try {
                Method method = type.getMethod(name);
                if (method.getReturnType().isPrimitive()) continue;
                MethodHandle handle = NlacUtils.unreflectMethod(method);
                if (handle != null) {
                    return new ObjectAccessor(handle.asType(OBJECT_ACCESSOR_TYPE), method.getReturnType());
                }
            } catch (NoSuchMethodException ignored) {
            }
            for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
                try {
                    Method method = current.getDeclaredMethod(name);
                    if (method.getReturnType().isPrimitive()) continue;
                    if (method.trySetAccessible() || java.lang.reflect.Modifier.isPublic(method.getModifiers())) {
                        MethodHandle handle = NlacUtils.unreflectMethod(method);
                        if (handle != null) {
                            return new ObjectAccessor(handle.asType(OBJECT_ACCESSOR_TYPE), method.getReturnType());
                        }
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
                        return new ObjectAccessor(
                                MethodHandles.lookup().unreflectGetter(field).asType(OBJECT_ACCESSOR_TYPE),
                                field.getType());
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
                MethodHandle handle = NlacUtils.unreflectMethod(method);
                if (handle != null) {
                    return handle.asType(DOUBLE_ACCESSOR_TYPE);
                }
            } catch (NoSuchMethodException ignored) {
            }
            for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
                try {
                    Method method = current.getDeclaredMethod(name);
                    if (method.getReturnType() != double.class && method.getReturnType() != Double.class) continue;
                    if (method.trySetAccessible() || java.lang.reflect.Modifier.isPublic(method.getModifiers())) {
                        MethodHandle handle = NlacUtils.unreflectMethod(method);
                        if (handle != null) {
                            return handle.asType(DOUBLE_ACCESSOR_TYPE);
                        }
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
        private final Object moveLock = new Object();
        private final Object violationLock = new Object();
        private final AtomicBoolean kickScheduled = new AtomicBoolean();
        private final AtomicLong resetGeneration = new AtomicLong();
        private final AtomicLong lastSnapshotRefreshRequestNanos = new AtomicLong(Long.MIN_VALUE);
        private final AtomicInteger violationLevel = new AtomicInteger();
        private final AtomicInteger channelRecoveries = new AtomicInteger();
        private final long[] packetTimes = new long[PACKET_RING_CAPACITY];
        private int packetTimeHead;
        private int packetTimeCount;
        private final AtomicLong graceUntilNanos = new AtomicLong(NlacUtils.NO_GRACE);
        private volatile boolean active = true;
        private volatile boolean inBoat;
        private volatile boolean lastKickCancelled;
        private volatile Snapshot snapshot;
        private volatile long lastVehicleMoveEventNanos = Long.MIN_VALUE;
        private volatile long lastEntitySupportScanNanos = Long.MIN_VALUE;
        private volatile boolean cachedEntitySupport;
        private volatile UUID envCacheWorld;
        private int envCacheBx0;
        private int envCacheBx1;
        private int envCacheBx2;
        private int envCacheCenterY;
        private int envCacheStandardMinY;
        private int envCacheTallMinY;
        private int envCacheBz0;
        private int envCacheBz1;
        private int envCacheBz2;
        private volatile long envCacheNanos = Long.MIN_VALUE;
        private volatile Environment cachedEnvironment;
        private volatile boolean envCacheValid;
        private long appliedResetGeneration;
        private int lastInspectionMode;
        private volatile long lastViolationAtNanos = Long.MIN_VALUE;
        private long lastDecayAtNanos = Long.MIN_VALUE;
        private long lastPacketAtNanos = Long.MIN_VALUE;
        private long lastBukkitMoveNanos = Long.MIN_VALUE;
        private long lastPacketRateViolationNanos = Long.MIN_VALUE;
        private long airtimeStartNanos = Long.MIN_VALUE;
        private long lastAirTimeViolationNanos = Long.MIN_VALUE;
        private long lastHoverViolationNanos = Long.MIN_VALUE;
        private long lastGravityViolationNanos = Long.MIN_VALUE;
        private long lastUpwardViolationNanos = Long.MIN_VALUE;
        private double lastX;
        private double lastY;
        private double lastZ;
        private long pendingElapsedNanos;
        private double pendingDeltaY;
        private double lastVerticalVelocity;
        private boolean hasVerticalVelocity;
        private int hoverPackets;
        private int lowGravitySamples;
        private int upwardSamples;

        private Session(Player player) {
            this.id = player.getUniqueId();
            this.player = player;
            this.name = player.getName();
        }
    }

    private record Snapshot(boolean active, UUID boatId, UUID worldId, double x, double y, double z,
                            int ping, boolean waterOrBubble, boolean solidOrLiquid, boolean environmentKnown,
                            long capturedAtNanos, long teleportGraceUntilNanos) {
        private static Snapshot inactive(long now, long graceUntil) {
            return new Snapshot(false, null, null, 0.0D, 0.0D, 0.0D, 0, false, false, false, now, graceUntil);
        }
    }

    private record Environment(boolean waterOrBubble, boolean solidOrLiquid, boolean slimeBounce, boolean known) {
    }

    private record ObjectAccessor(MethodHandle handle, Class<?> valueType) {
    }

    private record PacketAccessors(MethodHandle x, MethodHandle y, MethodHandle z, MethodHandle position,
                                   MethodHandle vectorX, MethodHandle vectorY, MethodHandle vectorZ,
                                   boolean supported) {
        private static final PacketAccessors UNSUPPORTED =
                new PacketAccessors(null, null, null, null, null, null, null, false);
    }

    private record Settings(boolean enabled, boolean kickEnabled, int alertViolationLevel,
                            int kickViolationLevel, double maxBoatSpeedPerSecond,
                            long airtimeLimitNanos, int hoverPacketThreshold, int gravitySampleThreshold,
                            String alertMessage, String kickMessage) {
        private static Settings disabled() {
            return new Settings(false, false, 5, 10, MAX_BOAT_SPEED_PER_SECOND,
                    AIRTIME_LIMIT_NANOS, HOVER_PACKET_THRESHOLD, GRAVITY_SAMPLE_THRESHOLD, "", "");
        }

        private static Settings load(FileConfiguration config, boolean pluginEnabled) {
            String root = "anticheat.boat-fly.";
            boolean checkEnabled = pluginEnabled && config.getBoolean(root + "enabled", true);
            boolean kickEnabled = config.getBoolean(root + "kick.enabled", false);
            int alertViolationLevel = clampAlertViolationLevel(config.getInt(root + "alert-vl", 5));
            int kickViolationLevel = clampKickViolationLevel(config.getInt(root + "kick.vl", 10), alertViolationLevel);
            double maxBoatSpeed = NlacUtils.clamp(
                    config.getDouble(root + "max-boat-speed-per-second", MAX_BOAT_SPEED_PER_SECOND), 10.0D, 300.0D);
            long airtimeLimitMs = Math.max(200L, Math.min(10_000L,
                    config.getLong(root + "airtime-limit-ms", 1000L)));
            int hoverThreshold = NlacUtils.clampInt(
                    config.getInt(root + "hover-packet-threshold", HOVER_PACKET_THRESHOLD), 2, 40);
            int gravityThreshold = NlacUtils.clampInt(
                    config.getInt(root + "gravity-sample-threshold", GRAVITY_SAMPLE_THRESHOLD), 2, 40);
            String alertMessage = config.getString(root + "messages.alert",
                    "&8[&cNLAC&8] &e{player} &7failed BoatFly check &8(&c{type}&8) &7| &eVL: {vl}");
            String kickMessage = config.getString(root + "messages.kick",
                    "&c[NLAC] BoatFly detected.");
            return new Settings(checkEnabled, kickEnabled, alertViolationLevel, kickViolationLevel,
                    maxBoatSpeed, TimeUnit.MILLISECONDS.toNanos(airtimeLimitMs), hoverThreshold, gravityThreshold,
                    alertMessage, kickMessage);
        }
    }

    static int clampAlertViolationLevel(int configuredAlertVl) {
        return NlacUtils.clampInt(configuredAlertVl, 1, 100);
    }

    static int clampKickViolationLevel(int configuredKickVl, int alertViolationLevel) {
        int clampedAlert = clampAlertViolationLevel(alertViolationLevel);
        return NlacUtils.clampInt(configuredKickVl, Math.min(100, clampedAlert + 1), 100);
    }
}