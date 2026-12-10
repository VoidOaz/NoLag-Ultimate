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
import org.bukkit.entity.Player;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class NlacNettyBridge {
    public static final String HANDLER_NAME = "nolag_anticheat";
    private static final int MAX_RETRY_ATTEMPTS = 12;

    private static volatile boolean consoleAlertsEnabled = true;
    private static volatile boolean opAlertsEnabled = true;

    private final java.util.concurrent.atomic.LongAdder classifiedPackets =
            new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder unclassifiedPackets =
            new java.util.concurrent.atomic.LongAdder();

    static void configureAlerts(boolean console, boolean ops) {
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

    public boolean isInstalled(UUID playerId) {
        if (playerId == null) return false;
        PlayerChannelEntry entry = entries.get(playerId);
        if (entry == null || !entry.installed) return false;
        Channel channel = entry.channel;
        return channel != null && channel.isOpen();
    }

    public boolean isBukkitFallbackActive(UUID playerId) {
        return !isInstalled(playerId);
    }

    static boolean isAlertRecipient(Player recipient) {
        return recipient != null
                && recipient.isOnline()
                && ((opAlertsEnabled && recipient.isOp())
                || recipient.hasPermission("nolag.alerts")
                || recipient.hasPermission("nolag.anticheat.notify"));
    }

    static SchedulerAdapter.TaskHandle dispatchAlert(SchedulerAdapter scheduler, Logger logger,
                                                     net.kyori.adventure.text.Component alert,
                                                     String checkLabel, String playerName) {
        if (logger != null) {
            String plain = me.nolag.text.AdventureText.plain(alert);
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
            org.bukkit.entity.Player[] onlinePlayers;
            try {
                onlinePlayers = org.bukkit.Bukkit.getOnlinePlayers().toArray(org.bukkit.entity.Player[]::new);
            } catch (RuntimeException ignored) {
                return;
            }
            for (org.bukkit.entity.Player recipient : onlinePlayers) {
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
        if (player == null || check == null || session == null) return;
        while (true) {
            PlayerChannelEntry entry = obtainEntry(player);
            synchronized (entry) {
                if (entry.retired || entries.get(entry.playerId) != entry) {
                    continue;
                }
                entry.player = player;
                entry.autoTotemCheck = check;
                entry.autoTotemSession = session;
                ensureInjectedLocked(entry);
                return;
            }
        }
    }

    void unregisterAutoTotem(UUID playerId, AutoTotemCheck.Session session) {
        if (playerId == null) return;
        PlayerChannelEntry entry = entries.get(playerId);
        if (entry == null) return;
        synchronized (entry) {
            if (entry.autoTotemSession != session) return;
            entry.autoTotemSession = null;
            entry.autoTotemCheck = null;
            cleanupIfUnusedLocked(entry);
        }
    }

    void registerBoatFly(Player player, BoatFlyCheck check, BoatFlyCheck.Session session) {
        if (player == null || check == null || session == null) return;
        while (true) {
            PlayerChannelEntry entry = obtainEntry(player);
            synchronized (entry) {
                if (entry.retired || entries.get(entry.playerId) != entry) {
                    continue;
                }
                entry.player = player;
                entry.boatFlyCheck = check;
                entry.boatFlySession = session;
                ensureInjectedLocked(entry);
                return;
            }
        }
    }

    void unregisterBoatFly(UUID playerId, BoatFlyCheck.Session session) {
        if (playerId == null) return;
        PlayerChannelEntry entry = entries.get(playerId);
        if (entry == null) return;
        synchronized (entry) {
            if (entry.boatFlySession != session) return;
            entry.boatFlySession = null;
            entry.boatFlyCheck = null;
            cleanupIfUnusedLocked(entry);
        }
    }

    void registerSpeed(Player player, SpeedCheck check, SpeedCheck.Session session) {
        if (player == null || check == null || session == null) return;
        while (true) {
            PlayerChannelEntry entry = obtainEntry(player);
            synchronized (entry) {
                if (entry.retired || entries.get(entry.playerId) != entry) {
                    continue;
                }
                entry.player = player;
                entry.speedCheck = check;
                entry.speedSession = session;
                ensureInjectedLocked(entry);
                return;
            }
        }
    }

    void unregisterSpeed(UUID playerId, SpeedCheck.Session session) {
        if (playerId == null) return;
        PlayerChannelEntry entry = entries.get(playerId);
        if (entry == null) return;
        synchronized (entry) {
            if (entry.speedSession != session) return;
            entry.speedSession = null;
            entry.speedCheck = null;
            cleanupIfUnusedLocked(entry);
        }
    }

    void registerReach(Player player, ReachCheck check, ReachCheck.PlayerData session) {
        if (player == null || check == null || session == null) return;
        while (true) {
            PlayerChannelEntry entry = obtainEntry(player);
            synchronized (entry) {
                if (entry.retired || entries.get(entry.playerId) != entry) {
                    continue;
                }
                entry.player = player;
                entry.reachCheck = check;
                entry.reachSession = session;
                ensureInjectedLocked(entry);
                return;
            }
        }
    }

    void unregisterReach(UUID playerId, ReachCheck.PlayerData session) {
        if (playerId == null) return;
        PlayerChannelEntry entry = entries.get(playerId);
        if (entry == null) return;
        synchronized (entry) {
            if (entry.reachSession != session) return;
            entry.reachSession = null;
            entry.reachCheck = null;
            cleanupIfUnusedLocked(entry);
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
            entry.closeListener = future -> handleChannelClosed(entry);
            channel.closeFuture().addListener(entry.closeListener);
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
                        entry.retryAttempts = 0;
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
        }, () -> handleChannelClosed(entry), 2L);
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
        if (channel == null || expected == null) return;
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

    private void handleChannelClosed(PlayerChannelEntry entry) {
        AutoTotemCheck autoTotem;
        AutoTotemCheck.Session autoTotemSession;
        BoatFlyCheck boatFly;
        BoatFlyCheck.Session boatFlySession;
        SpeedCheck speed;
        SpeedCheck.Session speedSession;
        ReachCheck reach;
        ReachCheck.PlayerData reachSession;

        synchronized (entry) {
            if (!entries.remove(entry.playerId, entry) && entry.retired) {
                return;
            }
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

        if (autoTotem != null && autoTotemSession != null) {
            autoTotem.handleChannelClosed(entry.playerId, autoTotemSession);
        }
        if (boatFly != null && boatFlySession != null) {
            boatFly.handleChannelClosed(entry.playerId, boatFlySession);
        }
        if (speed != null && speedSession != null) {
            speed.handleChannelClosed(entry.playerId, speedSession);
        }
        if (reach != null && reachSession != null) {
            reach.handleChannelClosed(entry.playerId, reachSession);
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
            if (message != null && !entry.retired && entry.handler == this && entry.reachCheck != null) {
                if (OUTBOUND_KINDS.get(message.getClass()) == OutboundPacketKind.KEEP_ALIVE_OUT) {
                    ReachCheck reach = entry.reachCheck;
                    ReachCheck.PlayerData reachSession = entry.reachSession;
                    if (reach != null && reachSession != null && reach.isEnabled()) {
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
                case OTHER -> {
                }
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext context) throws Exception {
            handleChannelClosed(entry);
            super.channelInactive(context);
        }

        @Override
        public void handlerRemoved(ChannelHandlerContext context) {
            if (entry.handler == this) {
                entry.installed = false;
                entry.installationPending = false;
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
