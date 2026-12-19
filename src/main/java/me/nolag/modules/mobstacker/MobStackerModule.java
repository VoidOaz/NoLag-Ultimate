package me.nolag.modules.mobstacker;

import me.nolag.NoLag;
import me.nolag.platform.SchedulerAdapter.TaskHandle;
import me.nolag.text.AdventureText;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.AbstractHorse;
import org.bukkit.entity.AbstractVillager;
import org.bukkit.entity.Ageable;
import org.bukkit.entity.Allay;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Boss;
import org.bukkit.entity.Breedable;
import org.bukkit.entity.Chicken;
import org.bukkit.entity.Cow;
import org.bukkit.entity.Creeper;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Mob;
import org.bukkit.entity.NPC;
import org.bukkit.entity.Pig;
import org.bukkit.entity.Player;
import org.bukkit.entity.Sheep;
import org.bukkit.entity.Slime;
import org.bukkit.entity.Tameable;
import org.bukkit.entity.Zombie;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

public final class MobStackerModule implements Listener {

    private static final long PAUSE_RETRY_TICKS = 40L;
    private static final long SLICE_YIELD_TICKS = 2L;
    private static final long CHUNK_SNAPSHOT_TTL_NANOS = 30_000_000_000L;
    private static final EquipmentSlot[] PROTECTED_EQUIPMENT_SLOTS = {
            EquipmentSlot.HEAD,
            EquipmentSlot.CHEST,
            EquipmentSlot.LEGS,
            EquipmentSlot.FEET,
            EquipmentSlot.OFF_HAND
    };
    private static final Attribute[] SNAPSHOT_ATTRIBUTES = resolveSnapshotAttributes();

    private final NoLag plugin;
    private final NamespacedKey stackAmountKey;
    private final NamespacedKey originalNameKey;
    private final NamespacedKey originalNameVisibleKey;
    private final NamespacedKey stackExemptKey;

    private TaskHandle scanTask;
    private volatile boolean enabled;
    private volatile int maxStackSize = 50;
    private volatile int minMobsToStack = 8;
    private volatile double radius = 5.0D;
    private volatile int checkIntervalMinutes = 3;
    private volatile long sliceBudgetNanos = 1_000_000L;

    private int worldCursorIndex;
    private int chunkCursorIndex;
    private int entityCursorOffset;
    private UUID cachedWorldId;
    private long[] cachedWorldChunkKeys;
    private long cachedWorldSnapshotNanos;
    private UUID activeChunkWorldId;
    private int activeChunkX = Integer.MIN_VALUE;
    private int activeChunkZ = Integer.MIN_VALUE;
    private List<LivingEntity> activeChunkCandidates;
    private Map<EntityType, List<LivingEntity>> activeChunkPeers;
    private final Set<UUID> activeChunkMergedIds = new HashSet<>();

    private final AtomicLong totalMergedMobs = new AtomicLong();

    public MobStackerModule(NoLag plugin) {
        this.plugin = plugin;
        this.stackAmountKey = new NamespacedKey(plugin, "mob_stack_amount");
        this.originalNameKey = new NamespacedKey(plugin, "mob_original_name");
        this.originalNameVisibleKey = new NamespacedKey(plugin, "mob_original_name_visible");
        this.stackExemptKey = new NamespacedKey(plugin, "mob_stack_exempt");
        loadConfiguration();
    }

    private void loadConfiguration() {
        var config = plugin.getConfig();
        boolean configuredEnabled = config.getBoolean("features.mob-stacker.enabled", false);
        boolean folia = plugin.getSchedulerAdapter() != null && plugin.getSchedulerAdapter().isFolia();
        enabled = configuredEnabled && !folia;
        if (configuredEnabled && folia) {
            plugin.getLogger().warning("[MobStacker] Disabled on Folia: chunk discovery currently reads loaded chunks "
                    + "from the global region. Re-enable only after a region-owned chunk index is implemented.");
        }
        maxStackSize = clampInt(config.getInt("features.mob-stacker.max-stack-size", 50), 2, 1000);
        minMobsToStack = clampInt(config.getInt("features.mob-stacker.min-mobs-to-stack", 8), 2, maxStackSize);
        radius = clampDouble(config.getDouble("features.mob-stacker.radius", 5.0D), 5.0D, 1.0D, 32.0D);
        checkIntervalMinutes = clampInt(config.getInt("features.mob-stacker.check-interval", 3), 1, 60);
        sliceBudgetNanos = 1_000_000L;
    }

    public synchronized void startTask() {
        cancelScanTask();
        if (!enabled || !plugin.isEnabled()) {
            return;
        }
        scheduleNextScan(Math.max(20L, checkIntervalMinutes * 60L * 20L));
    }

    public synchronized void reload() {
        cancelScanTask();
        resetScanCursors();
        loadConfiguration();
        if (!enabled) {
            return;
        }
        if (plugin.isEnabled()) {
            scheduleNextScan(20L);
        }
    }

    public synchronized void stop() {
        enabled = false;
        cancelScanTask();
        resetScanCursors();
    }

    private void resetScanCursors() {
        worldCursorIndex = 0;
        chunkCursorIndex = 0;
        entityCursorOffset = 0;
        clearChunkSnapshot();
    }

    private void clearChunkSnapshot() {
        cachedWorldId = null;
        cachedWorldChunkKeys = null;
        cachedWorldSnapshotNanos = 0L;
        clearActiveChunkSnapshot();
    }

    private void clearActiveChunkSnapshot() {
        activeChunkWorldId = null;
        activeChunkX = Integer.MIN_VALUE;
        activeChunkZ = Integer.MIN_VALUE;
        activeChunkCandidates = null;
        activeChunkPeers = null;
        activeChunkMergedIds.clear();
    }

    private long[] getLoadedChunkKeysCached(World world, long nowNanos) {
        UUID worldId = world.getUID();
        if (cachedWorldChunkKeys == null
                || !worldId.equals(cachedWorldId)
                || nowNanos - cachedWorldSnapshotNanos >= CHUNK_SNAPSHOT_TTL_NANOS
                || nowNanos < cachedWorldSnapshotNanos) {
            cachedWorldId = worldId;
            cachedWorldChunkKeys = toPackedChunkKeys(world.getLoadedChunks());
            cachedWorldSnapshotNanos = nowNanos;
            if (chunkCursorIndex > cachedWorldChunkKeys.length) {
                chunkCursorIndex = cachedWorldChunkKeys.length;
            }
        }
        return cachedWorldChunkKeys;
    }

    static long[] toPackedChunkKeys(Chunk[] chunks) {
        if (chunks == null || chunks.length == 0) {
            return new long[0];
        }
        long[] keys = new long[chunks.length];
        for (int i = 0; i < chunks.length; i++) {
            Chunk chunk = chunks[i];
            keys[i] = packChunkKey(chunk.getX(), chunk.getZ());
        }
        return keys;
    }

    static long packChunkKey(int chunkX, int chunkZ) {
        return (((long) chunkX) << 32) | (chunkZ & 0xFFFFFFFFL);
    }

    static int unpackChunkX(long packedKey) {
        return (int) (packedKey >> 32);
    }

    static int unpackChunkZ(long packedKey) {
        return (int) packedKey;
    }

    private synchronized void cancelScanTask() {
        if (scanTask != null) {
            scanTask.cancel();
            scanTask = null;
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public long getTotalMergedMobs() {
        return totalMergedMobs.get();
    }

    private synchronized void scheduleNextScan(long delayTicks) {
        if (!enabled || !plugin.isEnabled()) {
            return;
        }
        cancelScanTask();
        long delay = Math.max(1L, delayTicks);
        scanTask = plugin.getSchedulerAdapter().runGlobalLater(this::runScanCycle, delay);
    }

    private void runScanCycle() {
        if (!enabled || !plugin.isEnabled()) {
            return;
        }
        if (shouldPauseStackingWork()) {
            scheduleNextScan(PAUSE_RETRY_TICKS);
            return;
        }

        long started = System.nanoTime();
        List<World> worlds = Bukkit.getWorlds();
        if (worlds.isEmpty()) {
            scheduleNextScan(Math.max(20L, checkIntervalMinutes * 60L * 20L));
            return;
        }

        boolean hasMoreWork = false;
        while (worldCursorIndex < worlds.size()) {
            World world = worlds.get(worldCursorIndex);
            long[] chunkKeys = getLoadedChunkKeysCached(world, started);
            while (chunkCursorIndex < chunkKeys.length) {
                long packedKey = chunkKeys[chunkCursorIndex];
                int chunkX = unpackChunkX(packedKey);
                int chunkZ = unpackChunkZ(packedKey);
                if (world.isChunkLoaded(chunkX, chunkZ)) {
                    Chunk chunk = world.getChunkAt(chunkX, chunkZ);
                    if (chunk.isEntitiesLoaded()) {
                        boolean finishedChunk = processChunkEntities(chunk, started);
                        if (!finishedChunk) {
                            hasMoreWork = true;
                            break;
                        }
                    } else {
                        clearActiveChunkSnapshot();
                    }
                } else {
                    clearActiveChunkSnapshot();
                }
                chunkCursorIndex++;
                entityCursorOffset = 0;
                clearActiveChunkSnapshot();
                if (System.nanoTime() - started >= sliceBudgetNanos) {
                    break;
                }
            }

            if (hasMoreWork) {
                break;
            }
            ScanCursorStep step = advanceCursorAfterSlice(
                    worldCursorIndex, chunkCursorIndex, chunkKeys.length, worlds.size(),
                    System.nanoTime() - started >= sliceBudgetNanos);
            if (step.finishedWorld()) {
                worldCursorIndex = step.nextWorldCursor();
                chunkCursorIndex = 0;
                entityCursorOffset = 0;
                clearChunkSnapshot();
            }
            if (step.shouldPauseSlice()) {
                hasMoreWork = step.hasMoreWork();
                break;
            }
        }

        if (!hasMoreWork) {
            resetScanCursors();
        }

        long nextDelay = hasMoreWork
                ? SLICE_YIELD_TICKS
                : Math.max(20L, checkIntervalMinutes * 60L * 20L);
        scheduleNextScan(nextDelay);
    }

    static ScanCursorStep advanceCursorAfterSlice(int worldCursor, int chunkCursor, int chunkCount,
                                                    int worldCount, boolean budgetExceeded) {
        if (chunkCursor < chunkCount) {
            return new ScanCursorStep(worldCursor, false, true, true);
        }
        int nextWorld = worldCursor + 1;
        if (nextWorld >= worldCount) {
            return new ScanCursorStep(nextWorld, true, false, true);
        }
        return new ScanCursorStep(nextWorld, true, budgetExceeded, budgetExceeded);
    }

    record ScanCursorStep(int nextWorldCursor, boolean finishedWorld, boolean hasMoreWork, boolean shouldPauseSlice) {
    }

    private boolean processChunkEntities(Chunk chunk, long sliceStartNanos) {
        UUID worldId = chunk.getWorld().getUID();
        int chunkX = chunk.getX();
        int chunkZ = chunk.getZ();
        boolean sameSnapshot = activeChunkCandidates != null
                && worldId.equals(activeChunkWorldId)
                && chunkX == activeChunkX
                && chunkZ == activeChunkZ;

        if (!sameSnapshot || entityCursorOffset <= 0) {
            clearActiveChunkSnapshot();
            Entity[] rawEntities = chunk.getEntities();
            if (rawEntities.length < minMobsToStack) {
                entityCursorOffset = 0;
                return true;
            }
            List<LivingEntity> candidates = new ArrayList<>();
            Map<EntityType, List<LivingEntity>> candidatesByType = new EnumMap<>(EntityType.class);
            for (Entity entity : rawEntities) {
                if (entity instanceof LivingEntity living && isStackCandidate(living)) {
                    candidates.add(living);
                    candidatesByType.computeIfAbsent(living.getType(), unused -> new ArrayList<>()).add(living);
                }
            }
            if (candidates.size() < 2) {
                entityCursorOffset = 0;
                return true;
            }
            activeChunkWorldId = worldId;
            activeChunkX = chunkX;
            activeChunkZ = chunkZ;
            activeChunkCandidates = candidates;
            activeChunkPeers = candidatesByType;
            entityCursorOffset = 0;
        }

        List<LivingEntity> candidates = activeChunkCandidates;
        Map<EntityType, List<LivingEntity>> candidatesByType = activeChunkPeers;
        int total = candidates.size();
        int index = Math.max(0, entityCursorOffset);
        if (index >= total) {
            clearActiveChunkSnapshot();
            entityCursorOffset = 0;
            return true;
        }

        int inspected = 0;
        double radiusSq = radius * radius;
        Location reusableOrigin = new Location(null, 0.0D, 0.0D, 0.0D);
        Location reusableOther = new Location(null, 0.0D, 0.0D, 0.0D);

        while (index < total) {
            if (inspected > 0 && (System.nanoTime() - sliceStartNanos) >= sliceBudgetNanos) {
                entityCursorOffset = index;
                return false;
            }
            LivingEntity primary = candidates.get(index);
            if (!primary.isValid() || primary.isDead()
                    || activeChunkMergedIds.contains(primary.getUniqueId())) {
                index++;
                continue;
            }
            inspected++;

            List<LivingEntity> typePeers = candidatesByType.get(primary.getType());
            if (typePeers == null || typePeers.size() < 2) {
                index++;
                continue;
            }

            int currentAmount = getStackAmount(primary);
            if (currentAmount >= maxStackSize) {
                index++;
                continue;
            }

            Location origin = primary.getLocation(reusableOrigin);
            if (origin.getWorld() == null) {
                index++;
                continue;
            }
            List<MergeTarget> compatible = new ArrayList<>();
            int clusterTotal = currentAmount;
            boolean budgetExceeded = false;
            int peerChecks = 0;
            String primaryOriginalName =
                    primary.getPersistentDataContainer().get(originalNameKey, PersistentDataType.STRING);

            for (LivingEntity other : typePeers) {
                if (other == primary || !other.isValid() || other.isDead()
                        || activeChunkMergedIds.contains(other.getUniqueId())) {
                    continue;
                }
                if (inspected > 1 && (peerChecks & 15) == 0
                        && (System.nanoTime() - sliceStartNanos) >= sliceBudgetNanos) {
                    budgetExceeded = true;
                    break;
                }
                peerChecks++;
                if (!canStackTogether(primary, primaryOriginalName, other)) {
                    continue;
                }
                Location otherLoc = other.getLocation(reusableOther);
                if (otherLoc.getWorld() == origin.getWorld()
                        && otherLoc.distanceSquared(origin) <= radiusSq) {
                    int otherAmount = getStackAmount(other);
                    if (clusterTotal + otherAmount <= maxStackSize) {
                        compatible.add(new MergeTarget(other, otherAmount));
                        clusterTotal += otherAmount;
                        if (clusterTotal >= maxStackSize) {
                            break;
                        }
                    }
                }
            }

            if (clusterTotal >= minMobsToStack && !compatible.isEmpty()) {
                captureOriginalNameIfAbsent(primary);
                for (MergeTarget target : compatible) {
                    LivingEntity other = target.entity();
                    int otherAmount = target.amount();
                    currentAmount = MobStackAmount.normalize(currentAmount + otherAmount);
                    activeChunkMergedIds.add(other.getUniqueId());
                    other.remove();
                    totalMergedMobs.addAndGet(otherAmount);
                }
                applyStackMetadata(primary, currentAmount);
            }

            index++;
            if (budgetExceeded) {
                entityCursorOffset = index;
                return false;
            }
        }

        clearActiveChunkSnapshot();
        entityCursorOffset = 0;
        return true;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlayerInteractEntity(PlayerInteractEntityEvent event) {
        if (!enabled || !(event.getRightClicked() instanceof LivingEntity entity)
                || entity instanceof Player || entity instanceof ArmorStand
                || entity instanceof Boss || entity instanceof NPC
                || isExcludedComplexMobType(entity.getType())) {
            return;
        }
        Player player = event.getPlayer();
        EquipmentSlot hand = event.getHand();
        ItemStack used = hand == EquipmentSlot.OFF_HAND
                ? player.getInventory().getItemInOffHand()
                : player.getInventory().getItemInMainHand();
        if (used.getType() != Material.NAME_TAG) {
            return;
        }
        ItemMeta meta = used.getItemMeta();
        if (meta == null || !meta.hasDisplayName()) {
            return;
        }

        Component tagName = meta.displayName();
        if (tagName == null) {
            return;
        }

        int stackAmount = getStackAmount(entity);
        if (stackAmount <= 1) {
            return;
        }

        PersistentDataContainer pdc = entity.getPersistentDataContainer();
        event.setCancelled(true);

        int remaining = MobStackAmount.normalize(stackAmount - 1);
        Location loc = entity.getLocation();
        String originalName = pdc.get(originalNameKey, PersistentDataType.STRING);
        boolean originalVisible = pdc.getOrDefault(originalNameVisibleKey, PersistentDataType.BYTE, (byte) 0) == 1;
        MobSnapshot splitSnapshot = createSnapshot(entity, originalName, originalVisible);
        if (!shouldApplyNametagSplitChanges(
                spawnSplitReplacement(entity, loc, remaining, splitSnapshot, false))) {
            return;
        }
        applyStackExemptAndName(entity, tagName);
        entity.setRemoveWhenFarAway(false);
        consumeNameTag(player, hand, used);
    }

    private static void consumeNameTag(Player player, EquipmentSlot hand, ItemStack used) {
        if (player.getGameMode() == GameMode.CREATIVE) {
            return;
        }
        int amount = used.getAmount();
        ItemStack updated;
        if (amount > 1) {
            updated = used.clone();
            updated.setAmount(amount - 1);
        } else {
            updated = null;
        }
        if (hand == EquipmentSlot.OFF_HAND) {
            player.getInventory().setItemInOffHand(updated);
        } else {
            player.getInventory().setItemInMainHand(updated);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityDeath(EntityDeathEvent event) {
        LivingEntity dead = event.getEntity();
        int stackAmount = getStackAmount(dead);
        if (stackAmount <= 1) {
            return;
        }

        int remaining = MobStackAmount.normalize(stackAmount - 1);
        PersistentDataContainer pdc = dead.getPersistentDataContainer();
        String originalName = pdc.get(originalNameKey, PersistentDataType.STRING);
        byte visibleByte = pdc.getOrDefault(originalNameVisibleKey, PersistentDataType.BYTE, (byte) 0);
        boolean originalVisible = visibleByte == 1;

        pdc.remove(stackAmountKey);
        MobSnapshot snapshot = createSnapshot(dead, originalName, originalVisible);
        Location spawnLoc = dead.getLocation();
        spawnSplitReplacement(dead, spawnLoc, remaining, snapshot, true);
    }

    private boolean spawnSplitReplacement(LivingEntity source, Location loc, int remaining,
                                          MobSnapshot snapshot, boolean compensateOnFailure) {
        if (loc.getWorld() == null || remaining < 1) {
            return false;
        }
        World world = loc.getWorld();
        EntityType type = source.getType();
        Class<? extends Entity> entityClass = type.getEntityClass();
        if (entityClass == null) {
            plugin.getLogger().warning("[MobStacker] Cannot spawn split replacement for " + type
                    + " (remaining=" + remaining + "): entity class is unavailable.");
            if (compensateOnFailure) {
                compensateFailedSplit(source, loc, remaining, snapshot);
            }
            return false;
        }
        Entity spawned;
        try {
            spawned = world.spawn(loc, entityClass, CreatureSpawnEvent.SpawnReason.CUSTOM, created -> { });
        } catch (RuntimeException ex) {
            plugin.getLogger().warning("[MobStacker] Split spawn threw for " + type
                    + " (remaining=" + remaining + ") at " + formatLocation(loc) + ": " + ex.getMessage());
            if (compensateOnFailure) {
                compensateFailedSplit(source, loc, remaining, snapshot);
            }
            return false;
        }
        if (spawned == null || !spawned.isValid() || spawned.isDead()) {
            plugin.getLogger().warning("[MobStacker] Split spawn failed for " + type
                    + " (remaining=" + remaining + ") at " + formatLocation(loc) + ".");
            if (spawned != null) {
                spawned.remove();
            }
            if (compensateOnFailure) {
                compensateFailedSplit(source, loc, remaining, snapshot);
            }
            return false;
        }
        if (!(spawned instanceof LivingEntity replacement)) {
            plugin.getLogger().warning("[MobStacker] Split spawn returned non-living entity "
                    + spawned.getType() + " for " + type + " (remaining=" + remaining + ") at "
                    + formatLocation(loc) + ".");
            spawned.remove();
            if (compensateOnFailure) {
                compensateFailedSplit(source, loc, remaining, snapshot);
            }
            return false;
        }

        if (!replacement.getPassengers().isEmpty()) {
            replacement.eject();
        }
        EntityEquipment replacementEquipment = replacement.getEquipment();
        if (replacementEquipment != null) {
            replacementEquipment.clear();
        }

        snapshot.apply(replacement);
        if (remaining > 1) {
            PersistentDataContainer pdc = replacement.getPersistentDataContainer();
            if (snapshot.originalName != null) {
                pdc.set(originalNameKey, PersistentDataType.STRING, snapshot.originalName);
                pdc.set(originalNameVisibleKey, PersistentDataType.BYTE, (byte) (snapshot.originalNameVisible ? 1 : 0));
            }
            applyStackMetadata(replacement, remaining);
        } else {
            clearStackMetadata(replacement);
        }
        return true;
    }

    private void compensateFailedSplit(LivingEntity source, Location loc, int remaining, MobSnapshot snapshot) {
        World world = loc.getWorld();
        if (world == null || remaining < 1) {
            return;
        }
        int unplaced = remaining;
        double searchRadius = Math.max(4.0D, radius);
        for (Entity nearby : world.getNearbyEntities(loc, searchRadius, searchRadius, searchRadius)) {
            if (!(nearby instanceof LivingEntity candidate) || candidate.equals(source)) {
                continue;
            }
            if (!isStackCandidate(candidate) || !canStackTogether(source, snapshot.originalName, candidate)) {
                continue;
            }
            int currentAmount = getStackAmount(candidate);
            int transfer = computeCompensationTransfer(unplaced, currentAmount, maxStackSize);
            if (transfer <= 0) {
                continue;
            }
            captureOriginalNameIfAbsent(candidate);
            applyStackMetadata(candidate, currentAmount + transfer);
            unplaced -= transfer;
            if (unplaced <= 0) {
                return;
            }
        }
        if (unplaced > 0) {
            plugin.getLogger().warning("[MobStacker] Could not preserve " + unplaced + " remaining "
                    + source.getType() + " stack member(s) after split spawn failed at " + formatLocation(loc) + ".");
        }
    }

    static int computeCompensationTransfer(int remaining, int currentTargetAmount, int maxStackSize) {
        if (remaining <= 0 || maxStackSize <= currentTargetAmount) {
            return 0;
        }
        return Math.min(remaining, maxStackSize - currentTargetAmount);
    }

    static boolean shouldApplyNametagSplitChanges(boolean replacementSpawned) {
        return replacementSpawned;
    }

    private static String formatLocation(Location loc) {
        if (loc == null || loc.getWorld() == null) {
            return "unknown";
        }
        return loc.getWorld().getName() + "(" + loc.getBlockX() + "," + loc.getBlockY() + "," + loc.getBlockZ() + ")";
    }

    private void applyStackExemptAndName(LivingEntity entity, Component customName) {
        PersistentDataContainer pdc = entity.getPersistentDataContainer();
        pdc.remove(stackAmountKey);
        pdc.set(stackExemptKey, PersistentDataType.BYTE, (byte) 1);
        pdc.set(originalNameKey, PersistentDataType.STRING, MobSnapshot.serializeName(customName));
        pdc.set(originalNameVisibleKey, PersistentDataType.BYTE, (byte) 1);
        entity.customName(customName);
        entity.setCustomNameVisible(true);
    }

    private MobSnapshot createSnapshot(LivingEntity source, String originalName, boolean originalVisible) {
        Map<Attribute, AttributeSnapshot> attrs = null;
        for (Attribute attr : SNAPSHOT_ATTRIBUTES) {
            var inst = source.getAttribute(attr);
            if (inst == null) {
                continue;
            }
            var modifiers = inst.getModifiers();
            double baseValue = inst.getBaseValue();
            boolean hasModifiers = !modifiers.isEmpty();
            boolean nonDefaultBase = Math.abs(baseValue - inst.getDefaultValue()) > 1.0E-6D;
            if (!hasModifiers && !nonDefaultBase) {
                continue;
            }
            if (attrs == null) {
                attrs = new HashMap<>(4);
            }
            attrs.put(attr, new AttributeSnapshot(baseValue, hasModifiers ? Set.copyOf(modifiers) : Set.of()));
        }
        double maxHealth = MobSnapshot.resolveMaxHealth(source);
        return new MobSnapshot(source, attrs == null ? Map.of() : attrs, maxHealth, originalName, originalVisible);
    }

    private static Attribute[] resolveSnapshotAttributes() {
        List<Attribute> attrs = new ArrayList<>();
        try {
            for (Attribute attr : org.bukkit.Registry.ATTRIBUTE) {
                attrs.add(attr);
            }
        } catch (RuntimeException | LinkageError ignored) {
        }
        return attrs.toArray(Attribute[]::new);
    }

    private void captureOriginalNameIfAbsent(LivingEntity entity) {
        PersistentDataContainer pdc = entity.getPersistentDataContainer();
        if (pdc.has(stackAmountKey, PersistentDataType.INTEGER)) {
            return;
        }
        Component existing = entity.customName();
        if (existing != null) {
            pdc.set(originalNameKey, PersistentDataType.STRING, MobSnapshot.serializeName(existing));
        } else {
            pdc.remove(originalNameKey);
        }
        pdc.set(originalNameVisibleKey, PersistentDataType.BYTE, (byte) (entity.isCustomNameVisible() ? 1 : 0));
    }

    private void applyStackMetadata(LivingEntity entity, int amount) {
        int normalized = MobStackAmount.normalize(amount);
        entity.getPersistentDataContainer().set(stackAmountKey, PersistentDataType.INTEGER, normalized);
        String label = formatMobType(entity.getType());
        entity.customName(AdventureText.deserialize("&e" + label + " &8[&6x" + normalized + "&8]"));
        entity.setCustomNameVisible(true);
    }

    private void clearStackMetadata(LivingEntity entity) {
        entity.getPersistentDataContainer().remove(stackAmountKey);
    }

    private int getStackAmount(LivingEntity entity) {
        Integer raw = entity.getPersistentDataContainer().get(stackAmountKey, PersistentDataType.INTEGER);
        return raw == null || raw < 1 ? 1 : MobStackAmount.normalize(raw);
    }

    private boolean isStackCandidate(LivingEntity entity) {
        if (!entity.isValid() || entity.isDead()) {
            return false;
        }
        if (entity instanceof Player || entity instanceof ArmorStand || entity instanceof Boss
                || entity instanceof NPC || entity instanceof AbstractVillager
                || entity instanceof AbstractHorse || entity instanceof Allay) {
            return false;
        }
        if (isExcludedComplexMobType(entity.getType())) {
            return false;
        }
        if (!(entity instanceof Mob mob) || !mob.hasAI()) {
            return false;
        }
        if (entity instanceof Tameable tameable && tameable.isTamed()) {
            return false;
        }
        if (mob.isLeashed() || !entity.getPassengers().isEmpty() || entity.isInsideVehicle()) {
            return false;
        }
        if (hasProtectedEquipment(entity)) {
            return false;
        }
        PersistentDataContainer pdc = entity.getPersistentDataContainer();
        if (pdc.has(stackExemptKey, PersistentDataType.BYTE)) {
            return false;
        }
        if (hasForeignPersistentData(pdc, stackAmountKey, originalNameKey, originalNameVisibleKey)) {
            return false;
        }
        boolean alreadyStacked = pdc.has(stackAmountKey, PersistentDataType.INTEGER);
        return alreadyStacked || entity.customName() == null;
    }

    static boolean hasForeignPersistentData(PersistentDataContainer pdc,
                                            NamespacedKey stackAmountKey,
                                            NamespacedKey originalNameKey,
                                            NamespacedKey originalNameVisibleKey) {
        if (pdc.isEmpty()) {
            return false;
        }
        for (NamespacedKey key : pdc.getKeys()) {
            if (!key.equals(stackAmountKey)
                    && !key.equals(originalNameKey)
                    && !key.equals(originalNameVisibleKey)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isExcludedComplexMobType(EntityType type) {
        return switch (type) {
            case VILLAGER,
                 ZOMBIE_VILLAGER,
                 WANDERING_TRADER,
                 AXOLOTL,
                 FROG,
                 FOX,
                 CAT,
                 PARROT,
                 WOLF,
                 PANDA,
                 RABBIT,
                 TROPICAL_FISH,
                 MOOSHROOM,
                 GOAT,
                 SNIFFER,
                 ARMADILLO,
                 BEE,
                 SHULKER,
                 LLAMA,
                 TRADER_LLAMA,
                 HORSE,
                 DONKEY,
                 MULE,
                 SKELETON_HORSE,
                 ZOMBIE_HORSE,
                 CAMEL,
                 ALLAY -> true;
            default -> false;
        };
    }

    private static boolean hasProtectedEquipment(LivingEntity entity) {
        EntityEquipment equipment = entity.getEquipment();
        if (equipment == null) {
            return false;
        }
        for (EquipmentSlot slot : PROTECTED_EQUIPMENT_SLOTS) {
            ItemStack item = equipment.getItem(slot);
            if (!item.getType().isAir() || equipment.getDropChance(slot) >= 0.99F) {
                return true;
            }
        }
        ItemStack mainHand = equipment.getItemInMainHand();
        if (!mainHand.getType().isAir()) {
            return equipment.getDropChance(EquipmentSlot.HAND) >= 0.99F || mainHand.hasItemMeta();
        }
        return false;
    }

    private boolean canStackTogether(LivingEntity primary, LivingEntity other) {
        return canStackTogether(primary,
                primary.getPersistentDataContainer().get(originalNameKey, PersistentDataType.STRING),
                other);
    }

    private boolean canStackTogether(LivingEntity primary, String primaryOriginalName, LivingEntity other) {
        if (primary.getType() != other.getType()) {
            return false;
        }
        if (primary instanceof Zombie a && other instanceof Zombie b && a.isBaby() != b.isBaby()) {
            return false;
        }
        if (primary instanceof Breedable a && other instanceof Breedable b && a.isAdult() != b.isAdult()) {
            return false;
        }
        if (primary instanceof Ageable a && other instanceof Ageable b && (a.getAge() < 0) != (b.getAge() < 0)) {
            return false;
        }
        if (primary instanceof Sheep a && other instanceof Sheep b
                && (a.getColor() != b.getColor() || a.isSheared() != b.isSheared())) {
            return false;
        }
        if (primary instanceof Slime a && other instanceof Slime b && a.getSize() != b.getSize()) {
            return false;
        }
        if (primary instanceof Creeper a && other instanceof Creeper b && a.isPowered() != b.isPowered()) {
            return false;
        }
        if (primary instanceof Chicken a && other instanceof Chicken b
                && !Objects.equals(a.getVariant(), b.getVariant())) {
            return false;
        }
        if (primary instanceof Cow a && other instanceof Cow b
                && !Objects.equals(a.getVariant(), b.getVariant())) {
            return false;
        }
        if (primary instanceof Pig a && other instanceof Pig b
                && !Objects.equals(a.getVariant(), b.getVariant())) {
            return false;
        }
        String bOrig = other.getPersistentDataContainer().get(originalNameKey, PersistentDataType.STRING);
        return Objects.equals(primaryOriginalName, bOrig);
    }

    private boolean shouldPauseStackingWork() {
        return plugin.getWorldModule() != null && plugin.getWorldModule().shouldPauseBackgroundWork();
    }

    private static String formatMobType(EntityType type) {
        String raw = type.name().toLowerCase(Locale.ROOT).replace('_', ' ');
        StringBuilder out = new StringBuilder(raw.length());
        boolean upper = true;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == ' ') {
                upper = true;
                out.append(' ');
            } else if (upper) {
                out.append(Character.toUpperCase(c));
                upper = false;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static double clampDouble(double value, double fallback, double min, double max) {
        if (!Double.isFinite(value)) {
            value = fallback;
        }
        return Math.max(min, Math.min(max, value));
    }

    private record MergeTarget(LivingEntity entity, int amount) {
    }
}
