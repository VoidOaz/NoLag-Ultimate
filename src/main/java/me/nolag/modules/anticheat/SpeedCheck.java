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
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.block.Block;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityToggleGlideEvent;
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
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.EnumSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class SpeedCheck implements Listener {
    private static final String BYPASS_PERMISSION = "nolag.anticheat.bypass";
    private static final long TICK_NANOS = TimeUnit.MILLISECONDS.toNanos(50L);
    private static final long SNAPSHOT_MAX_AGE_NANOS = TimeUnit.MILLISECONDS.toNanos(900L);
    private static final long SNAPSHOT_REFRESH_THRESHOLD_NANOS = TimeUnit.MILLISECONDS.toNanos(450L);
    private static final long SNAPSHOT_REFRESH_INTERVAL_TICKS = 10L;
    private static final long TELEPORT_GRACE_NANOS = TimeUnit.MILLISECONDS.toNanos(2200L);
    private static final long VELOCITY_GRACE_NANOS = TimeUnit.MILLISECONDS.toNanos(1400L);
    private static final long FALL_DAMAGE_GRACE_NANOS = TimeUnit.MILLISECONDS.toNanos(350L);
    private static final long CHECK_COOLDOWN_NANOS = TimeUnit.MILLISECONDS.toNanos(750L);
    private static final long SPEED_VIOLATION_COOLDOWN_NANOS = TimeUnit.MILLISECONDS.toNanos(180L);
    private static final long CLEAN_DECAY_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(3L);
    private static final long GRACE_BUDGET_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(10L);
    private static final long GRACE_BUDGET_NANOS = TimeUnit.SECONDS.toNanos(3L);
    private static final long GRACE_DAMAGE_BUDGET_NANOS = TimeUnit.SECONDS.toNanos(6L);
    private static final double STREAK_LIMIT = 2.0D;
    private static final double STREAK_LEAK_PER_CLEAN_PACKET = 0.25D;
    private static final long SNAPSHOT_REUSE_NANOS = TimeUnit.MILLISECONDS.toNanos(200L);
    private static final long PROFILE_CACHE_NANOS = TimeUnit.MILLISECONDS.toNanos(200L);
    private static final long MOVE_SNAPSHOT_DEBOUNCE_NANOS = TimeUnit.MILLISECONDS.toNanos(100L);
    private static final long COMPRESSED_PACKET_NANOS = TimeUnit.MILLISECONDS.toNanos(48L);
    private static final long SLIDING_WINDOW_MAX_SPAN_NANOS = TimeUnit.MILLISECONDS.toNanos(350L);
    private static final int SLIDING_WINDOW_CAPACITY = 3;
    private static final long IDLE_REFRESH_SKIP_NANOS = TimeUnit.SECONDS.toNanos(2L);
    private static final long KICK_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(5L);
    private static final long KICK_VERIFY_DELAY_TICKS = 40L;
    private static final long SETBACK_CONFIRMATION_WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(1800L);
    private static final int MAX_CHANNEL_RECOVERIES = 5;
    private static final int MAX_PENDING_PACKETS = 128;
    private static final int MAX_DRAIN_PER_PASS = 64;
    private static final int ALERT_LEVEL_STEP = 5;
    private static final AtomicBoolean ACCESSOR_FAILURE_LOGGED = new AtomicBoolean();
    private static final AtomicBoolean POSITION_FAILURE_LOGGED = new AtomicBoolean();
    private static final AtomicBoolean COORDINATE_FAILURE_LOGGED = new AtomicBoolean();
    private static final double PACKET_RATE_REFILL_PER_SECOND = 21.2D;
    private static final double PACKET_RATE_BASE_BURST = 28.0D;
    private static final double PACKET_RATE_MAX_PING_BURST = 16.0D;
    private static final double[] FOOTPRINT_OFFSETS = new double[]{-0.29D, 0.29D};
    private static final Attribute MOVEMENT_SPEED_ATTRIBUTE = resolveMovementSpeedAttribute();
    private static final MethodType POSITION_FLAG_TYPE = MethodType.methodType(boolean.class, Object.class);
    private static final MethodType COORDINATE_ACCESSOR_TYPE = MethodType.methodType(double.class, Object.class, double.class);

    private static final Set<Material> SPECIAL_GEOMETRY_MATERIALS = buildSpecialGeometryMaterials();
    private static final Set<Material> CLIMBABLE_MATERIALS = buildClimbableMaterials();
    private static final Set<Material> SPECIAL_MOVEMENT_MATERIALS = EnumSet.of(
            Material.COBWEB,
            Material.POWDER_SNOW,
            Material.BUBBLE_COLUMN,
            Material.WATER,
            Material.LAVA
    );

    private static Set<Material> buildSpecialGeometryMaterials() {
        EnumSet<Material> materials = EnumSet.of(Material.SNOW);
        if (Bukkit.getServer() != null) {
            materials.addAll(Tag.CARPETS.getValues());
            materials.addAll(Tag.SLABS.getValues());
            materials.addAll(Tag.STAIRS.getValues());
            materials.addAll(Tag.TRAPDOORS.getValues());
        }
        for (Material m : Material.values()) {
            String name = m.name();
            if (name.endsWith("_CARPET") || name.endsWith("_SLAB")
                    || name.endsWith("_STAIRS") || name.endsWith("_TRAPDOOR")) {
                materials.add(m);
            }
        }
        return materials;
    }

    private static Set<Material> buildClimbableMaterials() {
        EnumSet<Material> materials = EnumSet.of(Material.SCAFFOLDING, Material.LADDER, Material.VINE);
        if (Bukkit.getServer() != null) {
            materials.addAll(Tag.CLIMBABLE.getValues());
        }
        return materials;
    }

    private static final ClassValue<PacketAccessors> PACKET_ACCESSORS = new ClassValue<>() {
        @Override
        protected PacketAccessors computeValue(Class<?> type) {
            if (!isMovementPacket(type)) return PacketAccessors.UNSUPPORTED;
            try {
                MethodHandle hasPosition = resolveHasPositionHandle(type);
                MethodHandle x = resolveCoordinateHandle(type,
                        new String[]{"getX", "x"}, new String[]{"x"}, new String[]{"a"}, new String[]{"a"});
                MethodHandle y = resolveCoordinateHandle(type,
                        new String[]{"getY", "y"}, new String[]{"y"}, new String[]{"b"}, new String[]{"b"});
                MethodHandle z = resolveCoordinateHandle(type,
                        new String[]{"getZ", "z"}, new String[]{"z"}, new String[]{"c"}, new String[]{"c"});
                if (hasPosition == null || x == null || y == null || z == null) {
                    return PacketAccessors.UNSUPPORTED;
                }
                MethodHandle isOnGround = resolveOnGroundHandle(type);
                return new PacketAccessors(hasPosition, isOnGround, x, y, z, true);
            } catch (IllegalAccessException | RuntimeException | LinkageError exception) {
                return PacketAccessors.UNSUPPORTED;
            }
        }
    };

    static PacketAccessors resolvePacketAccessors(Class<?> type) {
        return type == null ? PacketAccessors.UNSUPPORTED : PACKET_ACCESSORS.get(type);
    }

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

    SpeedCheck(NoLag plugin, NlacNettyBridge nettyBridge, NlacLagGuard lagGuard) {
        this.scheduler = plugin.getSchedulerAdapter();
        this.nettyBridge = Objects.requireNonNull(nettyBridge, "nettyBridge cannot be null");
        this.lagGuard = Objects.requireNonNull(lagGuard, "lagGuard cannot be null");
        this.logger = plugin.getLogger();
    }

    public synchronized void reload(boolean pluginEnabled, FileConfiguration config) {
        Settings nextSettings = Settings.load(config, pluginEnabled);
        boolean nextEnabled = nextSettings.enabled();
        boolean wasEnabled = this.enabled;
        this.settings = nextSettings;
        if (!nextEnabled) {
            stop();
            return;
        }
        if (wasEnabled) {
            if (scheduler != null && (snapshotRefreshTask == null || snapshotRefreshTask.isCancelled())) {
                snapshotRefreshTask = scheduler.runGlobalTimer(
                        this::refreshStaleSnapshots, SNAPSHOT_REFRESH_INTERVAL_TICKS, SNAPSHOT_REFRESH_INTERVAL_TICKS);
            }
            return;
        }
        this.enabled = true;
        if (scheduler == null) return;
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
            if (session.violationLevel.get() > 0) {
                decayViolationLevel(session, now);
            }
            Snapshot snap = session.snapshot;
            if (snap != null && snap.active() && now - snap.capturedAtNanos() < SNAPSHOT_REFRESH_THRESHOLD_NANOS) {
                continue;
            }
            long lastMove = session.lastMoveEventNanos;
            if (lastMove == Long.MIN_VALUE || now - lastMove > IDLE_REFRESH_SKIP_NANOS) {
                continue;
            }
            if (folia) {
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
        Session session = sessions.get(event.getPlayer().getUniqueId());
        if (session != null && session.internalSetback.get()) {
            return;
        }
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
    public void onToggleGlide(EntityToggleGlideEvent event) {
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
        long now = System.nanoTime();
        session.lastMoveEventNanos = now;
        Location from = event.getFrom();
        Location to = event.getTo();
        if (shouldRefreshSnapshotOnMove(session, player, from, to, now)) {
            updateSnapshot(session);
        }
        if (nettyBridge.isBukkitFallbackActive(player.getUniqueId())) {
            inspectBukkitMove(session, to.getX(), to.getY(), to.getZ(), now);
        }
    }

    private static boolean shouldRefreshSnapshotOnMove(Session session, Player player,
                                                       Location from, Location to, long now) {
        Snapshot snap = session.snapshot;
        if (snap == null || !snap.active()) {
            return true;
        }
        if (now - snap.capturedAtNanos() >= MOVE_SNAPSHOT_DEBOUNCE_NANOS) {
            return true;
        }
        World toWorld = to.getWorld();
        if (toWorld == null || !toWorld.getUID().equals(snap.worldId())) {
            return true;
        }
        if (player.isOnGround() != snap.onGround()) {
            return true;
        }
        return from.getBlockX() != to.getBlockX()
                || from.getBlockY() != to.getBlockY()
                || from.getBlockZ() != to.getBlockZ();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onKick(PlayerKickEvent event) {
        if (!event.isCancelled()) return;
        Session session = sessions.get(event.getPlayer().getUniqueId());
        if (session != null) {
            session.lastKickCancelled = true;
            clearKickScheduled(session);
        }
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
        long activeGraceUntil = NlacUtils.activeGraceUntil(session.graceUntilNanos.get(), now);
        if (player.hasPermission(BYPASS_PERMISSION)
                || player.getGameMode() == GameMode.CREATIVE
                || player.getGameMode() == GameMode.SPECTATOR) {
            session.lastSnapshotPosition = null;
            session.lastBlockWorld = null;
            session.lastBlockScanValid = false;
            session.profileCachedAtNanos = Long.MIN_VALUE;
            session.snapshot = Snapshot.inactive(now, activeGraceUntil);
            return;
        }

        Location location = player.getLocation();
        World world = location.getWorld();
        if (world == null) return;
        double locX = location.getX();
        double locY = location.getY();
        double locZ = location.getZ();
        int blockX = NlacUtils.floor(locX);
        int blockY = NlacUtils.floor(locY);
        int blockZ = NlacUtils.floor(locZ);
        int centerChunkX = blockX >> 4;
        int centerChunkZ = blockZ >> 4;
        if (!NlacUtils.isOwnedByCurrentRegion(world, centerChunkX, centerChunkZ)
                || !world.isChunkLoaded(centerChunkX, centerChunkZ)) {
            session.lastSnapshotPosition = null;
            session.lastBlockWorld = null;
            session.lastBlockScanValid = false;
            session.snapshot = Snapshot.inactive(now, activeGraceUntil);
            return;
        }

        UUID worldId = world.getUID();
        boolean sprinting = player.isSprinting();
        boolean gliding = player.isGliding();
        boolean riptiding = player.isRiptiding();
        boolean flying = player.isFlying();
        boolean inVehicle = player.isInsideVehicle();
        boolean levitating = player.hasPotionEffect(PotionEffectType.LEVITATION);
        boolean stateExempt = flying || gliding || riptiding || inVehicle || levitating;

        refreshCachedProfile(session, player, now);
        MovementProfile movement = session.cachedProfile;
        int soulSpeedLevel = session.cachedSoulSpeedLevel;
        double walkSpeedScale = session.cachedWalkSpeedScale;
        int jumpBoostAmplifier = session.cachedJumpBoostAmplifier;

        boolean solidSupport = false;
        boolean specialGeometry = false;
        boolean climbing = player.isClimbing();
        boolean inSpecialBlock = false;
        boolean inWater = player.isInWater() || player.isSwimming();
        boolean inLava = player.isInLava();
        double friction = 0.6D;
        double surfaceSpeedMultiplier = 1.0D;
        boolean lowCeiling = false;

        if (!stateExempt) {
            int minHeight = world.getMinHeight();
            int maxHeight = world.getMaxHeight() - 1;
            int surfaceY = Math.max(minHeight, Math.min(maxHeight, NlacUtils.floor(locY - 0.05D)));
            boolean sameColumn = worldId.equals(session.lastBlockWorld)
                    && session.lastBlockX == blockX && session.lastBlockY == blockY
                    && session.lastBlockZ == blockZ && session.lastBlockSurfaceY == surfaceY;
            boolean sameProfileForScan = session.lastBlockSoulSpeedLevel == soulSpeedLevel
                    && session.lastBlockSoulSpeedModifier == movement.soulSpeedModifier();
            boolean canReuseSameColumn = session.lastBlockScanValid
                    && previous != null && previous.active()
                    && sameColumn && sameProfileForScan
                    && now - session.lastBlockScanNanos < SNAPSHOT_REUSE_NANOS;

            if (canReuseSameColumn) {
                solidSupport = session.cachedSolidSupport;
                specialGeometry = session.cachedSpecialGeometry;
                climbing |= session.cachedBlockClimbing;
                inSpecialBlock = session.cachedInSpecialBlock;
                inWater |= session.cachedBlockInWater;
                inLava |= session.cachedBlockInLava;
                friction = session.cachedFriction;
                surfaceSpeedMultiplier = session.cachedSurfaceSpeedMultiplier;
                lowCeiling = session.cachedLowCeiling;
            } else {
                int bodyY = Math.max(minHeight, Math.min(maxHeight, blockY));
                Material surfaceMaterial = world.getType(blockX, surfaceY, blockZ);
                Material bodyMaterial = bodyY == surfaceY ? surfaceMaterial : world.getType(blockX, bodyY, blockZ);

                boolean canFastUniformReuse = session.lastBlockScanValid
                        && previous != null && previous.active()
                        && !inWater && !inLava && !climbing
                        && now - session.lastFullScanNanos < SNAPSHOT_REUSE_NANOS
                        && worldId.equals(session.lastBlockWorld)
                        && session.lastBlockY == blockY && session.lastBlockSurfaceY == surfaceY
                        && sameProfileForScan
                        && surfaceMaterial == session.lastCenterSurfaceMaterial
                        && bodyMaterial == session.lastCenterBodyMaterial
                        && session.cachedSolidSupport
                        && !session.cachedSpecialGeometry
                        && !session.cachedInSpecialBlock
                        && !session.cachedBlockClimbing
                        && !session.cachedBlockInWater
                        && !session.cachedBlockInLava
                        && !session.cachedLowCeiling
                        && surfaceMaterial.isSolid()
                        && !SPECIAL_GEOMETRY_MATERIALS.contains(surfaceMaterial)
                        && !SPECIAL_MOVEMENT_MATERIALS.contains(surfaceMaterial);

                if (canFastUniformReuse) {
                    solidSupport = true;
                    friction = session.cachedFriction;
                    surfaceSpeedMultiplier = session.cachedSurfaceSpeedMultiplier;
                    session.lastBlockX = blockX;
                    session.lastBlockZ = blockZ;
                    session.lastBlockScanNanos = now;
                } else {
                    int lowerCeilingY = Math.max(minHeight, Math.min(maxHeight, NlacUtils.floor(locY + 1.85D)));
                    int upperCeilingY = Math.max(minHeight, Math.min(maxHeight, NlacUtils.floor(locY + 2.05D)));
                    int highCeilingY = Math.max(minHeight, Math.min(maxHeight, NlacUtils.floor(locY + 2.85D)));
                    int upperHighCeilingY = Math.max(minHeight, Math.min(maxHeight, NlacUtils.floor(locY + 3.05D)));
                    specialGeometry = isSpecialGeometry(surfaceMaterial);
                    boolean blockClimbing = isClimbingMaterial(bodyMaterial) || isClimbingMaterial(surfaceMaterial);
                    inSpecialBlock = isSpecialMovementBlock(bodyMaterial) || isSpecialMovementBlock(surfaceMaterial);
                    boolean blockInWater = bodyMaterial == Material.WATER;
                    boolean blockInLava = bodyMaterial == Material.LAVA;
                    solidSupport = isGroundSupport(surfaceMaterial);
                    friction = getFriction(surfaceMaterial);
                    surfaceSpeedMultiplier = getSurfaceSpeedMultiplier(surfaceMaterial, soulSpeedLevel,
                            movement.soulSpeedModifier());
                    lowCeiling = world.getType(blockX, lowerCeilingY, blockZ).isSolid()
                            || (upperCeilingY != lowerCeilingY
                            && world.getType(blockX, upperCeilingY, blockZ).isSolid())
                            || world.getType(blockX, highCeilingY, blockZ).isSolid()
                            || (upperHighCeilingY != highCeilingY
                            && world.getType(blockX, upperHighCeilingY, blockZ).isSolid());

                    boolean allCornersOwned = true;
                    int prevSampleX = Integer.MIN_VALUE;
                    for (double ox : FOOTPRINT_OFFSETS) {
                        int sx = NlacUtils.floor(locX + ox);
                        if (sx == prevSampleX) {
                            continue;
                        }
                        prevSampleX = sx;
                        int prevSampleZ = Integer.MIN_VALUE;
                        for (double oz : FOOTPRINT_OFFSETS) {
                            int sz = NlacUtils.floor(locZ + oz);
                            if (sz == prevSampleZ || (sx == blockX && sz == blockZ)) {
                                continue;
                            }
                            prevSampleZ = sz;
                            int sampleChunkX = sx >> 4;
                            int sampleChunkZ = sz >> 4;
                            boolean sameChunk = sampleChunkX == centerChunkX && sampleChunkZ == centerChunkZ;
                            if (!sameChunk && (!NlacUtils.isOwnedByCurrentRegion(world, sampleChunkX, sampleChunkZ)
                                    || !world.isChunkLoaded(sampleChunkX, sampleChunkZ))) {
                                allCornersOwned = false;
                                continue;
                            }
                            Material sampleSurfaceType = world.getType(sx, surfaceY, sz);
                            Material sampleBodyType = bodyY == surfaceY
                                    ? sampleSurfaceType
                                    : world.getType(sx, bodyY, sz);
                            if (!specialGeometry) {
                                specialGeometry = isSpecialGeometry(sampleSurfaceType);
                            }
                            blockClimbing |= isClimbingMaterial(sampleBodyType) || isClimbingMaterial(sampleSurfaceType);
                            inSpecialBlock |= isSpecialMovementBlock(sampleBodyType)
                                    || isSpecialMovementBlock(sampleSurfaceType);
                            blockInWater |= sampleBodyType == Material.WATER;
                            blockInLava |= sampleBodyType == Material.LAVA;
                            solidSupport |= isGroundSupport(sampleSurfaceType);
                            if (!lowCeiling) {
                                lowCeiling = world.getType(sx, lowerCeilingY, sz).isSolid()
                                        || (upperCeilingY != lowerCeilingY
                                        && world.getType(sx, upperCeilingY, sz).isSolid())
                                        || world.getType(sx, highCeilingY, sz).isSolid()
                                        || (upperHighCeilingY != highCeilingY
                                        && world.getType(sx, upperHighCeilingY, sz).isSolid());
                            }
                        }
                    }

                    session.lastBlockWorld = worldId;
                    session.lastBlockX = blockX;
                    session.lastBlockY = blockY;
                    session.lastBlockZ = blockZ;
                    session.lastBlockSurfaceY = surfaceY;
                    session.lastCenterSurfaceMaterial = surfaceMaterial;
                    session.lastCenterBodyMaterial = bodyMaterial;
                    session.lastBlockSoulSpeedLevel = soulSpeedLevel;
                    session.lastBlockSoulSpeedModifier = movement.soulSpeedModifier();
                    session.lastBlockScanNanos = now;
                    session.lastFullScanNanos = now;
                    session.cachedSolidSupport = solidSupport;
                    session.cachedSpecialGeometry = specialGeometry;
                    session.cachedBlockClimbing = blockClimbing;
                    session.cachedInSpecialBlock = inSpecialBlock;
                    session.cachedBlockInWater = blockInWater;
                    session.cachedBlockInLava = blockInLava;
                    session.cachedFriction = friction;
                    session.cachedSurfaceSpeedMultiplier = surfaceSpeedMultiplier;
                    session.cachedLowCeiling = lowCeiling;
                    session.lastBlockScanValid = allCornersOwned;

                    climbing |= blockClimbing;
                    inWater |= blockInWater;
                    inLava |= blockInLava;
                }
            }
        }

        boolean exempt = stateExempt || inWater || inLava || climbing || inSpecialBlock;
        long currentGrace = session.graceUntilNanos.get();
        if (previous != null && previous.riptiding() && !riptiding) {
            currentGrace = NlacUtils.extendGrace(session.graceUntilNanos, now, VELOCITY_GRACE_NANOS);
        }
        int ping = Math.max(0, player.getPing());
        long graceUntil = NlacUtils.activeGraceUntil(
                currentGrace, previous != null ? previous.graceUntilNanos() : Long.MIN_VALUE, now);

        boolean onGround = player.isOnGround() && (solidSupport || stateExempt);
        Snapshot next = new Snapshot(true, worldId, ping, onGround, exempt, riptiding, specialGeometry,
                lowCeiling, friction, surfaceSpeedMultiplier,
                movement.speed(), sprinting, walkSpeedScale, jumpBoostAmplifier, now, graceUntil);
        session.snapshot = next;
        session.lastSnapshotPosition = new SnapshotPosition(worldId, locX, locY, locZ, now);

        if (previous == null || !previous.active()
                || !previous.worldId().equals(worldId) || previous.exempt() != exempt) {
            resetMovementState(session);
        }
    }

    private void refreshCachedProfile(Session session, Player player, long now) {
        if (session.profileCachedAtNanos != Long.MIN_VALUE
                && now - session.profileCachedAtNanos < PROFILE_CACHE_NANOS
                && session.cachedProfile != null) {
            return;
        }
        session.cachedProfile = readMovementSpeed(player);
        session.cachedSoulSpeedLevel = getBootEnchantmentLevel(player, Enchantment.SOUL_SPEED);
        session.cachedWalkSpeedScale = NlacUtils.clamp(player.getWalkSpeed() / 0.2D, 0.05D, 3.0D);
        session.cachedJumpBoostAmplifier = getAmplifier(player, PotionEffectType.JUMP_BOOST);
        session.profileCachedAtNanos = now;
    }

    private static Attribute resolveMovementSpeedAttribute() {
        if (Bukkit.getServer() == null) {
            return null;
        }
        for (String fieldName : new String[]{"MOVEMENT_SPEED", "GENERIC_MOVEMENT_SPEED"}) {
            try {
                Field field = Attribute.class.getField(fieldName);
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
            return new MovementProfile(NlacUtils.clamp(fallback, 0.01D, 2.0D), false);
        }
        double value = attribute.getValue();
        if (!Double.isFinite(value) || value <= 0.0D) value = 0.1D;
        boolean hasSpeedModifier = false;
        boolean hasSlownessModifier = false;
        boolean hasSprintingModifier = false;
        boolean hasSoulSpeedModifier = false;
        for (AttributeModifier modifier : attribute.getModifiers()) {
            String key = modifier.getKey().getKey();
            if (key.equalsIgnoreCase("effect.speed") || key.equalsIgnoreCase("speed")) {
                hasSpeedModifier = true;
            } else if (key.equalsIgnoreCase("effect.slowness") || key.equalsIgnoreCase("slowness")) {
                hasSlownessModifier = true;
            } else if (key.equalsIgnoreCase("sprinting")) {
                hasSprintingModifier = true;
            } else if (key.equalsIgnoreCase("soul_speed") || key.equalsIgnoreCase("effect.soul_speed")) {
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
        return new MovementProfile(NlacUtils.clamp(value, 0.01D, 2.0D), hasSoulSpeedModifier);
    }

    private void warnAccessorFailure(Class<?> type) {
        if (ACCESSOR_FAILURE_LOGGED.compareAndSet(false, true)) {
            logger.warning("[NLAC] Speed packet accessors are unavailable for " + type.getName()
                    + "; the speed check is running without packet data.");
        }
    }

    private boolean current(Session session) {
        return session.active && isEnabled() && sessions.get(session.id) == session;
    }

    private void retire(Session session) {
        session.active = false;
        session.lastSnapshotPosition = null;
        session.lastBlockWorld = null;
        session.lastBlockScanValid = false;
        session.profileCachedAtNanos = Long.MIN_VALUE;
        clearPendingPackets(session);
        clearKickScheduled(session);
        nettyBridge.unregisterSpeed(session.id, session);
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
                logger.warning("[NLAC] Speed monitoring lost for " + session.name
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
        nettyBridge.registerSpeed(session.player, this, session);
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
        session.lastSnapshotPosition = null;
        session.lastBlockWorld = null;
        session.lastBlockScanValid = false;
        session.profileCachedAtNanos = Long.MIN_VALUE;
        clearPendingPackets(session);
        clearKickScheduled(session);
        session.graceUntilNanos.set(NlacUtils.NO_GRACE);
        session.snapshot = Snapshot.inactive(System.nanoTime(), Long.MIN_VALUE);
        resetMovementState(session);
    }

    void onInboundMovementPacket(Session session, Object message, long now) {
        if (!session.active || !isEnabled()) return;
        PacketAccessors accessors = PACKET_ACCESSORS.get(message.getClass());
        if (!accessors.supported()) {
            if (isMovementPacket(message.getClass())) {
                warnAccessorFailure(message.getClass());
            }
            return;
        }
        boolean hasPosition;
        try {
            hasPosition = (boolean) accessors.hasPosition().invokeExact(message);
        } catch (Error error) {
            throw error;
        } catch (Throwable throwable) {
            if (POSITION_FAILURE_LOGGED.compareAndSet(false, true)) {
                logger.log(Level.WARNING, "[NLAC] Speed packets do not expose their position flag;"
                        + " falling back to the packet rate check only.", throwable);
            }
            return;
        }
        double x = 0.0D;
        double y = 0.0D;
        double z = 0.0D;
        boolean hasOnGround = false;
        boolean packetOnGround = false;
        if (hasPosition) {
            try {
                x = (double) accessors.x().invokeExact(message, Double.NaN);
                y = (double) accessors.y().invokeExact(message, Double.NaN);
                z = (double) accessors.z().invokeExact(message, Double.NaN);
                if (accessors.isOnGround() != null) {
                    packetOnGround = (boolean) accessors.isOnGround().invokeExact(message);
                    hasOnGround = true;
                }
            } catch (Error error) {
                throw error;
            } catch (Throwable throwable) {
                if (COORDINATE_FAILURE_LOGGED.compareAndSet(false, true)) {
                    logger.log(Level.WARNING, "[NLAC] Speed packet coordinates could not be read from "
                            + message.getClass().getName() + "; movement checks are inactive.", throwable);
                }
                return;
            }
        }
        enqueuePacketSample(session, new MovementSample(hasPosition, x, y, z, packetOnGround, hasOnGround, now));
    }

    private void markGrace(Player player, long durationNanos) {
        markGrace(player, durationNanos, -1L);
    }

    private void markGrace(Player player, long durationNanos, long budgetNanos) {
        Session session = sessions.get(player.getUniqueId());
        if (session == null || !session.active) return;
        session.profileCachedAtNanos = Long.MIN_VALUE;
        long now = System.nanoTime();
        if (budgetNanos > 0L && !consumeGraceBudget(session, now, durationNanos, budgetNanos)) return;
        NlacUtils.extendGrace(session.graceUntilNanos, now, durationNanos);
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

    private void resetMovementState(Session session) {
        session.resetGeneration.incrementAndGet();
    }

    private void applyNettyReset(Session session, long now) {
        session.lastPacketAtNanos = Long.MIN_VALUE;
        session.lastInspectionMode = 0;
        session.lastPacketRateUpdateNanos = Long.MIN_VALUE;
        session.packetTokens = PACKET_RATE_BASE_BURST;
        session.lastX = 0.0D;
        session.lastY = 0.0D;
        session.lastZ = 0.0D;
        session.lastVelocityX = 0.0D;
        session.lastVelocityZ = 0.0D;
        session.lastHorizontalSpeed = 0.0D;
        session.lastGrounded = false;
        session.lastSpecialGeometry = false;
        session.lastFriction = 0.6D;
        session.airTicks = 0.0D;
        session.packetGroundTransitions = 0;
        session.violationPoints = 0.0D;
        session.windowHead = 0;
        session.windowCount = 0;
        synchronized (session.violationLock) {
            session.lastCleanDecayNanos = now;
        }
    }

    private void enqueuePacketSample(Session session, MovementSample sample) {
        if (scheduler == null || !session.active || !isEnabled()) return;
        if (session.pendingPacketCount.get() >= MAX_PENDING_PACKETS) {
            if (session.pendingPackets.poll() != null) {
                session.pendingPacketCount.decrementAndGet();
            }
        }
        session.pendingPacketCount.incrementAndGet();
        session.pendingPackets.offer(sample);
        scheduleDrain(session);
    }

    private void scheduleDrain(Session session) {
        if (scheduler == null || !session.active || !isEnabled()) return;
        if (!session.drainScheduled.compareAndSet(false, true)) return;
        SchedulerAdapter.TaskHandle task = scheduler.runEntity(
                session.player,
                () -> drainPendingPackets(session),
                () -> session.drainScheduled.set(false)
        );
        if (task == null || task.isCancelled()) {
            session.drainScheduled.set(false);
        }
    }

    private void drainPendingPackets(Session session) {
        try {
            if (!session.active || !isEnabled() || sessions.get(session.id) != session) {
                clearPendingPackets(session);
                return;
            }
            int processed = 0;
            while (processed < MAX_DRAIN_PER_PASS && session.active && isEnabled()) {
                MovementSample sample = session.pendingPackets.poll();
                if (sample == null) break;
                session.pendingPacketCount.decrementAndGet();
                processPacketSample(session, sample);
                processed++;
            }
        } finally {
            session.drainScheduled.set(false);
            if (!session.pendingPackets.isEmpty() && session.active && isEnabled()
                    && sessions.get(session.id) == session) {
                scheduleDrain(session);
            }
        }
    }

    private static void clearPendingPackets(Session session) {
        while (session.pendingPackets.poll() != null) {
            session.pendingPacketCount.decrementAndGet();
        }
    }

    private void refreshSnapshotDebounced(Session session, long now) {
        long lastRequest = session.lastSnapshotRefreshRequestNanos.get();
        if (lastRequest != Long.MIN_VALUE && now - lastRequest < 150_000_000L) {
            return;
        }
        if (session.lastSnapshotRefreshRequestNanos.compareAndSet(lastRequest, now)) {
            updateSnapshot(session);
        }
    }

    private void processPacketSample(Session session, MovementSample sample) {
        long now = sample.atNanos();
        Snapshot snapshot = session.snapshot;
        if (snapshot == null || !snapshot.active()) return;
        boolean staleSnapshot = now - snapshot.capturedAtNanos() > SNAPSHOT_MAX_AGE_NANOS;
        if (staleSnapshot) {
            refreshSnapshotDebounced(session, now);
            snapshot = session.snapshot;
            if (snapshot == null || !snapshot.active()) return;
            staleSnapshot = now - snapshot.capturedAtNanos() > SNAPSHOT_MAX_AGE_NANOS;
        }

        if (NlacUtils.clearExpiredGrace(session.graceUntilNanos, now)) {
            resetMovementState(session);
        }

        boolean underGrace = (snapshot.graceUntilNanos() != Long.MIN_VALUE && now - snapshot.graceUntilNanos() < 0L)
                || NlacUtils.isGraceActive(session.graceUntilNanos.get(), now);

        synchronized (session.moveLock) {
            if (!session.active || !isEnabled()) return;
            long generation = session.resetGeneration.get();
            if (session.appliedResetGeneration != generation) {
                applyNettyReset(session, now);
                session.appliedResetGeneration = generation;
            }

            if (!sample.hasPosition()) {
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

            boolean packetOnGround = sample.hasOnGround() ? sample.onGround() : snapshot.onGround();
            evaluateCoordinates(session, snapshot, underGrace, staleSnapshot,
                    sample.x(), sample.y(), sample.z(), packetOnGround, now, true);
        }
    }

    private void inspectBukkitMove(Session session, double x, double y, double z, long now) {
        if (!session.active || !isEnabled()) return;
        Snapshot snapshot = session.snapshot;
        if (snapshot == null || !snapshot.active()) return;
        boolean staleSnapshot = now - snapshot.capturedAtNanos() > SNAPSHOT_MAX_AGE_NANOS;
        if (staleSnapshot) {
            requestSnapshotRefresh(session, now);
        }
        if (NlacUtils.clearExpiredGrace(session.graceUntilNanos, now)) {
            resetMovementState(session);
        }
        boolean underGrace = (snapshot.graceUntilNanos() != Long.MIN_VALUE && now - snapshot.graceUntilNanos() < 0L)
                || NlacUtils.isGraceActive(session.graceUntilNanos.get(), now);

        synchronized (session.moveLock) {
            if (!session.active || !isEnabled()) return;
            long generation = session.resetGeneration.get();
            if (session.appliedResetGeneration != generation) {
                applyNettyReset(session, now);
                session.appliedResetGeneration = generation;
            }
            evaluateCoordinates(session, snapshot, underGrace, staleSnapshot, x, y, z, snapshot.onGround(), now, false);
        }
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
            handleUnderGrace(session, snapshot, x, y, z, packetOnGround, now);
            return;
        }

        boolean packetRateFailed = enforcePacketRate && checkPacketRate(session, snapshot.ping(), now);
        if (session.lastPacketAtNanos == Long.MIN_VALUE) {
            handleBaselineReset(session, snapshot, x, y, z, packetOnGround, now, packetRateFailed, false);
            return;
        }

        long elapsedNanos = Math.max(0L, now - session.lastPacketAtNanos);
        if (elapsedNanos > TimeUnit.SECONDS.toNanos(3L)) {
            handleBaselineReset(session, snapshot, x, y, z, packetOnGround, now, packetRateFailed, true);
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

        WindowSummary window = recordSlidingWindowSample(session, elapsedNanos, deltaX, deltaY, deltaZ);
        boolean compressedWindow = elapsedNanos < COMPRESSED_PACKET_NANOS && window.samples >= 2;
        double effectiveElapsedTicks = compressedWindow ? getElapsedTicks(window.elapsedNanos) : elapsedTicks;
        double effectiveVelocityX = compressedWindow ? window.deltaX / effectiveElapsedTicks : velocityX;
        double effectiveVelocityZ = compressedWindow ? window.deltaZ / effectiveElapsedTicks : velocityZ;
        double effectiveHorizontalSpeed = compressedWindow
                ? Math.hypot(effectiveVelocityX, effectiveVelocityZ) : horizontalSpeed;

        double singleTickAllowance = getMaximumHorizontalSpeed(snapshot, session, elapsedTicks, pingTolerance);
        double effectiveAllowance = compressedWindow
                ? getMaximumHorizontalSpeed(snapshot, session, effectiveElapsedTicks, pingTolerance)
                : singleTickAllowance;

        String immediateFailure = null;
        String streakFailure = null;
        boolean exempt = snapshot.exempt();
        if (!exempt && !staleSnapshot
                && checkExploitDelta(totalDistance, elapsedTicks, snapshot, singleTickAllowance)) {
            immediateFailure = "TeleportDelta";
        } else if (packetRateFailed) {
            immediateFailure = "Timer";
        } else if (!exempt && !staleSnapshot) {
            streakFailure = evaluateHorizontalAndAirChecks(
                    session, snapshot, compressedWindow, window,
                    horizontalDistance, deltaY, elapsedTicks,
                    velocityX, velocityZ, horizontalSpeed,
                    effectiveElapsedTicks, effectiveVelocityX, effectiveVelocityZ, effectiveHorizontalSpeed,
                    packetOnGround, pingTolerance, effectiveAllowance);
        }

        boolean confirmedSpeedViolation = applyViolationOutcome(session, immediateFailure, streakFailure, now);
        if (confirmedSpeedViolation) {
            recordEnforcementConfirmation(session, now);
        } else if (immediateFailure == null && streakFailure == null) {
            session.enforcementConfirmations = 0;
            session.firstEnforcementConfirmationNanos = Long.MIN_VALUE;
        }
        double violationSpeedCap = (immediateFailure != null || streakFailure != null)
                ? effectiveAllowance / Math.max(1.0D, effectiveElapsedTicks)
                : -1.0D;
        setBaseline(session, snapshot, x, y, z, packetOnGround, now,
                effectiveVelocityX, effectiveVelocityZ, compressedWindow);
        if (violationSpeedCap >= 0.0D) {
            clampBaselineSpeed(session, violationSpeedCap);
        }
        if (immediateFailure == null && streakFailure == null) {
            updateSafePosition(session, snapshot, x, y, z);
        }
    }

    private record WindowSummary(long elapsedNanos, double deltaX, double deltaY, double deltaZ, int samples) {
    }

    private void handleUnderGrace(Session session, Snapshot snapshot, double x, double y, double z,
                                  boolean packetOnGround, long now) {
        session.lastPacketRateUpdateNanos = Long.MIN_VALUE;
        session.violationPoints = 0.0D;
        session.windowHead = 0;
        session.windowCount = 0;
        decayViolationLevel(session, now);
        setBaseline(session, snapshot, x, y, z, packetOnGround, now, 0.0D, 0.0D, false);
    }

    private void handleBaselineReset(Session session, Snapshot snapshot, double x, double y, double z,
                                     boolean packetOnGround, long now, boolean packetRateFailed,
                                     boolean clearPoints) {
        if (clearPoints) {
            session.violationPoints = 0.0D;
        }
        session.windowHead = 0;
        session.windowCount = 0;
        if (packetRateFailed) {
            registerViolation(session, "Timer", now);
        } else {
            decayViolationLevel(session, now);
        }
        setBaseline(session, snapshot, x, y, z, packetOnGround, now, 0.0D, 0.0D, false);
        if (!packetRateFailed) {
            updateSafePosition(session, snapshot, x, y, z);
        }
    }

    private static WindowSummary recordSlidingWindowSample(Session session, long elapsedNanos,
                                                           double deltaX, double deltaY, double deltaZ) {
        long sumElapsedNanos = elapsedNanos;
        double sumDeltaX = deltaX;
        double sumDeltaY = deltaY;
        double sumDeltaZ = deltaZ;
        int windowSamples = 1;
        int priorLimit = Math.min(session.windowCount, SLIDING_WINDOW_CAPACITY - 1);
        for (int i = 0; i < priorLimit; i++) {
            int idx = (session.windowHead - 1 - i + SLIDING_WINDOW_CAPACITY) % SLIDING_WINDOW_CAPACITY;
            long prevElapsed = session.windowElapsedNanos[idx];
            if (sumElapsedNanos + prevElapsed > SLIDING_WINDOW_MAX_SPAN_NANOS) {
                break;
            }
            sumElapsedNanos += prevElapsed;
            sumDeltaX += session.windowDeltaX[idx];
            sumDeltaY += session.windowDeltaY[idx];
            sumDeltaZ += session.windowDeltaZ[idx];
            windowSamples++;
        }
        session.windowElapsedNanos[session.windowHead] = elapsedNanos;
        session.windowDeltaX[session.windowHead] = deltaX;
        session.windowDeltaY[session.windowHead] = deltaY;
        session.windowDeltaZ[session.windowHead] = deltaZ;
        session.windowHead = (session.windowHead + 1) % SLIDING_WINDOW_CAPACITY;
        if (session.windowCount < SLIDING_WINDOW_CAPACITY) {
            session.windowCount++;
        }
        return new WindowSummary(sumElapsedNanos, sumDeltaX, sumDeltaY, sumDeltaZ, windowSamples);
    }

    private String evaluateHorizontalAndAirChecks(Session session, Snapshot snapshot, boolean compressedWindow,
                                                    WindowSummary window, double horizontalDistance, double deltaY,
                                                    double elapsedTicks, double velocityX, double velocityZ,
                                                    double horizontalSpeed, double effectiveElapsedTicks,
                                                    double effectiveVelocityX, double effectiveVelocityZ,
                                                    double effectiveHorizontalSpeed, boolean packetOnGround,
                                                    double pingTolerance, double horizontalAllowance) {
        if (compressedWindow) {
            double windowDistance = Math.hypot(window.deltaX, window.deltaZ);
            if (checkHorizontalSpeed(session, windowDistance, window.deltaY, snapshot, pingTolerance, horizontalAllowance)) {
                return "HorizontalSpeedWindow";
            }
            if (checkFrictionMomentum(session, effectiveVelocityX, effectiveVelocityZ, window.deltaY,
                    effectiveElapsedTicks, snapshot, pingTolerance)) {
                return "FrictionMomentum";
            }
            if (checkAirConsistency(session, effectiveVelocityX, effectiveVelocityZ,
                    effectiveHorizontalSpeed, effectiveElapsedTicks, snapshot, packetOnGround, pingTolerance)) {
                return "AirSpeed";
            }
            return null;
        }
        if (checkHorizontalSpeed(session, horizontalDistance, deltaY, snapshot, pingTolerance, horizontalAllowance)) {
            return "HorizontalSpeed";
        }
        if (checkFrictionMomentum(session, velocityX, velocityZ, deltaY, elapsedTicks, snapshot, pingTolerance)) {
            return "FrictionMomentum";
        }
        if (checkAirConsistency(session, velocityX, velocityZ, horizontalSpeed, elapsedTicks,
                snapshot, packetOnGround, pingTolerance)) {
            return "AirSpeed";
        }
        return null;
    }

    private boolean applyViolationOutcome(Session session, String immediateFailure, String streakFailure, long now) {
        if (immediateFailure != null) {
            session.violationPoints = 0.0D;
            session.cleanSamplesAfterKick = 0;
            registerViolation(session, immediateFailure, now);
            return isSpeedMovementFailure(immediateFailure);
        }
        if (streakFailure != null) {
            session.cleanSamplesAfterKick = 0;
            session.violationPoints = Math.min(STREAK_LIMIT, session.violationPoints + 1.0D);
            if (session.violationPoints >= STREAK_LIMIT) {
                session.violationPoints = 0.0D;
                registerViolation(session, streakFailure, now);
                return isSpeedMovementFailure(streakFailure);
            }
            return false;
        }
        session.violationPoints = Math.max(0.0D, session.violationPoints - STREAK_LEAK_PER_CLEAN_PACKET);
        if (session.kickScheduled.get() && ++session.cleanSamplesAfterKick >= 3) {
            cancelPendingKickForCleanMovement(session);
        }
        decayViolationLevel(session, now);
        return false;
    }

    static boolean isSpeedMovementFailure(String check) {
        return "TeleportDelta".equals(check)
                || "HorizontalSpeed".equals(check)
                || "HorizontalSpeedWindow".equals(check)
                || "FrictionMomentum".equals(check)
                || "AirSpeed".equals(check);
    }

    private void recordEnforcementConfirmation(Session session, long now) {
        Settings current = settings;
        if (!current.setbackEnabled() || !session.active || !isEnabled() || lagGuard.isUnstable(now)) {
            return;
        }
        if (session.firstEnforcementConfirmationNanos == Long.MIN_VALUE
                || now - session.firstEnforcementConfirmationNanos > current.setbackWindowNanos()) {
            session.firstEnforcementConfirmationNanos = now;
            session.enforcementConfirmations = 1;
        } else {
            session.enforcementConfirmations++;
        }
        if (session.enforcementConfirmations < current.setbackConfirmations()) {
            return;
        }
        if (session.lastSetbackNanos != Long.MIN_VALUE
                && now - session.lastSetbackNanos < current.setbackCooldownNanos()) {
            return;
        }
        session.enforcementConfirmations = 0;
        session.firstEnforcementConfirmationNanos = Long.MIN_VALUE;
        session.lastSetbackNanos = now;
        scheduleSetback(session);
    }

    private void updateSafePosition(Session session, Snapshot snapshot, double x, double y, double z) {
        if (snapshot.worldId() == null || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
            return;
        }
        session.lastSafeWorldId = snapshot.worldId();
        session.lastSafeX = x;
        session.lastSafeY = y;
        session.lastSafeZ = z;
        session.hasSafePosition = true;
    }

    private void scheduleSetback(Session session) {
        if (scheduler == null || !session.active || !session.hasSafePosition
                || !session.setbackScheduled.compareAndSet(false, true)) {
            return;
        }
        SchedulerAdapter.TaskHandle task = scheduler.runEntity(session.player, () -> {
            try {
                if (!session.active || !isEnabled() || sessions.get(session.id) != session
                        || !session.player.isOnline() || session.player.hasPermission(BYPASS_PERMISSION)
                        || !session.hasSafePosition) {
                    return;
                }
                World world = Bukkit.getWorld(session.lastSafeWorldId);
                if (world == null) {
                    return;
                }
                int chunkX = NlacUtils.floor(session.lastSafeX) >> 4;
                int chunkZ = NlacUtils.floor(session.lastSafeZ) >> 4;
                if (!world.isChunkLoaded(chunkX, chunkZ)) {
                    return;
                }
                Location current = session.player.getLocation();
                Location safe = new Location(world, session.lastSafeX, session.lastSafeY, session.lastSafeZ,
                        current.getYaw(), current.getPitch());
                session.internalSetback.set(true);
                boolean corrected;
                try {
                    corrected = session.player.teleport(safe, PlayerTeleportEvent.TeleportCause.PLUGIN);
                } finally {
                    session.internalSetback.set(false);
                }
                if (corrected) {
                    session.violationPoints = 0.0D;
                    session.enforcementConfirmations = 0;
                    session.firstEnforcementConfirmationNanos = Long.MIN_VALUE;
                    resetMovementState(session);
                    updateSnapshot(session);
                }
            } finally {
                session.setbackScheduled.set(false);
            }
        }, () -> session.setbackScheduled.set(false));
        if (task == null || task.isCancelled()) {
            session.setbackScheduled.set(false);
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

    private boolean checkExploitDelta(double distance, double elapsedTicks,
                                      Snapshot snapshot, double horizontalAllowance) {
        double verticalAllowance = 4.1D * elapsedTicks + 1.2D + snapshot.ping() * 0.012D;
        double maximumDistance = Math.max(5.5D, Math.sqrt(horizontalAllowance * horizontalAllowance
                + verticalAllowance * verticalAllowance));
        return distance > maximumDistance;
    }

    private boolean checkHorizontalSpeed(Session session, double horizontalDistance, double verticalDelta,
                                         Snapshot snapshot, double pingTolerance, double maximumDistance) {
        double maximumAllowedDistance = computeHorizontalDistanceThreshold(
                maximumDistance, pingTolerance, snapshot.walkSpeedScale(), snapshot.sprinting(),
                session.lastGrounded, verticalDelta, snapshot.lowCeiling());
        return horizontalDistance > maximumAllowedDistance;
    }

    static double computeHorizontalDistanceThreshold(double maximumDistance, double pingTolerance,
                                                     double walkSpeedScale, boolean sprinting,
                                                     boolean wasGrounded, double verticalDelta,
                                                     boolean lowCeiling) {
        double safetyMargin = Math.max(0.04D, pingTolerance * 0.45D);
        boolean sprintJumpTakeoff = wasGrounded && verticalDelta > 0.04D && sprinting;
        double jumpTransitionAllowance = 0.0D;
        double movementMultiplier = 1.14D;
        if (sprintJumpTakeoff) {
            jumpTransitionAllowance = Math.min(0.28D, verticalDelta * 0.60D)
                    + 0.30D * NlacUtils.clamp(walkSpeedScale, 0.1D, 2.0D);
            movementMultiplier = lowCeiling ? 1.52D : 1.38D;
        }
        return maximumDistance * movementMultiplier + safetyMargin + jumpTransitionAllowance;
    }

    private double getMaximumHorizontalSpeed(Snapshot snapshot, Session session,
                                             double elapsedTicks, double pingTolerance) {
        return computeMaximumHorizontalSpeed(
                snapshot.movementSpeed(),
                snapshot.sprinting(),
                snapshot.walkSpeedScale(),
                snapshot.surfaceSpeedMultiplier(),
                snapshot.specialGeometry(),
                session.lastHorizontalSpeed,
                snapshot.onGround(),
                session.lastFriction,
                snapshot.jumpBoostAmplifier(),
                elapsedTicks,
                pingTolerance
        );
    }

    static double computeMaximumHorizontalSpeed(double movementSpeed, boolean sprinting, double walkSpeedScale,
                                                double surfaceSpeedMultiplier, boolean specialGeometry,
                                                double lastHorizontalSpeed, boolean onGround,
                                                double lastFriction, int jumpBoostAmplifier,
                                                double elapsedTicks, double pingTolerance) {
        double sprintMultiplier = sprinting ? 1.3D : 1.0D;
        double basePerTick = movementSpeed * 2.15D * sprintMultiplier * walkSpeedScale;
        basePerTick *= surfaceSpeedMultiplier;
        if (specialGeometry) basePerTick *= 1.14D;
        if (lastHorizontalSpeed > 0.0D) {
            if (onGround) {
                double friction = NlacUtils.clamp(lastFriction, 0.35D, 0.995D);
                double retention = Math.pow(friction * 0.91D, elapsedTicks);
                double acceleration = movementSpeed * 0.216D
                        / Math.pow(friction, 3.0D) * sprintMultiplier;
                acceleration *= surfaceSpeedMultiplier;
                double retainedMomentum = lastHorizontalSpeed * retention;
                basePerTick = Math.max(basePerTick, retainedMomentum + acceleration + pingTolerance * 0.2D);
            } else {
                double retainedMomentum = lastHorizontalSpeed * Math.pow(0.91D, elapsedTicks);
                double airAcceleration = movementSpeed * 0.45D;
                basePerTick = Math.max(basePerTick * 0.92D, retainedMomentum + airAcceleration);
            }
        }
        if (jumpBoostAmplifier >= 0) {
            basePerTick *= 1.0D + Math.min(0.12D, (jumpBoostAmplifier + 1) * 0.025D);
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

        double friction = NlacUtils.clamp(session.lastFriction, 0.35D, 0.995D);
        double frictionRetention = Math.pow(friction * 0.91D, elapsedTicks);
        double sprintMultiplier = snapshot.sprinting() ? 1.3D : 1.0D;
        double inputAcceleration = snapshot.movementSpeed() * 0.216D
                / Math.pow(friction, 3.0D) * sprintMultiplier * elapsedTicks;
        double tolerance = 0.055D + pingTolerance * 0.65D;
        double expectedMaximum = previousSpeed * frictionRetention + inputAcceleration + tolerance;
        return projectedVelocity > expectedMaximum * 1.18D + 0.02D;
    }

    static int advancePacketGroundTransitions(boolean snapshotOnGround, boolean packetOnGround, int currentTransitions) {
        if (snapshotOnGround) {
            return 0;
        }
        if (packetOnGround) {
            return Math.min(4, Math.max(0, currentTransitions) + 1);
        }
        return Math.max(0, currentTransitions);
    }

    private boolean checkAirConsistency(Session session, double velocityX, double velocityZ,
                                        double horizontalSpeed, double elapsedTicks,
                                        Snapshot snapshot, boolean packetOnGround, double pingTolerance) {
        if (snapshot.onGround()) {
            session.packetGroundTransitions = 0;
            session.airTicks = 0.0D;
            return false;
        }
        session.packetGroundTransitions = advancePacketGroundTransitions(
                false, packetOnGround, session.packetGroundTransitions);
        if (packetOnGround && session.packetGroundTransitions <= 3) {
            session.airTicks = 0.0D;
            return false;
        }
        session.airTicks += elapsedTicks;
        double jumpGraceTicks = snapshot.jumpBoostAmplifier() < 0
                ? 3.5D : 4.0D + snapshot.jumpBoostAmplifier() * 1.5D;
        if (snapshot.sprinting()) {
            jumpGraceTicks = Math.max(jumpGraceTicks, 5.0D);
            if (snapshot.lowCeiling()) {
                jumpGraceTicks = Math.max(jumpGraceTicks, 6.0D);
            }
        }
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
        double burstCapacity = packetRateBurstCapacity(ping);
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

    static double packetRateBurstCapacity(int ping) {
        return PACKET_RATE_BASE_BURST + Math.min(PACKET_RATE_MAX_PING_BURST, Math.max(0, ping) / 25.0D);
    }

    static boolean shouldCheckExploitDelta(boolean exempt, boolean staleSnapshot) {
        return !exempt && !staleSnapshot;
    }

    static double getElapsedTicks(long elapsedNanos) {
        double elapsedTicks = elapsedNanos / (double) TICK_NANOS;
        return NlacUtils.clamp(elapsedTicks, 0.2D, 40.0D);
    }

    private void registerViolation(Session session, String check, long now) {
        if (!session.active || !isEnabled()) return;
        if (isKickScheduledActive(session, now)) return;
        if (lagGuard.shouldSuppress(now)) {
            session.violationPoints = 0.0D;
            decayViolationLevel(session, now);
            return;
        }

        int updated;
        boolean shouldAlert = false;
        boolean shouldKick = false;
        Settings currentSettings = settings;

        synchronized (session.violationLock) {
            if (!session.active || !isEnabled() || isKickScheduledActive(session, now)) return;
            long last = session.lastViolationNanos;
            long cooldown = isSpeedMovementFailure(check) ? SPEED_VIOLATION_COOLDOWN_NANOS
                    : CHECK_COOLDOWN_NANOS;
            if (last != Long.MIN_VALUE && now - last < cooldown) return;
            session.lastViolationNanos = now;
            session.lastCleanDecayNanos = now;
            updated = session.violationLevel.updateAndGet(v -> Math.min(100, v + 1));
            if (updated >= currentSettings.alertViolationLevel()
                    && (session.lastAlertedViolationLevel == 0
                    || updated - session.lastAlertedViolationLevel >= ALERT_LEVEL_STEP)) {
                session.lastAlertedViolationLevel = updated;
                shouldAlert = true;
            }
            if (currentSettings.kickEnabled()
                    && updated >= currentSettings.kickViolationLevel()
                    && session.kickScheduled.compareAndSet(false, true)) {
                session.cleanSamplesAfterKick = 0;
                session.kickScheduledAtNanos.set(now);
                shouldKick = true;
            }
        }

        detections.increment();
        if (shouldAlert) {
            sendAlert(session, check, updated, currentSettings);
        }
        if (shouldKick) {
            kick(session, check, updated, currentSettings);
        }
    }

    private boolean isKickScheduledActive(Session session, long now) {
        if (!session.kickScheduled.get()) {
            return false;
        }
        long scheduledAt = session.kickScheduledAtNanos.get();
        if (scheduledAt != Long.MIN_VALUE && now - scheduledAt >= KICK_TIMEOUT_NANOS) {
            if (session.kickScheduledAtNanos.compareAndSet(scheduledAt, Long.MIN_VALUE)) {
                session.kickScheduled.set(false);
            }
            return session.kickScheduled.get();
        }
        return true;
    }

    private static void clearKickScheduled(Session session) {
        session.kickScheduledAtNanos.set(Long.MIN_VALUE);
        session.kickScheduled.set(false);
        session.cleanSamplesAfterKick = 0;
    }

    private void decayViolationLevel(Session session, long now) {
        synchronized (session.violationLock) {
            int current = session.violationLevel.get();
            if (current <= 0) {
                session.lastCleanDecayNanos = now;
                return;
            }
            if (session.lastCleanDecayNanos == Long.MIN_VALUE) {
                session.lastCleanDecayNanos = now;
                return;
            }
            long elapsed = now - session.lastCleanDecayNanos;
            int decayed = computeDecayedViolationLevel(current, elapsed, CLEAN_DECAY_INTERVAL_NANOS);
            if (decayed < current) {
                int decay = current - decayed;
                int updated = session.violationLevel.updateAndGet(v -> Math.max(0, v - decay));
                session.lastCleanDecayNanos = now - (elapsed % CLEAN_DECAY_INTERVAL_NANOS);
                if (updated < settings.alertViolationLevel()) {
                    session.lastAlertedViolationLevel = 0;
                }
            }
        }
    }

    static int computeDecayedViolationLevel(int current, long elapsedNanos, long decayIntervalNanos) {
        if (current <= 0 || decayIntervalNanos <= 0L || elapsedNanos < decayIntervalNanos) {
            return Math.max(0, current);
        }
        int decay = (int) Math.min(current, elapsedNanos / decayIntervalNanos);
        return Math.max(0, current - decay);
    }

    private void sendAlert(Session session, String check, int violationLevel, Settings currentSettings) {
        String levelText = Integer.toString(violationLevel);
        Component message = formatTemplate(currentSettings.alertTemplate(), session.name, check, levelText);
        nettyBridge.dispatchAlert(scheduler, logger, message, "Speed", session.name);
    }

    private void kick(Session session, String check, int violationLevel, Settings currentSettings) {
        if (scheduler == null) {
            clearKickScheduled(session);
            return;
        }
        String levelText = Integer.toString(violationLevel);
        Component reason = formatTemplate(currentSettings.kickTemplate(), session.name, check, levelText);
        SchedulerAdapter.TaskHandle task = scheduler.runEntityLater(session.player, () -> {
            if (!session.kickScheduled.get()) {
                return;
            }
            if (!session.player.isOnline() || !session.active || sessions.get(session.id) != session
                    || session.player.hasPermission(BYPASS_PERMISSION)) {
                clearKickScheduled(session);
                return;
            }
            Snapshot currentSnapshot = session.snapshot;
            long now = System.nanoTime();
            boolean underGrace = NlacUtils.isGraceActive(session.graceUntilNanos.get(), now)
                    || (currentSnapshot != null && currentSnapshot.graceUntilNanos() != Long.MIN_VALUE
                    && now - currentSnapshot.graceUntilNanos() < 0L);
            if (underGrace) {
                cancelPendingKickForGrace(session);
                return;
            }
            performKick(session, reason);
        }, () -> clearKickScheduled(session), 3L);
        if (task == null || task.isCancelled()) {
            synchronized (session.violationLock) {
                session.lastViolationNanos = System.nanoTime();
            }
            clearKickScheduled(session);
            logger.warning("[NLAC] Speed kick could not be scheduled for " + session.name + ".");
        }
    }

    private boolean performKick(Session session, Component reason) {
        if (!session.kickScheduled.get() || !session.active || !session.player.isOnline()
                || sessions.get(session.id) != session) {
            clearKickScheduled(session);
            return false;
        }
        boolean kicked = false;
        try {
            session.lastKickCancelled = false;
            session.player.kick(reason);
            if (!session.lastKickCancelled) {
                kicks.increment();
                kicked = true;
            }
            if (kicked) {
                if (!session.player.isOnline()) {
                    if (sessions.remove(session.id, session)) {
                        retire(session);
                    }
                } else if (scheduler != null) {
                    SchedulerAdapter.TaskHandle verifyTask = scheduler.runEntityLater(session.player, () -> {
                        if (sessions.get(session.id) != session) {
                            return;
                        }
                        if (!session.player.isOnline()) {
                            if (sessions.remove(session.id, session)) {
                                retire(session);
                            }
                        } else {
                            clearKickScheduled(session);
                        }
                    }, () -> {
                        if (sessions.remove(session.id, session)) {
                            retire(session);
                        }
                    }, KICK_VERIFY_DELAY_TICKS);
                    if (verifyTask == null || verifyTask.isCancelled()) {
                        clearKickScheduled(session);
                    }
                } else {
                    clearKickScheduled(session);
                }
            }
            return kicked;
        } catch (RuntimeException failure) {
            logger.log(Level.WARNING, "[NLAC] Speed kick failed for " + session.name, failure);
            return false;
        } finally {
            if (!kicked) {
                clearKickScheduled(session);
            }
        }
    }

    private void cancelPendingKickForCleanMovement(Session session) {
        if (!session.kickScheduled.compareAndSet(true, false)) {
            return;
        }
        session.kickScheduledAtNanos.set(Long.MIN_VALUE);
        session.cleanSamplesAfterKick = 0;
        synchronized (session.violationLock) {
            int floor = Math.max(0, settings.kickViolationLevel() - 2);
            session.violationLevel.updateAndGet(value -> Math.min(value, floor));
            session.lastAlertedViolationLevel = Math.min(session.lastAlertedViolationLevel,
                    session.violationLevel.get());
        }
    }

    private void cancelPendingKickForGrace(Session session) {
        if (session.active) {
            synchronized (session.violationLock) {
                session.lastViolationNanos = System.nanoTime();
            }
        }
        clearKickScheduled(session);
    }

    private static Component formatTemplate(Component template, String playerName, String check, String levelText) {
        return template
                .replaceText(builder -> builder.matchLiteral("{type}").replacement(check))
                .replaceText(builder -> builder.matchLiteral("{vl}").replacement(levelText))
                .replaceText(builder -> builder.matchLiteral("{player}").replacement(Component.text(playerName)));
    }

    private void setBaseline(Session session, Snapshot snapshot, double x, double y, double z,
                             boolean packetOnGround, long now,
                             double smoothedVelX, double smoothedVelZ, boolean useSmoothedVelocity) {
        double velocityTicks = session.lastPacketAtNanos == Long.MIN_VALUE
                ? 0.0D
                : getElapsedTicks(Math.max(0L, now - session.lastPacketAtNanos));
        if (session.lastPacketAtNanos == Long.MIN_VALUE) {
            session.lastVelocityX = 0.0D;
            session.lastVelocityZ = 0.0D;
            session.lastHorizontalSpeed = 0.0D;
        } else {
            double dx = x - session.lastX;
            double dz = z - session.lastZ;
            if (useSmoothedVelocity) {
                session.lastVelocityX = smoothedVelX;
                session.lastVelocityZ = smoothedVelZ;
            } else {
                session.lastVelocityX = dx / velocityTicks;
                session.lastVelocityZ = dz / velocityTicks;
            }
            session.lastHorizontalSpeed = Math.hypot(session.lastVelocityX, session.lastVelocityZ);
        }
        session.lastX = x;
        session.lastY = y;
        session.lastZ = z;
        session.lastPacketAtNanos = now;
        if (snapshot.onGround()) {
            session.packetGroundTransitions = 0;
        }
        boolean effectiveGrounded = snapshot.onGround() || (packetOnGround && session.packetGroundTransitions <= 3);
        session.lastGrounded = effectiveGrounded;
        session.lastSpecialGeometry = snapshot.specialGeometry();
        session.lastFriction = snapshot.friction();
        if (effectiveGrounded) session.airTicks = 0.0D;
    }

    private void resetPacketBaseline(Session session) {
        session.lastPacketAtNanos = Long.MIN_VALUE;
        session.lastVelocityX = 0.0D;
        session.lastVelocityZ = 0.0D;
        session.lastHorizontalSpeed = 0.0D;
        session.lastGrounded = false;
        session.lastSpecialGeometry = false;
        session.lastFriction = 0.6D;
        session.airTicks = 0.0D;
        session.packetGroundTransitions = 0;
        session.violationPoints = 0.0D;
        session.windowHead = 0;
        session.windowCount = 0;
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

    private static boolean isLegacyObfuscatedMovementPacket(Class<?> type) {
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            if (current.getSimpleName().equals("PacketPlayInFlying")) {
                return true;
            }
        }
        return false;
    }

    private static MethodHandle resolveHasPositionHandle(Class<?> type) throws IllegalAccessException {
        Method method = findNamedMethodWithReturnType(type, boolean.class, "hasPosition", "hasPos");
        if (method != null) {
            MethodHandle handle = NlacUtils.unreflectMethod(method);
            if (handle != null) {
                return handle.asType(POSITION_FLAG_TYPE);
            }
        }
        Field field = findBooleanField(type, "hasPos", "hasPosition");
        if (field != null) {
            return MethodHandles.lookup().unreflectGetter(field).asType(POSITION_FLAG_TYPE);
        }
        if (isLegacyObfuscatedMovementPacket(type)) {
            for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
                String simple = current.getSimpleName();
                if (simple.equals("PacketPlayInPosition")
                        || simple.equals("PacketPlayInPositionLook")
                        || simple.equals("Pos")
                        || simple.equals("PosRot")) {
                    return MethodHandles.dropArguments(
                            MethodHandles.constant(boolean.class, true), 0, Object.class);
                }
                if (simple.equals("PacketPlayInLook")
                        || simple.equals("Rot")
                        || simple.equals("StatusOnly")) {
                    return MethodHandles.dropArguments(
                            MethodHandles.constant(boolean.class, false), 0, Object.class);
                }
            }
        }
        return null;
    }

    private static MethodHandle resolveCoordinateHandle(Class<?> type,
                                                        String[] methodNames,
                                                        String[] fieldNames,
                                                        String[] legacyMethodNames,
                                                        String[] legacyFieldNames) throws IllegalAccessException {
        MethodHandle named = resolveCoordinateAccessor(type, methodNames, fieldNames);
        if (named != null) {
            return named;
        }
        if (isLegacyObfuscatedMovementPacket(type)) {
            return resolveCoordinateAccessor(type, legacyMethodNames, legacyFieldNames);
        }
        return null;
    }

    private static MethodHandle resolveCoordinateAccessor(Class<?> type,
                                                          String[] methodNames,
                                                          String[] fieldNames) throws IllegalAccessException {
        Method fallbackMethod = findCoordinateMethod(type, methodNames);
        if (fallbackMethod != null) {
            MethodHandle handle = NlacUtils.unreflectMethod(fallbackMethod);
            if (handle != null) {
                return handle.asType(COORDINATE_ACCESSOR_TYPE);
            }
        }
        Method getterMethod = findNamedMethodWithReturnType(type, double.class, methodNames);
        if (getterMethod != null) {
            MethodHandle handle = NlacUtils.unreflectMethod(getterMethod);
            if (handle != null) {
                MethodHandle raw = handle.asType(MethodType.methodType(double.class, Object.class));
                return MethodHandles.dropArguments(raw, 1, double.class);
            }
        }
        Field field = findDoubleField(type, fieldNames);
        if (field != null) {
            MethodHandle getter = MethodHandles.lookup().unreflectGetter(field).asType(
                    MethodType.methodType(double.class, Object.class));
            return MethodHandles.dropArguments(getter, 1, double.class);
        }
        return null;
    }

    private static Method findCoordinateMethod(Class<?> type, String... names) {
        for (String name : names) {
            Method method = findMethodWithReturnType(type, double.class, name, double.class);
            if (method != null) return method;
        }
        return null;
    }

    private static Field findDoubleField(Class<?> type, String... names) {
        for (String name : names) {
            for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
                try {
                    Field field = current.getDeclaredField(name);
                    if (field.getType() == double.class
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
            MethodHandle handle = NlacUtils.unreflectMethod(method);
            if (handle != null) {
                return handle.asType(POSITION_FLAG_TYPE);
            }
        }
        Field field = findBooleanField(type, "onGround");
        return field == null ? null : MethodHandles.lookup().unreflectGetter(field).asType(POSITION_FLAG_TYPE);
    }

    private static Field findBooleanField(Class<?> type, String... names) {
        for (String name : names) {
            for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
                try {
                    Field field = current.getDeclaredField(name);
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
        if (!isEnabled() || sessions.isEmpty()) return;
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
        EntityEquipment equipment = player.getEquipment();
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

    private static boolean isGroundSupport(Material material) {
        return material.isSolid() || isSpecialGeometry(material)
                || material == Material.SNOW || material == Material.SCAFFOLDING
                || material == Material.LILY_PAD || material == Material.MOSS_CARPET;
    }

    private static boolean isSpecialGeometry(Material material) {
        if (SPECIAL_GEOMETRY_MATERIALS.contains(material)) {
            return true;
        }
        String name = material.name();
        return name.endsWith("_SLAB") || name.endsWith("_STAIRS")
                || name.endsWith("_TRAPDOOR") || name.endsWith("_CARPET");
    }

    private static boolean isClimbingMaterial(Material mat) {
        return CLIMBABLE_MATERIALS.contains(mat);
    }

    private static boolean isSpecialMovementBlock(Material mat) {
        return SPECIAL_MOVEMENT_MATERIALS.contains(mat);
    }

    private static int getAmplifier(Player player, PotionEffectType type) {
        PotionEffect effect = player.getPotionEffect(type);
        return effect == null ? -1 : effect.getAmplifier();
    }

    static final class Session {
        private final UUID id;
        private final Player player;
        private final String name;
        private final Object moveLock = new Object();
        private final Object violationLock = new Object();
        private final AtomicBoolean kickScheduled = new AtomicBoolean();
        private final AtomicBoolean setbackScheduled = new AtomicBoolean();
        private final AtomicBoolean internalSetback = new AtomicBoolean();
        private final AtomicLong kickScheduledAtNanos = new AtomicLong(Long.MIN_VALUE);
        private final AtomicLong resetGeneration = new AtomicLong();
        private final AtomicInteger violationLevel = new AtomicInteger();
        private final AtomicInteger channelRecoveries = new AtomicInteger();
        private final ConcurrentLinkedQueue<MovementSample> pendingPackets = new ConcurrentLinkedQueue<>();
        private final AtomicInteger pendingPacketCount = new AtomicInteger();
        private final AtomicBoolean drainScheduled = new AtomicBoolean();
        private volatile boolean active = true;
        private volatile boolean lastKickCancelled;
        private volatile Snapshot snapshot;
        private final AtomicLong graceUntilNanos = new AtomicLong(NlacUtils.NO_GRACE);
        private final AtomicLong lastSnapshotRefreshRequestNanos = new AtomicLong(Long.MIN_VALUE);
        private long appliedResetGeneration;
        private int lastInspectionMode;
        private long lastPacketAtNanos = Long.MIN_VALUE;
        private long lastCleanDecayNanos = Long.MIN_VALUE;
        private long lastViolationNanos = Long.MIN_VALUE;
        private long lastPacketRateUpdateNanos = Long.MIN_VALUE;
        private double packetTokens = PACKET_RATE_BASE_BURST;
        private volatile SnapshotPosition lastSnapshotPosition;
        private double lastX;
        private double lastY;
        private double lastZ;
        private double lastVelocityX;
        private double lastVelocityZ;
        private double lastHorizontalSpeed;
        private double lastFriction = 0.6D;
        private double airTicks;
        private int packetGroundTransitions;
        private double violationPoints;
        private int lastAlertedViolationLevel;
        private int enforcementConfirmations;
        private int cleanSamplesAfterKick;
        private long firstEnforcementConfirmationNanos = Long.MIN_VALUE;
        private long lastSetbackNanos = Long.MIN_VALUE;
        private boolean hasSafePosition;
        private UUID lastSafeWorldId;
        private double lastSafeX;
        private double lastSafeY;
        private double lastSafeZ;
        private boolean lastGrounded;
        private boolean lastSpecialGeometry;
        private volatile long lastMoveEventNanos = Long.MIN_VALUE;
        private final Object graceBudgetLock = new Object();
        private long graceBudgetWindowStartNanos = Long.MIN_VALUE;
        private long graceBudgetUsedNanos;
        private final long[] windowElapsedNanos = new long[SLIDING_WINDOW_CAPACITY];
        private final double[] windowDeltaX = new double[SLIDING_WINDOW_CAPACITY];
        private final double[] windowDeltaY = new double[SLIDING_WINDOW_CAPACITY];
        private final double[] windowDeltaZ = new double[SLIDING_WINDOW_CAPACITY];
        private int windowHead;
        private int windowCount;
        private volatile UUID lastBlockWorld;
        private int lastBlockX;
        private int lastBlockY;
        private int lastBlockZ;
        private int lastBlockSurfaceY;
        private Material lastCenterSurfaceMaterial;
        private Material lastCenterBodyMaterial;
        private int lastBlockSoulSpeedLevel;
        private boolean lastBlockSoulSpeedModifier;
        private long lastBlockScanNanos = Long.MIN_VALUE;
        private long lastFullScanNanos = Long.MIN_VALUE;
        private volatile boolean lastBlockScanValid;
        private MovementProfile cachedProfile;
        private int cachedSoulSpeedLevel;
        private double cachedWalkSpeedScale = 1.0D;
        private int cachedJumpBoostAmplifier = -1;
        private volatile long profileCachedAtNanos = Long.MIN_VALUE;
        private boolean cachedSolidSupport;
        private boolean cachedSpecialGeometry;
        private boolean cachedBlockClimbing;
        private boolean cachedInSpecialBlock;
        private boolean cachedBlockInWater;
        private boolean cachedBlockInLava;
        private double cachedFriction = 0.6D;
        private double cachedSurfaceSpeedMultiplier = 1.0D;
        private boolean cachedLowCeiling;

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
                            long capturedAtNanos, long graceUntilNanos) {
        private static Snapshot inactive(long now, long graceUntil) {
            return new Snapshot(false, null, 0, false, true, false, false, false,
                    0.6D, 1.0D, 0.1D, false, 1.0D, -1, now, graceUntil);
        }
    }

    private record SnapshotPosition(UUID worldId, double x, double y, double z, long atNanos) {
    }

    private record MovementProfile(double speed, boolean soulSpeedModifier) {
    }

    private record MovementSample(boolean hasPosition, double x, double y, double z,
                                  boolean onGround, boolean hasOnGround, long atNanos) {
    }

    record PacketAccessors(MethodHandle hasPosition, MethodHandle isOnGround, MethodHandle x,
                           MethodHandle y, MethodHandle z, boolean supported) {
        private static final PacketAccessors UNSUPPORTED = new PacketAccessors(null, null, null, null, null, false);
    }

    private record Settings(boolean enabled, boolean kickEnabled, int alertViolationLevel,
                            int kickViolationLevel, boolean setbackEnabled, int setbackConfirmations,
                            long setbackWindowNanos, long setbackCooldownNanos,
                            String alertMessage, String kickMessage,
                            Component alertTemplate, Component kickTemplate) {
        private static Settings disabled() {
            return new Settings(false, false, 5, 12, true, 3,
                    SETBACK_CONFIRMATION_WINDOW_NANOS, TimeUnit.MILLISECONDS.toNanos(900L),
                    "", "", Component.empty(), Component.empty());
        }

        private static Settings load(FileConfiguration config, boolean pluginEnabled) {
            String root = "anticheat.speed.";
            boolean checkEnabled = pluginEnabled && config.getBoolean(root + "enabled", true);
            boolean kickEnabled = config.getBoolean(root + "kick.enabled", false);
            boolean setbackEnabled = config.getBoolean(root + "setback.enabled", true);
            int setbackConfirmations = NlacUtils.clampInt(config.getInt(root + "setback.confirmations", 3), 2, 10);
            long setbackWindowNanos = TimeUnit.MILLISECONDS.toNanos(
                    NlacUtils.clampInt(config.getInt(root + "setback.window-ms", 1800), 500, 5000));
            long setbackCooldownNanos = TimeUnit.MILLISECONDS.toNanos(
                    NlacUtils.clampInt(config.getInt(root + "setback.cooldown-ms", 450), 250, 5000));
            int alertViolationLevel = NlacUtils.clampInt(config.getInt(root + "alert-vl", 5), 1, 100);
            int kickViolationLevel = NlacUtils.clampInt(config.getInt(root + "kick.vl", 12),
                    Math.min(100, alertViolationLevel + 1), 100);
            String alertMessage = text(config.getString(root + "messages.alert"),
                    "&8[&cNLAC&8] &e{player} &7failed Speed check &8(&c{type}&8) &7| &eVL: {vl}");
            String kickMessage = text(config.getString(root + "messages.kick"),
                    "&c[NLAC] Speed detected.");
            Component alertTemplate = AdventureText.deserialize(alertMessage);
            Component kickTemplate = AdventureText.deserialize(kickMessage);
            return new Settings(checkEnabled, kickEnabled, alertViolationLevel, kickViolationLevel,
                    setbackEnabled, setbackConfirmations, setbackWindowNanos, setbackCooldownNanos,
                    alertMessage, kickMessage, alertTemplate, kickTemplate);
        }

        private static String text(String value, String fallback) {
            return value == null || value.isBlank() ? fallback : value;
        }
    }
}