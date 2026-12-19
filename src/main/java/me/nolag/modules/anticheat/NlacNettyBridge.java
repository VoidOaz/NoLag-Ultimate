package me.nolag.modules.anticheat;

import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import me.nolag.NoLag;
import me.nolag.modules.netty.NettyChannelInjector;
import me.nolag.platform.SchedulerAdapter;
import me.nolag.text.AdventureText;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class NlacNettyBridge {
    public static final String HANDLER_NAME = "nolag_anticheat";
    private static final int MAX_RETRY_ATTEMPTS = 12;
    private static final long STABLE_INSTALL_RESET_NANOS = 5_000_000_000L;
    private static final long CHANNEL_RECOVERY_DELAY_TICKS = 10L;

    private volatile boolean consoleAlertsEnabled = true;
    private volatile boolean opAlertsEnabled = true;

    private final LongAdder classifiedPackets = new LongAdder();
    private final LongAdder unclassifiedPackets = new LongAdder();

    void configureAlerts(boolean console, boolean ops) {
        consoleAlertsEnabled = console;
        opAlertsEnabled = ops;
    }

    public long getClassifiedPacketCount() {
        return classifiedPackets.sum();
    }

    public long getUnclassifiedPacketCount() {
        return unclassifiedPackets.sum();
    }

    enum InboundPacketKind {
        MOVEMENT,
        VEHICLE_MOVE,
        INTERACT,
        KEEP_ALIVE_IN,
        CONTAINER_CLICK,
        PLAYER_ACTION,
        CARRIED_ITEM,
        OTHER
    }

    enum OutboundPacketKind {
        KEEP_ALIVE_OUT,
        OTHER
    }

    private static final ClassValue<InboundPacketKind> INBOUND_KINDS = new ClassValue<>() {
        @Override
        protected InboundPacketKind computeValue(Class<?> type) {
            return classifyInboundPacket(type);
        }
    };

    private static final ClassValue<OutboundPacketKind> OUTBOUND_KINDS = new ClassValue<>() {
        @Override
        protected OutboundPacketKind computeValue(Class<?> type) {
            return classifyOutboundPacket(type);
        }
    };

    private final SchedulerAdapter scheduler;
    private final NettyChannelInjector injector;
    private final Logger logger;
    private final AtomicBoolean unavailableWarningLogged = new AtomicBoolean();
    private final Map<UUID, PlayerChannelEntry> entries = new ConcurrentHashMap<>();

    public NlacNettyBridge(NoLag plugin) {
        this.scheduler = plugin.getSchedulerAdapter();
        var nettyModule = plugin.getNettyProtectionModule();
        this.injector = nettyModule == null ? null : nettyModule.getInjector();
        this.logger = plugin.getLogger();
    }

    static InboundPacketKind classifyInboundPacket(Class<?> type) {
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            String fullName = current.getName();
            String simpleName = current.getSimpleName();
            if (fullName.equals("net.minecraft.network.protocol.game.ServerboundMovePlayerPacket")
                    || simpleName.equals("ServerboundMovePlayerPacket")
                    || simpleName.equals("PacketPlayInFlying")) {
                return InboundPacketKind.MOVEMENT;
            }
            if (simpleName.equals("ServerboundMoveVehiclePacket") || simpleName.equals("PacketPlayInVehicleMove")) {
                return InboundPacketKind.VEHICLE_MOVE;
            }
            if (simpleName.equals("ServerboundInteractPacket")
                    || simpleName.equals("ServerboundAttackPacket")
                    || simpleName.equals("PacketPlayInUseEntity")) {
                return InboundPacketKind.INTERACT;
            }
            if (simpleName.equals("ServerboundKeepAlivePacket") || simpleName.equals("PacketPlayInKeepAlive")) {
                return InboundPacketKind.KEEP_ALIVE_IN;
            }
            if (simpleName.equals("ServerboundContainerClickPacket") || simpleName.equals("PacketPlayInWindowClick")) {
                return InboundPacketKind.CONTAINER_CLICK;
            }
            if (simpleName.equals("ServerboundPlayerActionPacket") || simpleName.equals("PacketPlayInBlockDig")) {
                return InboundPacketKind.PLAYER_ACTION;
            }
            if (simpleName.equals("ServerboundSetCarriedItemPacket") || simpleName.equals("PacketPlayInHeldItemSlot")) {
                return InboundPacketKind.CARRIED_ITEM;
            }
        }
        return InboundPacketKind.OTHER;
    }

    static OutboundPacketKind classifyOutboundPacket(Class<?> type) {
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            String simpleName = current.getSimpleName();
            if (simpleName.equals("ClientboundKeepAlivePacket") || simpleName.equals("PacketPlayOutKeepAlive")) {
                return OutboundPacketKind.KEEP_ALIVE_OUT;
            }
        }
        return OutboundPacketKind.OTHER;
    }

    public boolean isPacketMonitoringSupported() {
        return injector != null && injector.isInitialized();
    }

    public boolean isInstalled(UUID playerId) {
        if (playerId == null) return false;
        PlayerChannelEntry entry = entries.get(playerId);
        if (entry == null || entry.retired || !entry.installed) return false;
        Channel channel = entry.channel;
        return channel != null && channel.isOpen();
    }

    public boolean isBukkitFallbackActive(UUID playerId) {
        return !isInstalled(playerId);
    }

    boolean isAlertRecipient(Player recipient) {
        return isAlertRecipient(recipient, opAlertsEnabled);
    }

    static boolean isAlertRecipient(Player recipient, boolean opAlerts) {
        return recipient != null
                && recipient.isOnline()
                && ((opAlerts && recipient.isOp())
                || recipient.hasPermission("nolag.alerts")
                || recipient.hasPermission("nolag.anticheat.notify"));
    }

    SchedulerAdapter.TaskHandle dispatchAlert(SchedulerAdapter scheduler, Logger logger,
                                               Component alert,
                                               String checkLabel, String playerName) {
        if (logger != null) {
            String plain = AdventureText.plain(alert);
            if (consoleAlertsEnabled) {
                logger.info(plain);
            } else {
                logger.log(Level.FINE, plain);
            }
        }
        if (scheduler == null) {
            return null;
        }
        SchedulerAdapter.TaskHandle task = scheduler.runGlobal(() -> {
            Player[] onlinePlayers;
            try {
                onlinePlayers = Bukkit.getOnlinePlayers().toArray(Player[]::new);
            } catch (RuntimeException ignored) {
                return;
            }
            for (Player recipient : onlinePlayers) {
                if (isAlertRecipient(recipient)) {
                    scheduler.runEntity(recipient, () -> {
                        if (isAlertRecipient(recipient)) {
                            recipient.sendMessage(alert);
                        }
                    });
                }
            }
        });
        if ((task == null || task.isCancelled()) && logger != null) {
            logger.warning("[NLAC] " + checkLabel + " alert could not be scheduled for " + playerName + ".");
        }
        return task;
    }

    public void shutdown() {
        for (PlayerChannelEntry entry : entries.values()) {
            retireEntry(entry);
        }
        entries.clear();
        unavailableWarningLogged.set(false);
    }

    void registerAutoTotem(Player player, AutoTotemCheck check, AutoTotemCheck.Session session) {
        registerCheck(player, entry -> {
            entry.autoTotemCheck = check;
            entry.autoTotemSession = session;
        });
    }

    void unregisterAutoTotem(UUID playerId, AutoTotemCheck.Session session) {
        unregisterCheck(playerId, entry -> {
            if (entry.autoTotemSession != session) return false;
            entry.autoTotemSession = null;
            entry.autoTotemCheck = null;
            return true;
        });
    }

    void registerBoatFly(Player player, BoatFlyCheck check, BoatFlyCheck.Session session) {
        registerCheck(player, entry -> {
            entry.boatFlyCheck = check;
            entry.boatFlySession = session;
        });
    }

    void unregisterBoatFly(UUID playerId, BoatFlyCheck.Session session) {
        unregisterCheck(playerId, entry -> {
            if (entry.boatFlySession != session) return false;
            entry.boatFlySession = null;
            entry.boatFlyCheck = null;
            return true;
        });
    }

    void registerSpeed(Player player, SpeedCheck check, SpeedCheck.Session session) {
        registerCheck(player, entry -> {
            entry.speedCheck = check;
            entry.speedSession = session;
        });
    }

    void unregisterSpeed(UUID playerId, SpeedCheck.Session session) {
        unregisterCheck(playerId, entry -> {
            if (entry.speedSession != session) return false;
            entry.speedSession = null;
            entry.speedCheck = null;
            return true;
        });
    }

    void registerReach(Player player, ReachCheck check, ReachCheck.PlayerData session) {
        registerCheck(player, entry -> {
            entry.reachCheck = check;
            entry.reachSession = session;
        });
    }

    void unregisterReach(UUID playerId, ReachCheck.PlayerData session) {
        unregisterCheck(playerId, entry -> {
            if (entry.reachSession != session) return false;
            entry.reachSession = null;
            entry.reachCheck = null;
            return true;
        });
    }

    private void registerCheck(Player player, Consumer<PlayerChannelEntry> binder) {
        while (true) {
            PlayerChannelEntry entry = obtainEntry(player);
            synchronized (entry) {
                if (entry.retired || entries.get(entry.playerId) != entry) {
                    continue;
                }
                entry.player = player;
                binder.accept(entry);
                ensureInjectedLocked(entry);
                return;
            }
        }
    }

    private void unregisterCheck(UUID playerId, Predicate<PlayerChannelEntry> unbinder) {
        PlayerChannelEntry entry = entries.get(playerId);
        if (entry == null) return;
        synchronized (entry) {
            if (unbinder.test(entry)) {
                cleanupIfUnusedLocked(entry);
            }
        }
    }

    private PlayerChannelEntry obtainEntry(Player player) {
        UUID playerId = player.getUniqueId();
        return entries.compute(playerId, (id, existing) -> {
            if (existing != null && !existing.retired) {
                return existing;
            }
            return new PlayerChannelEntry(id, player);
        });
    }

    private void ensureInjectedLocked(PlayerChannelEntry entry) {
        if (entry.retired || !entry.hasAnyCheck() || entries.get(entry.playerId) != entry) return;
        if (injector == null || !injector.isInitialized()) {
            if (unavailableWarningLogged.compareAndSet(false, true)) {
                logger.warning("[NLAC] Packet monitoring is unavailable because the Netty channel injector is not initialized; falling back to Bukkit event checks.");
            }
            return;
        }
        Player player = entry.player;
        if (player == null || !player.isOnline()) return;

        Channel channel = injector.getChannel(player);
        if (channel == null || !channel.isOpen()) {
            scheduleRetryLocked(entry);
            return;
        }

        if (entry.channel == channel && entry.handler != null
                && (entry.installationPending || (entry.installed && channel.pipeline().get(HANDLER_NAME) == entry.handler))) {
            return;
        }

        if (entry.channel != channel) {
            detachChannelLocked(entry);
            entry.channel = channel;
            ChannelFutureListener closeListener = future -> handleChannelClosed(entry, true);
            entry.closeListener = closeListener;
            channel.closeFuture().addListener(closeListener);
            if (entry.retired || !channel.isOpen() || entry.channel != channel) {
                return;
            }
        }

        BridgeHandler handler = new BridgeHandler(entry);
        entry.handler = handler;
        entry.installed = false;
        entry.installationPending = true;
        Runnable installation = () -> {
            try {
                if (entry.retired || !channel.isOpen() || entry.handler != handler || !entry.hasAnyCheck()) return;
                try {
                    ChannelPipeline pipeline = channel.pipeline();
                    if (pipeline.get("packet_handler") == null) {
                        synchronized (entry) {
                            entry.installationPending = false;
                            scheduleRetryLocked(entry);
                        }
                        return;
                    }
                    ChannelHandlerContext existing = pipeline.context(HANDLER_NAME);
                    if (existing != null) {
                        pipeline.remove(existing.handler());
                    }
                    pipeline.addBefore("packet_handler", HANDLER_NAME, handler);
                    boolean installed = pipeline.get(HANDLER_NAME) == handler && entry.handler == handler;
                    entry.installed = installed;
                    if (installed) {
                        long now = System.nanoTime();
                        if (entry.lastInstalledAtNanos == Long.MIN_VALUE
                                || (now - entry.lastInstalledAtNanos) >= STABLE_INSTALL_RESET_NANOS) {
                            entry.retryAttempts = 0;
                        }
                        entry.lastInstalledAtNanos = now;
                    } else {
                        synchronized (entry) {
                            entry.installationPending = false;
                            scheduleRetryLocked(entry);
                        }
                    }
                } catch (RuntimeException exception) {
                    logger.log(Level.FINE, "[NLAC] Shared packet handler installation failed for "
                            + entry.name, exception);
                    synchronized (entry) {
                        entry.installationPending = false;
                        scheduleRetryLocked(entry);
                    }
                }
            } finally {
                if (entry.handler == handler) {
                    entry.installationPending = false;
                }
            }
        };

        if (channel.eventLoop().inEventLoop()) {
            installation.run();
        } else {
            try {
                channel.eventLoop().execute(installation);
            } catch (RejectedExecutionException exception) {
                entry.installationPending = false;
                scheduleRetryLocked(entry);
            }
        }
    }

    private void scheduleRetryLocked(PlayerChannelEntry entry) {
        if (entry.retired || !entry.hasAnyCheck() || entries.get(entry.playerId) != entry) return;
        if (entry.retryAttempts >= MAX_RETRY_ATTEMPTS) {
            if (entry.retryFailureLogged.compareAndSet(false, true)) {
                logger.warning("[NLAC] Packet monitoring could not be installed for "
                        + entry.name + " after " + MAX_RETRY_ATTEMPTS + " attempts.");
            }
            return;
        }
        if (scheduler == null || !entry.retryScheduled.compareAndSet(false, true)) return;
        Player player = entry.player;
        if (player == null) {
            entry.retryScheduled.set(false);
            return;
        }
        SchedulerAdapter.TaskHandle task = scheduler.runEntityLater(player, () -> {
            synchronized (entry) {
                entry.retryTask = null;
                entry.retryScheduled.set(false);
                if (entry.retired || !entry.hasAnyCheck() || entries.get(entry.playerId) != entry) return;
                entry.retryAttempts++;
                ensureInjectedLocked(entry);
            }
        }, () -> handleChannelClosed(entry, false), 2L);
        entry.retryTask = task;
        if (task == null || task.isCancelled()) {
            entry.retryTask = null;
            entry.retryScheduled.set(false);
        }
    }

    private void cleanupIfUnusedLocked(PlayerChannelEntry entry) {
        if (entry.hasAnyCheck()) return;
        if (entries.remove(entry.playerId, entry)) {
            retireLocked(entry);
        }
    }

    private void retireEntry(PlayerChannelEntry entry) {
        synchronized (entry) {
            entries.remove(entry.playerId, entry);
            retireLocked(entry);
        }
    }

    private void retireLocked(PlayerChannelEntry entry) {
        entry.retired = true;
        entry.installed = false;
        entry.installationPending = false;
        entry.player = null;
        entry.retryScheduled.set(false);
        SchedulerAdapter.TaskHandle retryTask = entry.retryTask;
        entry.retryTask = null;
        if (retryTask != null) retryTask.cancel();
        detachChannelLocked(entry);
    }

    private void detachChannelLocked(PlayerChannelEntry entry) {
        Channel channel = entry.channel;
        ChannelFutureListener closeListener = entry.closeListener;
        BridgeHandler handler = entry.handler;
        entry.channel = null;
        entry.closeListener = null;
        entry.handler = null;
        entry.installed = false;
        entry.installationPending = false;
        if (channel != null && closeListener != null) {
            channel.closeFuture().removeListener(closeListener);
        }
        if (channel != null && handler != null) {
            removeHandler(channel, handler);
        }
    }

    private static void removeHandler(Channel channel, BridgeHandler expected) {
        Runnable removal = () -> {
            try {
                if (channel.pipeline().get(HANDLER_NAME) == expected) {
                    channel.pipeline().remove(expected);
                }
            } catch (RuntimeException ignored) {
            }
        };
        if (channel.eventLoop().inEventLoop()) {
            removal.run();
        } else {
            try {
                channel.eventLoop().execute(removal);
            } catch (RejectedExecutionException ignored) {
            }
        }
    }

    private void handleChannelClosed(PlayerChannelEntry entry, boolean allowRecovery) {
        Player player;
        String name;
        UUID playerId;
        AutoTotemCheck autoTotem;
        AutoTotemCheck.Session autoTotemSession;
        BoatFlyCheck boatFly;
        BoatFlyCheck.Session boatFlySession;
        SpeedCheck speed;
        SpeedCheck.Session speedSession;
        ReachCheck reach;
        ReachCheck.PlayerData reachSession;

        synchronized (entry) {
            if (entry.retired) {
                return;
            }
            entries.remove(entry.playerId, entry);
            player = entry.player;
            name = entry.name;
            playerId = entry.playerId;
            autoTotem = entry.autoTotemCheck;
            autoTotemSession = entry.autoTotemSession;
            boatFly = entry.boatFlyCheck;
            boatFlySession = entry.boatFlySession;
            speed = entry.speedCheck;
            speedSession = entry.speedSession;
            reach = entry.reachCheck;
            reachSession = entry.reachSession;

            entry.autoTotemCheck = null;
            entry.autoTotemSession = null;
            entry.boatFlyCheck = null;
            entry.boatFlySession = null;
            entry.speedCheck = null;
            entry.speedSession = null;
            entry.reachCheck = null;
            entry.reachSession = null;
            retireLocked(entry);
        }

        if (!allowRecovery || scheduler == null || player == null) {
            discardClosedSessions(playerId, autoTotem, autoTotemSession, boatFly, boatFlySession,
                    speed, speedSession, reach, reachSession);
            return;
        }

        boolean pausedAutoTotem = autoTotem != null && autoTotemSession != null
                && autoTotem.pauseForChannelClosed(playerId, autoTotemSession);
        boolean pausedBoatFly = boatFly != null && boatFlySession != null
                && boatFly.pauseForChannelClosed(playerId, boatFlySession);
        boolean pausedSpeed = speed != null && speedSession != null
                && speed.pauseForChannelClosed(playerId, speedSession);
        boolean pausedReach = reach != null && reachSession != null
                && reach.pauseForChannelClosed(playerId, reachSession);

        if (!pausedAutoTotem && !pausedBoatFly && !pausedSpeed && !pausedReach) {
            return;
        }

        Runnable cleanup = () -> {
            if (pausedAutoTotem) {
                autoTotem.discardClosedSession(playerId, autoTotemSession);
            }
            if (pausedBoatFly) {
                boatFly.discardClosedSession(playerId, boatFlySession);
            }
            if (pausedSpeed) {
                speed.discardClosedSession(playerId, speedSession);
            }
            if (pausedReach) {
                reach.discardClosedSession(playerId, reachSession);
            }
        };

        SchedulerAdapter.TaskHandle recoveryTask = scheduler.runEntityLater(player, () -> {
            if (!player.isOnline()) {
                cleanup.run();
                return;
            }
            int restored = 0;
            if (pausedAutoTotem && autoTotem.restoreAfterChannelClosed(playerId, autoTotemSession)) {
                restored++;
            } else if (pausedAutoTotem) {
                autoTotem.discardClosedSession(playerId, autoTotemSession);
            }
            if (pausedBoatFly && boatFly.restoreAfterChannelClosed(playerId, boatFlySession)) {
                restored++;
            } else if (pausedBoatFly) {
                boatFly.discardClosedSession(playerId, boatFlySession);
            }
            if (pausedSpeed && speed.restoreAfterChannelClosed(playerId, speedSession)) {
                restored++;
            } else if (pausedSpeed) {
                speed.discardClosedSession(playerId, speedSession);
            }
            if (pausedReach && reach.restoreAfterChannelClosed(playerId, reachSession)) {
                restored++;
            } else if (pausedReach) {
                reach.discardClosedSession(playerId, reachSession);
            }
            if (restored > 0 && logger != null) {
                logger.warning("[NLAC] Packet monitoring was lost while " + name
                        + " remained online; restored " + restored + " check session(s).");
            }
        }, cleanup, CHANNEL_RECOVERY_DELAY_TICKS);

        if (recoveryTask == null || recoveryTask.isCancelled()) {
            cleanup.run();
        }
    }

    private static void discardClosedSessions(
            UUID playerId,
            AutoTotemCheck autoTotem, AutoTotemCheck.Session autoTotemSession,
            BoatFlyCheck boatFly, BoatFlyCheck.Session boatFlySession,
            SpeedCheck speed, SpeedCheck.Session speedSession,
            ReachCheck reach, ReachCheck.PlayerData reachSession
    ) {
        if (autoTotem != null && autoTotemSession != null) {
            autoTotem.discardClosedSession(playerId, autoTotemSession);
        }
        if (boatFly != null && boatFlySession != null) {
            boatFly.discardClosedSession(playerId, boatFlySession);
        }
        if (speed != null && speedSession != null) {
            speed.discardClosedSession(playerId, speedSession);
        }
        if (reach != null && reachSession != null) {
            reach.discardClosedSession(playerId, reachSession);
        }
    }

    private final class BridgeHandler extends ChannelDuplexHandler {
        private final PlayerChannelEntry entry;

        private BridgeHandler(PlayerChannelEntry entry) {
            this.entry = entry;
        }

        @Override
        public void channelRead(ChannelHandlerContext context, Object message) throws Exception {
            if (message != null && !entry.retired && entry.handler == this) {
                InboundPacketKind kind = INBOUND_KINDS.get(message.getClass());
                if (kind != InboundPacketKind.OTHER) {
                    classifiedPackets.increment();
                    dispatchInbound(kind, message);
                } else {
                    unclassifiedPackets.increment();
                }
            }
            super.channelRead(context, message);
        }

        @Override
        public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) throws Exception {
            if (message != null && !entry.retired && entry.handler == this) {
                ReachCheck reach = entry.reachCheck;
                if (reach != null && OUTBOUND_KINDS.get(message.getClass()) == OutboundPacketKind.KEEP_ALIVE_OUT) {
                    ReachCheck.PlayerData reachSession = entry.reachSession;
                    if (reachSession != null && reach.isEnabled()) {
                        reach.onOutboundKeepAlivePacket(reachSession, message, System.nanoTime());
                    }
                }
            }
            super.write(context, message, promise);
        }

        private void dispatchInbound(InboundPacketKind kind, Object message) {
            switch (kind) {
                case MOVEMENT -> {
                    SpeedCheck speed = entry.speedCheck;
                    SpeedCheck.Session speedSession = entry.speedSession;
                    if (speed != null && speedSession != null && speed.isEnabled()) {
                        speed.onInboundMovementPacket(speedSession, message, System.nanoTime());
                    }
                }
                case VEHICLE_MOVE -> {
                    BoatFlyCheck boatFly = entry.boatFlyCheck;
                    BoatFlyCheck.Session boatFlySession = entry.boatFlySession;
                    if (boatFly != null && boatFlySession != null && boatFly.isEnabled()) {
                        boatFly.onInboundVehicleMovePacket(boatFlySession, message, System.nanoTime());
                    }
                }
                case INTERACT -> {
                    ReachCheck reach = entry.reachCheck;
                    ReachCheck.PlayerData reachSession = entry.reachSession;
                    if (reach != null && reachSession != null && reach.isEnabled()) {
                        reach.onInboundInteractPacket(reachSession, message, System.nanoTime());
                    }
                }
                case KEEP_ALIVE_IN -> {
                    ReachCheck reach = entry.reachCheck;
                    ReachCheck.PlayerData reachSession = entry.reachSession;
                    if (reach != null && reachSession != null && reach.isEnabled()) {
                        reach.onInboundKeepAlivePacket(reachSession, message, System.nanoTime());
                    }
                }
                case CONTAINER_CLICK, PLAYER_ACTION, CARRIED_ITEM -> {
                    AutoTotemCheck autoTotem = entry.autoTotemCheck;
                    AutoTotemCheck.Session autoTotemSession = entry.autoTotemSession;
                    if (autoTotem != null && autoTotemSession != null && autoTotem.isEnabled()) {
                        autoTotem.onInboundPacket(autoTotemSession, kind, message, System.nanoTime());
                    }
                }
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext context) throws Exception {
            handleChannelClosed(entry, true);
            super.channelInactive(context);
        }

        @Override
        public void handlerRemoved(ChannelHandlerContext context) {
            synchronized (entry) {
                if (entry.handler == this) {
                    entry.installed = false;
                    entry.installationPending = false;
                    entry.handler = null;
                    Channel currentChannel = entry.channel;
                    if (!entry.retired && entry.hasAnyCheck() && entries.get(entry.playerId) == entry
                            && currentChannel != null && currentChannel.isOpen()) {
                        scheduleRetryLocked(entry);
                    }
                }
            }
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext context, Throwable cause) throws Exception {
            logger.log(Level.FINE, "[NLAC] Shared packet handler error for " + entry.name, cause);
            super.exceptionCaught(context, cause);
        }
    }

    private static final class PlayerChannelEntry {
        private final UUID playerId;
        private final String name;
        private final AtomicBoolean retryScheduled = new AtomicBoolean();
        private final AtomicBoolean retryFailureLogged = new AtomicBoolean();
        private volatile Player player;
        private volatile boolean retired;
        private volatile boolean installed;
        private volatile boolean installationPending;
        private volatile Channel channel;
        private volatile BridgeHandler handler;
        private volatile ChannelFutureListener closeListener;
        private volatile SchedulerAdapter.TaskHandle retryTask;
        private volatile int retryAttempts;
        private volatile long lastInstalledAtNanos = Long.MIN_VALUE;

        private volatile AutoTotemCheck autoTotemCheck;
        private volatile AutoTotemCheck.Session autoTotemSession;
        private volatile BoatFlyCheck boatFlyCheck;
        private volatile BoatFlyCheck.Session boatFlySession;
        private volatile SpeedCheck speedCheck;
        private volatile SpeedCheck.Session speedSession;
        private volatile ReachCheck reachCheck;
        private volatile ReachCheck.PlayerData reachSession;

        private PlayerChannelEntry(UUID playerId, Player player) {
            this.playerId = playerId;
            this.player = player;
            this.name = player.getName();
        }

        private boolean hasAnyCheck() {
            return autoTotemSession != null
                    || boatFlySession != null
                    || speedSession != null
                    || reachSession != null;
        }
    }
}
