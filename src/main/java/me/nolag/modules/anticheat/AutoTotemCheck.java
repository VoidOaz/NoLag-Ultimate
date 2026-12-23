package me.nolag.modules.anticheat;

import me.nolag.NoLag;
import me.nolag.platform.SchedulerAdapter;
import me.nolag.text.AdventureText;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityResurrectEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class AutoTotemCheck implements Listener {
    private static final int MAX_CHANNEL_RECOVERIES = 5;
    private static final long FALLBACK_ALERT_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(5L);
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);
    private static final long INHUMAN_HOTBAR_SWAP_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
    private static final long INHUMAN_SWAP_REACTION_NANOS = TimeUnit.MILLISECONDS.toNanos(60);
    private static final long BUKKIT_FALLBACK_REFILL_NANOS = TimeUnit.MILLISECONDS.toNanos(180);
    private static final long MINIMUM_EVIDENCE_SPAN_NANOS = TimeUnit.MILLISECONDS.toNanos(1);
    private static final long POST_SWAP_SWITCH_BACK_WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(80L);
    private static final int PLAYER_INVENTORY_OFFHAND_SLOT = 40;
    private static final int HOTBAR_OFFHAND_SWAP_BUTTON = 40;
    private static final int CONTAINER_OFFHAND_SLOT = 45;
    private static final Integer OFFHAND_SLOT_KEY = CONTAINER_OFFHAND_SLOT;
    private static final String BYPASS_PERMISSION = "nolag.anticheat.bypass";
    private static final String SWAP_ACTION_NAME = "SWAP_ITEM_WITH_OFFHAND";
    private static final MethodType OBJECT_TO_INT = MethodType.methodType(int.class, Object.class);
    private static final MethodType OBJECT_TO_OBJECT = MethodType.methodType(Object.class, Object.class);

    private static final ClassValue<AtomicBoolean> UNSUPPORTED_LOGGED = new ClassValue<>() {
        @Override
        protected AtomicBoolean computeValue(Class<?> type) {
            return new AtomicBoolean();
        }
    };

    private static final ClassValue<Map<String, Enum<?>>> ENUM_CONSTANTS = new ClassValue<>() {
        @Override
        protected Map<String, Enum<?>> computeValue(Class<?> type) {
            Object[] rawConstants = type.getEnumConstants();
            if (rawConstants == null) {
                return Map.of();
            }
            Map<String, Enum<?>> constants = new HashMap<>(rawConstants.length * 2);
            for (Object constant : rawConstants) {
                if (constant instanceof Enum<?> enumConstant) {
                    constants.put(enumConstant.name(), enumConstant);
                }
            }
            return Map.copyOf(constants);
        }
    };

    private static final ClassValue<ClickAccessors> CLICK_ACCESSORS = new ClassValue<>() {
        @Override
        protected ClickAccessors computeValue(Class<?> type) {
            Class<?> current = type;
            boolean clickPacket = false;
            while (current != null && current != Object.class) {
                String name = current.getSimpleName();
                if (name.equals("ServerboundContainerClickPacket") || name.equals("PacketPlayInWindowClick")) {
                    clickPacket = true;
                    break;
                }
                current = current.getSuperclass();
            }
            if (!clickPacket) return ClickAccessors.NOT_CLICK;
            try {
                MethodHandle container = intGetter(type, new String[]{"containerId", "getContainerId"}, new String[]{"containerId", "windowId", "a"});
                MethodHandle slot = intGetter(type, new String[]{"slotNum", "getSlotNum", "getSlot"}, new String[]{"slotNum", "slot", "c", "b"});
                MethodHandle button = intGetter(type, new String[]{"buttonNum", "getButtonNum", "getButton"}, new String[]{"buttonNum", "button", "d", "c"});
                MethodHandle clickType = objectGetter(type, new String[]{"clickType", "getClickType"}, new String[]{"clickType", "shift", "e"});
                if (clickType == null) {
                    clickType = enumGetterWithConstant(type, "SWAP");
                }
                MethodHandle changed = objectGetter(type, new String[]{"changedSlots", "getChangedSlots"}, new String[]{"changedSlots", "g"});
                if (container == null || slot == null) {
                    return ClickAccessors.UNSUPPORTED;
                }
                return new ClickAccessors(true, container, slot, button, clickType, changed);
            } catch (IllegalAccessException | RuntimeException | LinkageError exception) {
                return ClickAccessors.UNSUPPORTED;
            }
        }
    };

    private static final ClassValue<ActionAccessors> ACTION_ACCESSORS = new ClassValue<>() {
        @Override
        protected ActionAccessors computeValue(Class<?> type) {
            Class<?> current = type;
            boolean actionPacket = false;
            while (current != null && current != Object.class) {
                String name = current.getSimpleName();
                if (name.equals("ServerboundPlayerActionPacket") || name.equals("PacketPlayInBlockDig")) {
                    actionPacket = true;
                    break;
                }
                current = current.getSuperclass();
            }
            if (!actionPacket) return ActionAccessors.NOT_ACTION;
            try {
                MethodHandle action = objectGetter(type, new String[]{"action", "getAction"}, new String[]{"action", "c", "d", "status"});
                if (action == null) {
                    action = enumGetterWithConstant(type, SWAP_ACTION_NAME);
                }
                if (action == null) {
                    return ActionAccessors.UNSUPPORTED;
                }
                return new ActionAccessors(true, action);
            } catch (IllegalAccessException | RuntimeException | LinkageError exception) {
                return ActionAccessors.UNSUPPORTED;
            }
        }
    };

    private static final ClassValue<CarriedItemAccessors> CARRIED_ITEM_ACCESSORS = new ClassValue<>() {
        @Override
        protected CarriedItemAccessors computeValue(Class<?> type) {
            Class<?> current = type;
            boolean carriedPacket = false;
            while (current != null && current != Object.class) {
                String name = current.getSimpleName();
                if (name.equals("ServerboundSetCarriedItemPacket") || name.equals("PacketPlayInHeldItemSlot")) {
                    carriedPacket = true;
                    break;
                }
                current = current.getSuperclass();
            }
            if (!carriedPacket) return CarriedItemAccessors.NOT_CARRIED;
            try {
                MethodHandle slot = intGetter(type, new String[]{"slot", "getSlot"}, new String[]{"slot", "itemInHandIndex", "a"});
                if (slot == null) {
                    return CarriedItemAccessors.UNSUPPORTED;
                }
                return new CarriedItemAccessors(true, slot);
            } catch (IllegalAccessException | RuntimeException | LinkageError exception) {
                return CarriedItemAccessors.UNSUPPORTED;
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
    private final AtomicBoolean packetKickConfigWarningLogged = new AtomicBoolean();
    private volatile Settings settings = Settings.disabled();
    private volatile boolean enabled;

    AutoTotemCheck(NoLag plugin, NlacNettyBridge nettyBridge, NlacLagGuard lagGuard) {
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
        if (settings.kickEnabled() && settings.requirePacketEvidenceForKick()
                && !nettyBridge.isPacketMonitoringSupported()
                && packetKickConfigWarningLogged.compareAndSet(false, true)) {
            logger.warning("[NLAC] AutoTotem kick is enabled with require-packet-evidence-for-kick=true, "
                    + "but Netty packet monitoring is not initialized; AutoTotem kicks will be skipped "
                    + "until packet monitoring becomes active.");
        }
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

    public int getRequiredConfirmations() {
        return settings.requiredConfirmations();
    }

    public int getConfirmationWindowSeconds() {
        return (int) TimeUnit.NANOSECONDS.toSeconds(settings.confirmationWindowNanos());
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
    public void onResurrect(EntityResurrectEvent event) {
        if (!(event.getEntity() instanceof Player player)) return;
        EquipmentSlot hand = event.getHand();
        if (hand != EquipmentSlot.OFF_HAND && hand != EquipmentSlot.HAND) return;
        Session session = sessions.get(player.getUniqueId());
        long now = System.nanoTime();
        if (!eligible(session, player)) return;
        session.beginTotemUseWindow(now);
    }

    public Listener createPaperListenerIfSupported() {
        try {
            Class.forName("io.papermc.paper.event.player.PlayerInventorySlotChangeEvent",
                    false, AutoTotemCheck.class.getClassLoader());
            return new PaperAutoTotemListener(this);
        } catch (ClassNotFoundException | LinkageError ignored) {
            return null;
        }
    }

    void handleInventorySlotChange(Player player, int slot, ItemStack previous, ItemStack current) {
        if (player == null || slot != PLAYER_INVENTORY_OFFHAND_SLOT) return;
        Session session = sessions.get(player.getUniqueId());
        if (session == null || session.lastTotemUseNanos.get() == Long.MIN_VALUE) return;
        long now = System.nanoTime();
        if (!eligible(session, player)) return;
        if (!isTotemRefillTransition(previous, current)) return;
        evaluateRefill(session, player, now);
    }

    static boolean isTotemRefillTransition(ItemStack previous, ItemStack current) {
        return current != null && isTotemRefillTransition(
                previous == null ? null : previous.getType(),
                current.getType());
    }

    static boolean isTotemRefillTransition(Material previousType, Material currentType) {
        return currentType == Material.TOTEM_OF_UNDYING && previousType != Material.TOTEM_OF_UNDYING;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSwapHands(PlayerSwapHandItemsEvent event) {
        Player player = event.getPlayer();
        Session session = sessions.get(player.getUniqueId());
        if (session == null || session.lastTotemUseNanos.get() == Long.MIN_VALUE) return;

        ItemStack previousOffHand = player.getInventory().getItemInOffHand();
        ItemStack newOffHand = event.getOffHandItem();
        Material previousOffHandType = previousOffHand == null ? Material.AIR : previousOffHand.getType();
        boolean becameTotem = newOffHand != null && newOffHand.getType() == Material.TOTEM_OF_UNDYING
                && previousOffHandType != Material.TOTEM_OF_UNDYING;
        if (!becameTotem) return;

        long now = System.nanoTime();
        if (eligible(session, player)) {
            evaluateRefill(session, player, now);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        resetTransientState(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        resetTransientState(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGameModeChange(PlayerGameModeChangeEvent event) {
        resetTransientState(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent event) {
        resetTransientState(event.getEntity());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onKick(PlayerKickEvent event) {
        if (!event.isCancelled()) return;
        Session session = sessions.get(event.getPlayer().getUniqueId());
        if (session != null) {
            session.lastKickCancelled = true;
            session.enforcementScheduled.set(false);
        }
    }

    private void resetTransientState(Player player) {
        Session session = sessions.get(player.getUniqueId());
        if (session != null) {
            session.resetTransientState();
        }
    }

    private boolean eligible(Session session, Player player) {
        return isEnabled() && session != null && session.active && session.player == player
                && player.isOnline() && player.getGameMode() != GameMode.CREATIVE
                && player.getGameMode() != GameMode.SPECTATOR
                && !player.hasPermission(BYPASS_PERMISSION) && !session.enforcementScheduled.get();
    }

    public void track(Player player) {
        if (!isEnabled() || !player.isOnline()) return;
        UUID uuid = player.getUniqueId();
        Session existing = sessions.get(uuid);
        if (existing != null && existing.active && existing.player == player) return;
        Session session = new Session(player);
        Session previous = sessions.put(uuid, session);
        if (previous != null) retire(previous);
        nettyBridge.registerAutoTotem(player, this, session);
    }

    private void retire(Session session) {
        session.active = false;
        session.resetTransientState();
        nettyBridge.unregisterAutoTotem(session.id, session);
    }

    boolean pauseForChannelClosed(UUID playerId, Session session) {
        if (sessions.get(playerId) != session) {
            return false;
        }
        session.active = false;
        session.lastTotemUseNanos.set(Long.MIN_VALUE);
        session.resetPacketBurst();
        if (session.channelRecoveries.incrementAndGet() > MAX_CHANNEL_RECOVERIES) {
            if (sessions.remove(playerId, session)) {
                logger.warning("[NLAC] AutoTotem monitoring lost for " + session.name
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
        nettyBridge.registerAutoTotem(session.player, this, session);
        return true;
    }

    void discardClosedSession(UUID playerId, Session session) {
        if (sessions.remove(playerId, session)) {
            session.active = false;
            session.lastTotemUseNanos.set(Long.MIN_VALUE);
            session.resetPacketBurst();
        }
    }

    void handleChannelClosed(UUID playerId, Session session) {
        discardClosedSession(playerId, session);
    }

    void onInboundPacket(Session session, NlacNettyBridge.InboundPacketKind kind, Object message, long now) {
        if (!session.active || !isEnabled()) return;
        if (session.lastTotemUseNanos.get() == Long.MIN_VALUE) return;
        Class<?> messageClass = message.getClass();
        switch (kind) {
            case CONTAINER_CLICK -> {
                ClickAccessors clickAccessors = CLICK_ACCESSORS.get(messageClass);
                if (clickAccessors.clickPacket()) {
                    if (!clickAccessors.supported()) {
                        warnUnsupportedReflection("click packet accessors", messageClass);
                    } else {
                        try {
                            int containerId = (int) clickAccessors.containerId().invokeExact(message);
                            int button = clickAccessors.button() == null
                                    ? -1 : (int) clickAccessors.button().invokeExact(message);
                            Object clickType = clickAccessors.clickType() == null
                                    ? null : clickAccessors.clickType().invokeExact(message);
                            boolean isOffhandSwap = button == HOTBAR_OFFHAND_SWAP_BUTTON
                                    && isEnumConstant(clickType, "SWAP");
                            if (containerId != 0 && !isOffhandSwap) {
                                return;
                            }
                            int clickedSlot = isOffhandSwap
                                    ? -1 : (int) clickAccessors.slot().invokeExact(message);
                            boolean touchesOffhand = isOffhandSwap || touchesOffhand(
                                    containerId, clickedSlot, button, clickType,
                                    clickAccessors.changedSlots(), message);
                            session.recordInventoryPacket(now, touchesOffhand, settings);
                        } catch (Throwable failure) {
                            if (failure instanceof Error error) throw error;
                            logPacketFailure(session, failure);
                        }
                    }
                }
            }
            case CARRIED_ITEM -> {
                CarriedItemAccessors carriedAccessors = CARRIED_ITEM_ACCESSORS.get(messageClass);
                if (carriedAccessors.carriedPacket()) {
                    if (!carriedAccessors.supported()) {
                        warnUnsupportedReflection("carried item accessors", messageClass);
                    } else {
                        try {
                            int slot = (int) carriedAccessors.slot().invokeExact(message);
                            if (slot >= 0 && slot <= 8) {
                                session.recordHotbarSwitchPacket(now, slot, settings);
                            }
                        } catch (Throwable failure) {
                            if (failure instanceof Error error) throw error;
                            logPacketFailure(session, failure);
                        }
                    }
                }
            }
            case PLAYER_ACTION -> {
                ActionAccessors actionAccessors = ACTION_ACCESSORS.get(messageClass);
                if (actionAccessors.actionPacket()) {
                    if (!actionAccessors.supported()) {
                        warnUnsupportedReflection("action packet accessors", messageClass);
                    } else {
                        try {
                            Object actionValue = actionAccessors.action().invokeExact(message);
                            if (isEnumConstant(actionValue, SWAP_ACTION_NAME)) {
                                session.recordSwapPacket(now, settings);
                            }
                        } catch (Throwable failure) {
                            if (failure instanceof Error error) throw error;
                            logPacketFailure(session, failure);
                        }
                    }
                }
            }
            default -> {
            }
        }
    }

    private void logPacketFailure(Session session, Throwable failure) {
        if (session.packetFailureLogged.compareAndSet(false, true)) {
            logger.log(Level.WARNING, "[NLAC] AutoTotem packet inspection failed for "
                    + session.name, failure);
        }
    }

    private void evaluateRefill(Session session, Player player, long refillAt) {
        long useAt = session.lastTotemUseNanos.getAndSet(Long.MIN_VALUE);
        Settings currentSettings = settings;
        if (useAt == Long.MIN_VALUE) return;

        if (lagGuard.isUnstable(refillAt)) {
            session.resetPacketBurst();
            return;
        }

        long delayNanos = refillAt - useAt;
        if (delayNanos < 0L) return;

        int pingMillis = Math.max(0, Math.min(1_000, player.getPing()));
        long latencyAllowanceNanos = TimeUnit.MILLISECONDS.toNanos(Math.min(400L, pingMillis));
        long maximumDelayNanos = currentSettings.maximumRefillDelayNanos() + latencyAllowanceNanos;
        if (delayNanos > maximumDelayNanos) {
            session.resetPacketBurst();
            return;
        }

        long useSequence = session.lastTotemUsePacketSequence;
        long packetEvidenceWindowNanos = Math.min(maximumDelayNanos,
                currentSettings.instantRefillDelayNanos() + latencyAllowanceNanos);
        boolean packetMonitoringActive = nettyBridge.isInstalled(session.id);
        if (!packetMonitoringActive) {
            long bukkitFallbackWindowNanos = Math.min(packetEvidenceWindowNanos,
                    BUKKIT_FALLBACK_REFILL_NANOS + latencyAllowanceNanos);
            session.resetPacketBurst();
            if (delayNanos > bukkitFallbackWindowNanos || session.enforcementScheduled.get()) {
                return;
            }
            if (lagGuard.shouldSuppress(refillAt)) {
                return;
            }
            if (currentSettings.kickEnabled() && !currentSettings.requirePacketEvidenceForKick()) {
                confirmRefill(session, player, refillAt, currentSettings);
                return;
            }
            long lastAlert = session.lastFallbackAlertNanos.get();
            if (lastAlert == Long.MIN_VALUE || refillAt - lastAlert >= FALLBACK_ALERT_COOLDOWN_NANOS) {
                if (session.lastFallbackAlertNanos.compareAndSet(lastAlert, refillAt)) {
                    detections.increment();
                    notifyOperators(session, 1, currentSettings);
                }
            }
            if (currentSettings.kickEnabled()
                    && currentSettings.requirePacketEvidenceForKick()
                    && session.kickSkippedNoPacketWarningLogged.compareAndSet(false, true)) {
                logger.warning("[NLAC] AutoTotem kick disabled for " + session.name
                        + " while Netty packet monitoring is unavailable; alert-only fallback active.");
            }
            return;
        }

        boolean packetEvidence = delayNanos <= packetEvidenceWindowNanos
                && session.hasOffhandPacketEvidence(useAt, refillAt, useSequence, currentSettings,
                        latencyAllowanceNanos);
        if (!packetEvidence) {
            session.resetPacketBurst();
            return;
        }
        if (lagGuard.shouldSuppress(refillAt)) {
            session.resetPacketBurst();
            return;
        }

        confirmRefill(session, player, refillAt, currentSettings);
    }

    private void confirmRefill(Session session, Player player, long confirmedAt, Settings currentSettings) {
        int currentConfirmations;
        int kickConfirmations = 0;
        boolean triggerKick = false;
        boolean shouldNotify = false;

        synchronized (session.packetLock) {
            if (session.enforcementScheduled.get()) {
                session.resetPacketBurstLocked();
                return;
            }
            long first = session.firstConfirmationNanos;
            if (first == Long.MIN_VALUE
                    || confirmedAt - first < 0L
                    || confirmedAt - first > currentSettings.confirmationWindowNanos()) {
                session.firstConfirmationNanos = confirmedAt;
                session.confirmations = 0;
                session.lastNotifiedConfirmations = 0;
            }
            session.confirmations++;
            currentConfirmations = session.confirmations;
            if (currentConfirmations >= currentSettings.requiredConfirmations()
                    && session.enforcementScheduled.compareAndSet(false, true)) {
                triggerKick = true;
                kickConfirmations = currentConfirmations;
                session.firstConfirmationNanos = Long.MIN_VALUE;
                session.confirmations = 0;
                session.lastNotifiedConfirmations = 0;
            } else if (currentConfirmations != session.lastNotifiedConfirmations) {
                session.lastNotifiedConfirmations = currentConfirmations;
                shouldNotify = true;
            }
            session.resetPacketBurstLocked();
        }
        if (!triggerKick) {
            if (shouldNotify) {
                notifyOperators(session, currentConfirmations, currentSettings);
            }
            return;
        }
        detections.increment();
        notifyOperators(session, kickConfirmations, currentSettings);
        enforce(session, player, kickConfirmations, currentSettings);
    }

    private void notifyOperators(Session session, int confirmations, Settings currentSettings) {
        Component alert = color(currentSettings.alertMessage()
                .replace("{confirmations}", Integer.toString(confirmations))
                .replace("{required}", Integer.toString(currentSettings.requiredConfirmations()))
                .replace("{type}", "AutoTotem"))
                .replaceText(builder -> builder.matchLiteral("{player}").replacement(Component.text(session.name)));

        nettyBridge.dispatchAlert(scheduler, logger, alert, "AutoTotem", session.name);
    }

    private void enforce(Session session, Player player, int confirmations, Settings currentSettings) {
        Component kickMessage = color(currentSettings.kickMessage()
                .replace("{confirmations}", Integer.toString(confirmations)))
                .replaceText(builder -> builder.matchLiteral("{player}").replacement(Component.text(session.name)));

        if (!currentSettings.kickEnabled() || scheduler == null) {
            session.enforcementScheduled.set(false);
            return;
        }
        if (currentSettings.requirePacketEvidenceForKick() && !nettyBridge.isInstalled(session.id)) {
            if (session.kickSkippedNoPacketWarningLogged.compareAndSet(false, true)) {
                logger.warning("[NLAC] AutoTotem kick skipped for " + session.name
                        + " because Netty packet monitoring is not installed.");
            }
            session.enforcementScheduled.set(false);
            return;
        }

        SchedulerAdapter.TaskHandle kickTask = scheduler.runEntity(player, () -> {
            if (!player.isOnline() || !session.active || sessions.get(session.id) != session
                    || player.hasPermission(BYPASS_PERMISSION)) {
                session.enforcementScheduled.set(false);
                return;
            }
            boolean kicked = false;
            try {
                session.lastKickCancelled = false;
                player.kick(kickMessage);
                if (!session.lastKickCancelled) {
                    kicks.increment();
                    kicked = true;
                }
            } finally {
                if (!kicked) {
                    session.enforcementScheduled.set(false);
                }
            }
        }, () -> session.enforcementScheduled.set(false));
        if (kickTask == null || kickTask.isCancelled()) {
            session.enforcementScheduled.set(false);
            logger.warning("[NLAC] AutoTotem kick could not be scheduled for " + session.name + ".");
        }
    }

    private Component color(String text) {
        return AdventureText.deserialize(text);
    }

    private static boolean touchesOffhand(int containerId, int slot, int button, Object clickType,
                                          MethodHandle changedSlots, Object packet) throws Throwable {
        if (button == HOTBAR_OFFHAND_SWAP_BUTTON && isEnumConstant(clickType, "SWAP")) return true;
        if (containerId != 0) return false;
        if (slot == CONTAINER_OFFHAND_SLOT) return true;
        if (changedSlots == null) return false;
        Object value = changedSlots.invokeExact(packet);
        if (!(value instanceof Map<?, ?> changed) || changed.isEmpty()) return false;
        if (changed.containsKey(OFFHAND_SLOT_KEY)) return true;
        for (Object key : changed.keySet()) {
            if (key instanceof Number number && number.intValue() == CONTAINER_OFFHAND_SLOT) return true;
        }
        return false;
    }

    private static MethodHandle intGetter(Class<?> type, String[] methodNames, String[] fieldNames)
            throws IllegalAccessException {
        Method method = findMethod(type, int.class, methodNames);
        if (method != null) return unreflectMethod(method).asType(OBJECT_TO_INT);
        Field field = findField(type, fieldNames, int.class);
        return field == null ? null : MethodHandles.lookup().unreflectGetter(field).asType(OBJECT_TO_INT);
    }

    private static MethodHandle objectGetter(Class<?> type, String[] methodNames, String[] fieldNames)
            throws IllegalAccessException {
        Method method = findMethod(type, Object.class, methodNames);
        if (method != null) return unreflectMethod(method).asType(OBJECT_TO_OBJECT);
        Field field = findField(type, fieldNames, null);
        return field == null ? null : MethodHandles.lookup().unreflectGetter(field).asType(OBJECT_TO_OBJECT);
    }

    private static MethodHandle enumGetterWithConstant(Class<?> type, String constantName) throws IllegalAccessException {
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                Class<?> fieldType = field.getType();
                if (!fieldType.isEnum()) {
                    continue;
                }
                if (ENUM_CONSTANTS.get(fieldType).containsKey(constantName) && field.trySetAccessible()) {
                    return MethodHandles.lookup().unreflectGetter(field).asType(OBJECT_TO_OBJECT);
                }
            }
        }
        return null;
    }

    private static MethodHandle unreflectMethod(Method method) throws IllegalAccessException {
        return NlacUtils.unreflectMethod(method);
    }

    private static Method findMethod(Class<?> type, Class<?> expectedReturnType, String... names) {
        for (String name : names) {
            try {
                Method method = type.getMethod(name);
                if (method.getParameterCount() == 0
                        && expectedReturnType.isAssignableFrom(method.getReturnType())) return method;
            } catch (NoSuchMethodException ignored) {
            }
            for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
                try {
                    Method method = current.getDeclaredMethod(name);
                    if (method.getParameterCount() == 0
                            && (method.trySetAccessible() || java.lang.reflect.Modifier.isPublic(method.getModifiers()))
                            && expectedReturnType.isAssignableFrom(method.getReturnType())) {
                        return method;
                    }
                } catch (NoSuchMethodException | RuntimeException ignoredInner) {
                }
            }
        }
        return null;
    }

    private void warnUnsupportedReflection(String description, Class<?> type) {
        if (UNSUPPORTED_LOGGED.get(type).compareAndSet(false, true)) {
            logger.log(Level.WARNING, "[NLAC] AutoTotem " + description
                    + " reflection unavailable for " + type.getName());
        }
    }

    private static boolean isEnumConstant(Object value, String constantName) {
        if (!(value instanceof Enum<?> enumValue)) return false;
        Map<String, Enum<?>> constantsByName = ENUM_CONSTANTS.get(enumValue.getDeclaringClass());
        Enum<?> expected = constantsByName.get(constantName);
        return expected == enumValue;
    }

    private static Field findField(Class<?> type, String[] names, Class<?> expectedPrimitive) {
        for (String name : names) {
            Class<?> current = type;
            while (current != null && current != Object.class) {
                try {
                    Field field = current.getDeclaredField(name);
                    Class<?> fieldType = field.getType();
                    boolean matchesType;
                    if (expectedPrimitive == int.class) {
                        matchesType = fieldType == int.class || fieldType == short.class || fieldType == byte.class;
                    } else if (expectedPrimitive != null) {
                        matchesType = fieldType == expectedPrimitive;
                    } else {
                        matchesType = !fieldType.isPrimitive();
                    }
                    if (!matchesType) {
                        current = current.getSuperclass();
                        continue;
                    }
                    if (field.trySetAccessible()) return field;
                } catch (NoSuchFieldException | RuntimeException ignored) {
                }
                current = current.getSuperclass();
            }
        }
        return null;
    }

    private record ClickAccessors(boolean clickPacket, MethodHandle containerId, MethodHandle slot,
                                  MethodHandle button, MethodHandle clickType, MethodHandle changedSlots) {
        private static final ClickAccessors NOT_CLICK = new ClickAccessors(false, null, null, null, null, null);
        private static final ClickAccessors UNSUPPORTED = new ClickAccessors(true, null, null, null, null, null);

        private boolean supported() {
            return containerId != null && slot != null;
        }
    }

    private record ActionAccessors(boolean actionPacket, MethodHandle action) {
        private static final ActionAccessors NOT_ACTION = new ActionAccessors(false, null);
        private static final ActionAccessors UNSUPPORTED = new ActionAccessors(true, null);

        private boolean supported() {
            return action != null;
        }
    }

    private record CarriedItemAccessors(boolean carriedPacket, MethodHandle slot) {
        private static final CarriedItemAccessors NOT_CARRIED = new CarriedItemAccessors(false, null);
        private static final CarriedItemAccessors UNSUPPORTED = new CarriedItemAccessors(true, null);

        private boolean supported() {
            return slot != null;
        }
    }

    static final class Session {
        private final Player player;
        private final UUID id;
        private final String name;
        private final AtomicBoolean enforcementScheduled = new AtomicBoolean();
        private final AtomicBoolean packetFailureLogged = new AtomicBoolean();
        private final AtomicBoolean kickSkippedNoPacketWarningLogged = new AtomicBoolean();
        private final AtomicInteger channelRecoveries = new AtomicInteger();
        private final Object packetLock = new Object();
        private volatile boolean active = true;
        private volatile boolean lastKickCancelled;
        private final AtomicLong lastTotemUseNanos = new AtomicLong(Long.MIN_VALUE);
        private final AtomicLong lastFallbackAlertNanos = new AtomicLong(Long.MIN_VALUE);
        private long packetSequence;
        private volatile long lastTotemUsePacketSequence;
        private long lastInventoryPacketSequence;
        private long lastOffhandPacketSequence;
        private long lastSwapPacketSequence;
        private long lastHotbarSwitchSequence;
        private long preSwapHotbarSwitchSequence;
        private long lastSwapPacketNanos = Long.MIN_VALUE;
        private long lastHotbarSwitchNanos = Long.MIN_VALUE;
        private long preSwapHotbarSwitchNanos = Long.MIN_VALUE;
        private int preSwapHotbarSwitchSlot = -1;
        private long packetBurstStarted = Long.MIN_VALUE;
        private int packetBurstCount;
        private int offhandPacketCount;
        private int swapPacketCount;
        private int hotbarSwitchCount;
        private boolean postSwapSwitchBack;
        private long lastInventoryPacketNanos = Long.MIN_VALUE;
        private long lastOffhandPacketNanos = Long.MIN_VALUE;
        private long firstConfirmationNanos = Long.MIN_VALUE;
        private int confirmations;
        private int lastNotifiedConfirmations;

        private Session(Player player) {
            this.player = player;
            this.id = player.getUniqueId();
            this.name = player.getName();
        }

        private long nextPacketSequenceLocked() {
            return ++packetSequence;
        }

        private void ensureBurstWindow(long now, Settings settings) {
            long window = settings.packetWindowNanos();
            if (packetBurstStarted == Long.MIN_VALUE || now - packetBurstStarted < 0L || now - packetBurstStarted > window) {
                packetBurstStarted = now == Long.MIN_VALUE ? Long.MIN_VALUE + 1L : now;
                packetBurstCount = 0;
                offhandPacketCount = 0;
                swapPacketCount = 0;
                hotbarSwitchCount = 0;
                postSwapSwitchBack = false;
                lastInventoryPacketNanos = Long.MIN_VALUE;
                lastOffhandPacketNanos = Long.MIN_VALUE;
                lastInventoryPacketSequence = 0L;
                lastOffhandPacketSequence = 0L;
                lastSwapPacketSequence = 0L;
                lastHotbarSwitchSequence = 0L;
                preSwapHotbarSwitchSequence = 0L;
                lastSwapPacketNanos = Long.MIN_VALUE;
                lastHotbarSwitchNanos = Long.MIN_VALUE;
                preSwapHotbarSwitchNanos = Long.MIN_VALUE;
                preSwapHotbarSwitchSlot = -1;
            }
        }

        private void recordInventoryPacket(long now, boolean touchesOffhand, Settings settings) {
            synchronized (packetLock) {
                long sequence = nextPacketSequenceLocked();
                ensureBurstWindow(now, settings);
                packetBurstCount++;
                lastInventoryPacketSequence = sequence;
                if (touchesOffhand) {
                    offhandPacketCount++;
                    lastOffhandPacketNanos = now;
                    lastOffhandPacketSequence = sequence;
                }
                lastInventoryPacketNanos = now;
            }
        }

        private void recordHotbarSwitchPacket(long now, int slot, Settings settings) {
            synchronized (packetLock) {
                long sequence = nextPacketSequenceLocked();
                ensureBurstWindow(now, settings);
                hotbarSwitchCount++;
                lastHotbarSwitchNanos = now;
                lastHotbarSwitchSequence = sequence;
                if (swapPacketCount == 0) {
                    preSwapHotbarSwitchNanos = now;
                    preSwapHotbarSwitchSequence = sequence;
                    preSwapHotbarSwitchSlot = slot;
                } else if (lastSwapPacketNanos != Long.MIN_VALUE
                        && sequence > lastSwapPacketSequence
                        && now - lastSwapPacketNanos >= 0L
                        && now - lastSwapPacketNanos <= POST_SWAP_SWITCH_BACK_WINDOW_NANOS
                        && slot == preSwapHotbarSwitchSlot) {
                    postSwapSwitchBack = true;
                }
            }
        }

        private void recordSwapPacket(long now, Settings settings) {
            synchronized (packetLock) {
                long sequence = nextPacketSequenceLocked();
                ensureBurstWindow(now, settings);
                swapPacketCount++;
                lastSwapPacketNanos = now;
                lastSwapPacketSequence = sequence;
            }
        }

        private boolean hasOffhandPacketEvidence(long useAt, long refillAt, long useSequence, Settings settings,
                                                 long latencyAllowanceNanos) {
            synchronized (packetLock) {
                return evaluatePacketEvidence(
                        packetBurstStarted != Long.MIN_VALUE,
                        packetBurstStarted,
                        packetBurstCount,
                        offhandPacketCount,
                        swapPacketCount,
                        lastInventoryPacketNanos,
                        lastOffhandPacketNanos,
                        lastSwapPacketNanos,
                        lastInventoryPacketSequence,
                        lastOffhandPacketSequence,
                        lastSwapPacketSequence,
                        useAt,
                        refillAt,
                        useSequence,
                        settings.minimumInventoryPackets(),
                        settings.minimumPacketRate(),
                        hotbarSwitchCount,
                        preSwapHotbarSwitchNanos != Long.MIN_VALUE ? preSwapHotbarSwitchNanos : lastHotbarSwitchNanos,
                        preSwapHotbarSwitchSequence != 0L ? preSwapHotbarSwitchSequence : lastHotbarSwitchSequence,
                        postSwapSwitchBack,
                        latencyAllowanceNanos
                );
            }
        }

        private void beginTotemUseWindow(long now) {
            synchronized (packetLock) {
                lastTotemUsePacketSequence = packetSequence;
                lastTotemUseNanos.set(now);
                resetPacketBurstLocked();
            }
        }

        private void resetTransientState() {
            synchronized (packetLock) {
                lastTotemUseNanos.set(Long.MIN_VALUE);
                lastTotemUsePacketSequence = packetSequence;
                firstConfirmationNanos = Long.MIN_VALUE;
                confirmations = 0;
                lastNotifiedConfirmations = 0;
                resetPacketBurstLocked();
            }
        }

        private void resetPacketBurst() {
            synchronized (packetLock) {
                resetPacketBurstLocked();
            }
        }

        private void resetPacketBurstLocked() {
            packetBurstStarted = Long.MIN_VALUE;
            packetBurstCount = 0;
            offhandPacketCount = 0;
            swapPacketCount = 0;
            hotbarSwitchCount = 0;
            postSwapSwitchBack = false;
            lastInventoryPacketNanos = Long.MIN_VALUE;
            lastOffhandPacketNanos = Long.MIN_VALUE;
            lastInventoryPacketSequence = 0L;
            lastOffhandPacketSequence = 0L;
            lastSwapPacketSequence = 0L;
            lastHotbarSwitchSequence = 0L;
            preSwapHotbarSwitchSequence = 0L;
            lastSwapPacketNanos = Long.MIN_VALUE;
            lastHotbarSwitchNanos = Long.MIN_VALUE;
            preSwapHotbarSwitchNanos = Long.MIN_VALUE;
            preSwapHotbarSwitchSlot = -1;
        }
    }

    private static long maxTimestamp(long a, long b) {
        if (a == Long.MIN_VALUE) return b;
        if (b == Long.MIN_VALUE) return a;
        return NlacUtils.maxNanos(a, b);
    }

    static boolean evaluatePacketEvidence(
            boolean hasPacketBurst,
            long packetBurstStarted,
            int packetBurstCount,
            int offhandPacketCount,
            int swapPacketCount,
            long lastInventoryPacketNanos,
            long lastOffhandPacketNanos,
            long lastSwapPacketNanos,
            long lastInventoryPacketSequence,
            long lastOffhandPacketSequence,
            long lastSwapPacketSequence,
            long useAt,
            long refillAt,
            long useSequence,
            int minimumInventoryPackets,
            double minimumPacketRate,
            int hotbarSwitchCount,
            long preSwapHotbarSwitchNanos,
            long preSwapHotbarSwitchSequence,
            boolean postSwapSwitchBack,
            long latencyAllowanceNanos
    ) {
        if (!hasPacketBurst || packetBurstStarted == Long.MIN_VALUE || useAt == Long.MIN_VALUE
                || refillAt - useAt < 0L) {
            return false;
        }
        long endNanos = maxTimestamp(lastInventoryPacketNanos,
                maxTimestamp(lastOffhandPacketNanos, maxTimestamp(lastSwapPacketNanos, preSwapHotbarSwitchNanos)));
        if (endNanos == Long.MIN_VALUE || endNanos - useAt < 0L || endNanos - refillAt > 0L) {
            return false;
        }

        boolean clickEvidence = offhandPacketCount >= 1
                && packetBurstCount >= minimumInventoryPackets
                && lastInventoryPacketNanos != Long.MIN_VALUE
                && lastOffhandPacketNanos != Long.MIN_VALUE
                && lastInventoryPacketNanos - useAt >= 0L
                && lastOffhandPacketNanos - useAt >= 0L
                && lastInventoryPacketSequence > useSequence
                && lastOffhandPacketSequence > useSequence;

        boolean singleTickCoalesced = preSwapHotbarSwitchNanos != Long.MIN_VALUE
                && lastSwapPacketNanos != Long.MIN_VALUE
                && (lastSwapPacketNanos - preSwapHotbarSwitchNanos) <= INHUMAN_HOTBAR_SWAP_NANOS;
        long reactionSinceUseNanos = lastSwapPacketNanos - useAt;
        boolean inhumanReactionWindow = lastSwapPacketNanos != Long.MIN_VALUE
                && reactionSinceUseNanos >= 0L
                && reactionSinceUseNanos - latencyAllowanceNanos <= INHUMAN_SWAP_REACTION_NANOS;
        boolean swapEvidence = swapPacketCount >= 1
                && hotbarSwitchCount >= 1
                && lastSwapPacketNanos != Long.MIN_VALUE
                && preSwapHotbarSwitchNanos != Long.MIN_VALUE
                && preSwapHotbarSwitchNanos - useAt >= 0L
                && lastSwapPacketNanos - preSwapHotbarSwitchNanos >= 0L
                && lastSwapPacketNanos - refillAt <= 0L
                && preSwapHotbarSwitchSequence > useSequence
                && lastSwapPacketSequence > preSwapHotbarSwitchSequence
                && singleTickCoalesced
                && (postSwapSwitchBack || inhumanReactionWindow);

        if (swapEvidence) {
            return true;
        }
        if (!clickEvidence) {
            return false;
        }
        long rawSpanNanos = endNanos - packetBurstStarted;
        if (rawSpanNanos < 0L) {
            return false;
        }
        long spanNanos = Math.max(MINIMUM_EVIDENCE_SPAN_NANOS, rawSpanNanos);
        double ratePerSecond = (packetBurstCount * (double) SECOND) / spanNanos;
        return ratePerSecond >= minimumPacketRate;
    }

    private record Settings(boolean enabled, boolean kickEnabled, boolean requirePacketEvidenceForKick,
                            int minimumInventoryPackets,
                            double minimumPacketRate, long packetWindowNanos, long maximumRefillDelayNanos,
                            long instantRefillDelayNanos, int requiredConfirmations, long confirmationWindowNanos,
                            String kickMessage, String alertMessage) {
        private static Settings load(FileConfiguration config, boolean pluginEnabled) {
            String root = "anticheat.auto-totem.";
            return new Settings(
                    pluginEnabled && config.getBoolean(root + "enabled", true),
                    config.getBoolean(root + "kick.enabled", false),
                    config.getBoolean(root + "require-packet-evidence-for-kick", true),
                    clamp(config.getInt(root + "minimum-inventory-packets", 2), 1, 20),
                    Math.max(1.0d, Math.min(200.0d, config.getDouble(root + "minimum-packet-rate", 24.0d))),
                    millis(config.getInt(root + "packet-window-ms", 750), 100, 5000),
                    millis(config.getInt(root + "maximum-refill-delay-ms", 1000), 100, 10000),
                    millis(config.getInt(root + "instant-refill-delay-ms", 350), 50, 2000),
                    clamp(config.getInt(root + "required-confirmations", 3), 1, 20),
                    millis(config.getInt(root + "confirmation-window-ms", 30000), 1000, 600000),
                    text(config.getString(root + "messages.kick"), "&c[NLAC] AutoTotem detected."),
                    text(config.getString(root + "messages.alert"), "&8[&cNLAC&8] &e{player} &7| &c{type} suspicion detected &7| &e{confirmations}/{required}")
            );
        }

        private static Settings disabled() {
            return new Settings(false, false, false, 2, 24.0d, millis(750, 500, 1500), millis(1000, 500, 2000),
                    millis(350, 150, 500), 3, millis(30000, 10000, 300000), "&c[NLAC] AutoTotem detected.",
                    "&8[&cNLAC&8] &e{player} &7| &c{type} suspicion detected &7| &e{confirmations}/{required}");
        }

        private static int clamp(int value, int minimum, int maximum) {
            return Math.max(minimum, Math.min(maximum, value));
        }

        private static long millis(int value, int minimum, int maximum) {
            return TimeUnit.MILLISECONDS.toNanos(clamp(value, minimum, maximum));
        }

        private static String text(String value, String fallback) {
            return value == null || value.isBlank() ? fallback : value;
        }
    }
}
