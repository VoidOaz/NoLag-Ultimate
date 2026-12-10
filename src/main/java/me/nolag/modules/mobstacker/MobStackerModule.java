package me.nolag.modules.mobstacker;

import me.nolag.NoLag;
import me.nolag.platform.SchedulerAdapter.TaskHandle;
import me.nolag.text.AdventureText;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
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
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

public final class MobStackerModule implements Listener {

    private static final long PAUSE_RETRY_TICKS = 40L;
    private static final long SLICE_YIELD_TICKS = 2L;
    private static final EquipmentSlot[] PROTECTED_EQUIPMENT_SLOTS = {
            EquipmentSlot.HEAD,
            EquipmentSlot.CHEST,
            EquipmentSlot.LEGS,
            EquipmentSlot.FEET,
            EquipmentSlot.OFF_HAND
    };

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

    private int worldCursorIndex = 0;
    private int chunkCursorIndex = 0;
    private int entityCursorOffset = 0;
    private UUID cachedWorldId;
    private Chunk[] cachedWorldChunks;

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
        double budgetMs = clampDouble(config.getDouble("features.mob-stacker.slice-budget-ms", 1.0D), 1.0D, 0.25D, 4.0D);
        sliceBudgetNanos = Math.max(250_000L, Math.round(budgetMs * 1_000_000.0D));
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
        cachedWorldChunks = null;
    }

    private Chunk[] getLoadedChunksCached(World world) {
        UUID worldId = world.getUID();
        if (cachedWorldChunks == null || !worldId.equals(cachedWorldId)) {
            cachedWorldId = worldId;
            cachedWorldChunks = world.getLoadedChunks();
        }
        return cachedWorldChunks;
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
            if (world == null) {
                worldCursorIndex++;
                chunkCursorIndex = 0;
                entityCursorOffset = 0;
                clearChunkSnapshot();
                continue;
            }

            Chunk[] chunks = getLoadedChunksCached(world);
            while (chunkCursorIndex < chunks.length) {
                Chunk chunk = chunks[chunkCursorIndex];
                if (chunk != null && chunk.isLoaded()) {
                    boolean finishedChunk = processChunkEntities(chunk, started);
                    if (!finishedChunk) {
                        hasMoreWork = true;
                        break;
                    }
                }
                chunkCursorIndex++;
                entityCursorOffset = 0;
                if (System.nanoTime() - started >= sliceBudgetNanos) {
                    hasMoreWork = chunkCursorIndex < chunks.length || worldCursorIndex + 1 < worlds.size();
                    break;
                }
            }

            if (hasMoreWork || System.nanoTime() - started >= sliceBudgetNanos) {
                if (chunkCursorIndex < chunks.length || worldCursorIndex + 1 < worlds.size()) {
                    hasMoreWork = true;
                }
                break;
            }
            worldCursorIndex++;
            chunkCursorIndex = 0;
            entityCursorOffset = 0;
            clearChunkSnapshot();
        }

        if (!hasMoreWork && worldCursorIndex >= worlds.size()) {
            resetScanCursors();
        }

        long nextDelay = hasMoreWork
                ? SLICE_YIELD_TICKS
                : Math.max(20L, checkIntervalMinutes * 60L * 20L);
        scheduleNextScan(nextDelay);
    }

    private boolean processChunkEntities(Chunk chunk, long sliceStartNanos) {
        Entity[] rawEntities = chunk.getEntities();
        if (rawEntities == null || rawEntities.length < minMobsToStack) {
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

        int total = candidates.size();
        if (total < 2) {
            return true;
        }

        int currentOffset = entityCursorOffset;
        int start = MobScanCursor.startIndex(currentOffset, total);
        int inspected = 0;
        double radiusSq = radius * radius;
        Location reusableOrigin = new Location(null, 0.0D, 0.0D, 0.0D);
        Location reusableOther = new Location(null, 0.0D, 0.0D, 0.0D);

        for (int i = 0; i < total; i++) {
            if (inspected > 0 && (System.nanoTime() - sliceStartNanos) >= sliceBudgetNanos) {
                entityCursorOffset = MobScanCursor.nextOffset(start, i, total);
                return false;
            }
            LivingEntity primary = candidates.get((start + i) % total);
            if (!primary.isValid() || primary.isDead()) {
                continue;
            }
            inspected++;

            List<LivingEntity> typePeers = candidatesByType.get(primary.getType());
            if (typePeers == null || typePeers.size() < 2) {
                continue;
            }

            int currentAmount = getStackAmount(primary);
            if (currentAmount >= maxStackSize) {
                continue;
            }

            Location origin = primary.getLocation(reusableOrigin);
            if (origin == null || origin.getWorld() == null) {
                continue;
            }
            List<LivingEntity> compatible = new ArrayList<>();
            int clusterTotal = currentAmount;
            boolean budgetExceeded = false;
            int peerChecks = 0;

            for (LivingEntity other : typePeers) {
                if (other == primary || !other.isValid() || other.isDead()) {
                    continue;
                }
                if (inspected > 1 && (peerChecks & 15) == 0
                        && (System.nanoTime() - sliceStartNanos) >= sliceBudgetNanos) {
                    budgetExceeded = true;
                    break;
                }
                peerChecks++;
                if (!canStackTogether(primary, other)) {
                    continue;
                }
                Location otherLoc = other.getLocation(reusableOther);
                if (otherLoc != null && otherLoc.getWorld() == origin.getWorld()
                        && otherLoc.distanceSquared(origin) <= radiusSq) {
                    int otherAmount = getStackAmount(other);
                    if (clusterTotal + otherAmount <= maxStackSize) {
                        compatible.add(other);
                        clusterTotal += otherAmount;
                        if (clusterTotal >= maxStackSize) {
                            break;
                        }
                    }
                }
            }

            if (clusterTotal >= minMobsToStack && !compatible.isEmpty()) {
                captureOriginalNameIfAbsent(primary);
                for (LivingEntity other : compatible) {
                    int otherAmount = getStackAmount(other);
                    if (currentAmount + otherAmount > maxStackSize) {
                        continue;
                    }
                    currentAmount = MobStackAmount.normalize(currentAmount + otherAmount);
                    other.remove();
                    typePeers.remove(other);
                    totalMergedMobs.addAndGet(otherAmount);
                }
                applyStackMetadata(primary, currentAmount);
            }

            if (budgetExceeded) {
                entityCursorOffset = MobScanCursor.nextOffset(start, i + 1, total);
                return false;
            }
        }

        entityCursorOffset = 0;
        return true;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlayerInteractEntity(PlayerInteractEntityEvent event) {
        if (!enabled || !(event.getRightClicked() instanceof LivingEntity entity)
                || entity instanceof Player || entity instanceof ArmorStand
                || entity instanceof Boss || entity instanceof NPC) {
            return;
        }
        Player player = event.getPlayer();
        EquipmentSlot hand = event.getHand();
        ItemStack used = hand == EquipmentSlot.OFF_HAND
                ? player.getInventory().getItemInOffHand()
                : player.getInventory().getItemInMainHand();
        if (used == null || used.getType() != Material.NAME_TAG) {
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
        if (stackAmount > 1) {
            int remaining = MobStackAmount.normalize(stackAmount - 1);
            Location loc = entity.getLocation();
            PersistentDataContainer pdc = entity.getPersistentDataContainer();
            String originalName = pdc.get(originalNameKey, PersistentDataType.STRING);
            boolean originalVisible = pdc.getOrDefault(originalNameVisibleKey, PersistentDataType.BYTE, (byte) 0) == 1;
            MobSnapshot splitSnapshot = createSnapshot(entity, originalName, originalVisible);
            applyStackExemptAndName(entity, tagName);

            spawnSplitReplacement(entity, loc, remaining, splitSnapshot);
        } else {
            applyStackExemptAndName(entity, tagName);
        }

        plugin.getSchedulerAdapter().runEntityLater(entity, () -> {
            if (!entity.isValid() || entity.isDead()) {
                return;
            }
            PersistentDataContainer pdc = entity.getPersistentDataContainer();
            pdc.set(stackExemptKey, PersistentDataType.BYTE, (byte) 1);
            Component liveName = entity.customName();
            if (liveName != null) {
                pdc.set(originalNameKey, PersistentDataType.STRING, MobSnapshot.serializeName(liveName));
                pdc.set(originalNameVisibleKey, PersistentDataType.BYTE, (byte) (entity.isCustomNameVisible() ? 1 : 0));
            }
        }, 1L);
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
        spawnSplitReplacement(dead, spawnLoc, remaining, snapshot);
    }

    private void spawnSplitReplacement(LivingEntity source, Location loc, int remaining, MobSnapshot snapshot) {
        if (loc == null || loc.getWorld() == null || remaining < 1) {
            return;
        }
        World world = loc.getWorld();
        EntityType type = source.getType();
        Class<? extends Entity> entityClass = type.getEntityClass();
        if (entityClass == null) {
            return;
        }
        Entity spawned = world.spawn(loc, entityClass, CreatureSpawnEvent.SpawnReason.CUSTOM, created -> { });
        if (!(spawned instanceof LivingEntity replacement)) {
            if (spawned != null) {
                spawned.remove();
            }
            return;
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
    }

    private void applyStackExemptAndName(LivingEntity entity, Component customName) {
        PersistentDataContainer pdc = entity.getPersistentDataContainer();
        pdc.remove(stackAmountKey);
        pdc.set(stackExemptKey, PersistentDataType.BYTE, (byte) 1);
        String serialized = MobSnapshot.serializeName(customName);
        if (serialized != null) {
            pdc.set(originalNameKey, PersistentDataType.STRING, serialized);
        }
        pdc.set(originalNameVisibleKey, PersistentDataType.BYTE, (byte) 1);
        entity.customName(customName);
        entity.setCustomNameVisible(true);
    }

    private MobSnapshot createSnapshot(LivingEntity source, String originalName, boolean originalVisible) {
        Map<Attribute, AttributeSnapshot> attrs = new HashMap<>();
        for (Attribute attr : org.bukkit.Registry.ATTRIBUTE) {
            var inst = source.getAttribute(attr);
            if (inst != null) {
                attrs.put(attr, new AttributeSnapshot(inst.getBaseValue(), Set.copyOf(inst.getModifiers())));
            }
        }
        double maxHealth = MobSnapshot.resolveMaxHealth(source);
        return new MobSnapshot(source, attrs, maxHealth, originalName, originalVisible);
    }

    private void captureOriginalNameIfAbsent(LivingEntity entity) {
        PersistentDataContainer pdc = entity.getPersistentDataContainer();
        if (pdc.has(stackAmountKey, PersistentDataType.INTEGER)) {
            return;
        }
        Component existing = entity.customName();
        if (existing != null) {
            String serialized = MobSnapshot.serializeName(existing);
            if (serialized != null) {
                pdc.set(originalNameKey, PersistentDataType.STRING, serialized);
            }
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
        if (entity == null || !entity.isValid() || entity.isDead()) {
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
        if (!alreadyStacked && entity.customName() != null) {
            return false;
        }
        return true;
    }

    static boolean hasForeignPersistentData(PersistentDataContainer pdc,
                                            NamespacedKey stackAmountKey,
                                            NamespacedKey originalNameKey,
                                            NamespacedKey originalNameVisibleKey) {
        if (pdc == null || pdc.isEmpty()) {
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
            if (item != null && !item.getType().isAir()) {
                return true;
            }
            if (equipment.getDropChance(slot) >= 0.99F) {
                return true;
            }
        }
        ItemStack mainHand = equipment.getItemInMainHand();
        if (mainHand != null && !mainHand.getType().isAir()) {
            if (equipment.getDropChance(EquipmentSlot.HAND) >= 0.99F || mainHand.hasItemMeta()) {
                return true;
            }
        }
        ItemStack offHand = equipment.getItemInOffHand();
        if (offHand != null && !offHand.getType().isAir()) {
            return true;
        }
        return false;
    }

    private boolean canStackTogether(LivingEntity primary, LivingEntity other) {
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
        String aOrig = primary.getPersistentDataContainer().get(originalNameKey, PersistentDataType.STRING);
        String bOrig = other.getPersistentDataContainer().get(originalNameKey, PersistentDataType.STRING);
        return Objects.equals(aOrig, bOrig);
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

    
}
