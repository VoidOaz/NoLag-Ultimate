package me.nolag.modules.netty;

import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.util.ReferenceCountUtil;
import me.nolag.text.AdventureText;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;

import io.netty.util.concurrent.ScheduledFuture;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;

public final class NettyPacketGuardHandler extends ChannelDuplexHandler {

    private static final long SECOND_NANOS = 1_000_000_000L;
    private static final Paper1218PacketInspector PACKET_INSPECTOR = new Paper1218PacketInspector();

    private enum KickState {
        IDLE,
        SCHEDULED,
        CLOSING
    }

    private final NettyProtectionModule module;
    private final UUID playerUuid;
    private final String playerName;
    private final Player player;

    private long windowStartNanos = Long.MIN_VALUE;
    private int packetCount;
    private int tabCompleteCount;
    private int customPayloadCount;
    private int windowClickCount;
    private boolean extremeExceededThisSecond;
    private volatile boolean installed;
    private final AtomicReference<KickState> kickState = new AtomicReference<>(KickState.IDLE);
    private volatile ScheduledFuture<?> kickTimeoutFuture;
    private boolean unregistered;
    private int consecutiveFloodSeconds;
    private int lastFloodSecondPackets;

    private double packetTokens = -1.0;
    private long lastRefillNanos = Long.MIN_VALUE;

    public NettyPacketGuardHandler(NettyProtectionModule module, Player player, UUID playerUuid, String playerName) {
        this.module = module;
        this.player = player;
        this.playerUuid = playerUuid;
        this.playerName = playerName;
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) throws Exception {
        installed = true;
        unregistered = false;
        super.handlerAdded(ctx);
    }

    boolean isInstalled() {
        return installed;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (msg == null) {
            return;
        }
        if (!module.isEnabled()) {
            super.channelRead(ctx, msg);
            return;
        }

        if (kickState.get() != KickState.IDLE) {
            module.incrementFloodPacketsBlocked();
            ReferenceCountUtil.release(msg);
            return;
        }

        long nowNanos = System.nanoTime();
        advanceWindowIfDue(nowNanos);

        if (packetCount < Integer.MAX_VALUE) packetCount++;

        int extremeThreshold = module.getExtremeFloodThreshold();
        if (packetCount > extremeThreshold) {
            extremeExceededThisSecond = true;
        }
        if (module.isDisconnectOnExtremeFlood()
                && (consecutiveFloodSeconds >= 2 || (consecutiveFloodSeconds == 1 && extremeExceededThisSecond))) {
            int sustainedSeconds = Math.max(2, consecutiveFloodSeconds + (extremeExceededThisSecond ? 1 : 0));
            int sustainedPackets = extremeExceededThisSecond ? packetCount : lastFloodSecondPackets;
            consecutiveFloodSeconds = 0;
            lastFloodSecondPackets = 0;
            extremeExceededThisSecond = false;
            module.incrementFloodPacketsBlocked();
            if (kickState.compareAndSet(KickState.IDLE, KickState.SCHEDULED)) {
                if (module.isWarningLogDue(nowNanos)) {
                    module.logWarning("Terminating connection of " + playerName + " due to extreme packet flood sustained over "
                            + sustainedSeconds + " consecutive seconds (" + sustainedPackets
                            + " packets/s, threshold " + extremeThreshold + ")");
                }
                kickPlayer(ctx, "Extreme packet flood");
            }
            ReferenceCountUtil.release(msg);
            return;
        }

        Paper1218PacketInspector.PacketProfile profile = profileFor(msg);

        if (!consumePacketToken(nowNanos)) {
            if (!profile.criticalSync()) {
                module.incrementFloodPacketsBlocked();
                if (module.isWarningLogDue(nowNanos)) {
                    module.logWarning("Packet rate exceeded for " + playerName);
                }
                ReferenceCountUtil.release(msg);
                return;
            }
        }

        if (module.isProtectTabCompleteFlood() && profile.tabComplete()) {
            tabCompleteCount++;
            if (tabCompleteCount > module.getMaxTabCompletePerSecond()) {
                module.incrementFloodPacketsBlocked();
                ReferenceCountUtil.release(msg);
                return;
            }
        } else if (module.isProtectCustomPayloadFlood() && profile.customPayload()) {
            customPayloadCount++;
            if (customPayloadCount > module.getMaxCustomPayloadPerSecond()) {
                module.incrementFloodPacketsBlocked();
                ReferenceCountUtil.release(msg);
                return;
            }
        } else if (module.isProtectWindowClickFlood() && profile.windowClick()) {
            windowClickCount++;
            if (windowClickCount > module.getMaxWindowClickPerSecond()) {
                module.incrementFloodPacketsBlocked();
                if (kickState.compareAndSet(KickState.IDLE, KickState.SCHEDULED)) {
                    if (module.isWarningLogDue(nowNanos)) {
                        module.logWarning("Inventory window-click flood from " + playerName
                                + "; closing connection to avoid inventory desync");
                    }
                    kickPlayer(ctx, "Inventory packet flood");
                }
                ReferenceCountUtil.release(msg);
                return;
            }
        }

        if (module.isFilterCrashPackets() && profile.crashProne() && PACKET_INSPECTOR.isLikelyCrashPacket(msg, profile)) {
            module.incrementExploitsBlocked();
            if (module.isWarningLogDue(nowNanos)) {
                module.logWarning("Blocked potential crash-exploit packet (" + msg.getClass().getSimpleName() + ") from " + playerName);
            }
            ReferenceCountUtil.release(msg);
            return;
        }

        if (profile.movementPacket() && module.isFilterInvalidMovement()) {
            Paper1218PacketInspector.MovementVerdict movementVerdict = PACKET_INSPECTOR.inspectMovementPacket(msg);
            if (movementVerdict == Paper1218PacketInspector.MovementVerdict.INVALID) {
                module.incrementExploitsBlocked();
                if (module.isWarningLogDue(nowNanos)) {
                    module.logWarning("Blocked invalid coordinate exploit packet from " + playerName);
                }
                ReferenceCountUtil.release(msg);
                return;
            }
            if (movementVerdict == Paper1218PacketInspector.MovementVerdict.UNSUPPORTED
                    && PACKET_INSPECTOR.markUnsupportedMovementLogged(msg.getClass())) {
                module.logWarning("Unsupported movement packet layout (" + msg.getClass().getName()
                        + "); movement coordinate validation bypassed for this packet type");
            }
        }

        super.channelRead(ctx, msg);
    }

    private void advanceWindowIfDue(long nowNanos) {
        if (windowStartNanos == Long.MIN_VALUE) {
            windowStartNanos = nowNanos;
            return;
        }
        long elapsedNanos = nowNanos - windowStartNanos;
        if (elapsedNanos < 0L) {
            flushInspected();
            consecutiveFloodSeconds = 0;
            lastFloodSecondPackets = 0;
            resetWindowCounters();
            windowStartNanos = nowNanos;
            return;
        }
        if (elapsedNanos >= SECOND_NANOS) {
            long elapsedSeconds = elapsedNanos / SECOND_NANOS;
            rollSecondWindow(elapsedSeconds);
            windowStartNanos = elapsedSeconds == 1L ? windowStartNanos + SECOND_NANOS : nowNanos;
        }
    }

    void rollSecondWindow(long elapsedSeconds) {
        if (packetCount > 0) {
            module.addPacketsInspected(packetCount);
        }
        if (elapsedSeconds == 1L && extremeExceededThisSecond) {
            consecutiveFloodSeconds++;
            lastFloodSecondPackets = packetCount;
        } else {
            long boundedElapsed = Math.max(1L, elapsedSeconds);
            int decay = (int) Math.min(consecutiveFloodSeconds, boundedElapsed);
            consecutiveFloodSeconds = Math.max(0, consecutiveFloodSeconds - decay);
            if (consecutiveFloodSeconds == 0) {
                lastFloodSecondPackets = 0;
            }
        }
        resetWindowCounters();
    }

    private void resetWindowCounters() {
        packetCount = 0;
        tabCompleteCount = 0;
        customPayloadCount = 0;
        windowClickCount = 0;
        extremeExceededThisSecond = false;
    }

    private void kickPlayer(ChannelHandlerContext ctx, String reason) {
        Channel channel = ctx.channel();
        var scheduler = module.getPlugin().isEnabled() ? module.getPlugin().getSchedulerAdapter() : null;
        if (scheduler == null) {
            forceCloseChannel(channel);
            return;
        }

        scheduleKickTimeout(channel);

        var dispatch = scheduler.runGlobal(() -> {
            if (kickState.get() == KickState.IDLE) {
                cancelKickTimeout();
                return;
            }
            if (!module.getPlugin().isEnabled()) {
                forceCloseChannel(channel);
                return;
            }
            Player target = player;
            if (target == null) {
                forceCloseChannel(channel);
                return;
            }
            var kickTask = scheduler.runEntity(target, () -> {
                if (kickState.get() == KickState.IDLE) {
                    cancelKickTimeout();
                    return;
                }
                if (target.isOnline()) {
                    target.kick(AdventureText.deserialize("&c[NoLag] ").append(Component.text(reason)));
                    if (kickState.compareAndSet(KickState.SCHEDULED, KickState.CLOSING)) {
                        scheduleKickTimeout(channel);
                    }
                } else {
                    forceCloseChannel(channel);
                }
            }, () -> {
                if (kickState.get() != KickState.IDLE) {
                    forceCloseChannel(channel);
                }
            });
            if (kickTask == null || kickTask.isCancelled()) {
                forceCloseChannel(channel);
            }
        });
        if (dispatch == null || dispatch.isCancelled()) {
            forceCloseChannel(channel);
        }
    }

    private void scheduleKickTimeout(Channel channel) {
        if (!channel.isOpen()) {
            cancelKickTimeout();
            return;
        }
        cancelKickTimeout();
        try {
            ScheduledFuture<?> future = channel.eventLoop().schedule(() -> {
                if (kickState.get() != KickState.IDLE && channel.isOpen()) {
                    kickState.set(KickState.CLOSING);
                    channel.close();
                }
            }, 2L, TimeUnit.SECONDS);
            kickTimeoutFuture = future;
            if (kickState.get() == KickState.IDLE || !channel.isOpen()) {
                future.cancel(false);
                if (kickTimeoutFuture == future) {
                    kickTimeoutFuture = null;
                }
            }
        } catch (RejectedExecutionException ignored) {
            if (kickState.get() != KickState.IDLE && channel.isOpen()) {
                channel.close();
            }
        }
    }

    private void cancelKickTimeout() {
        ScheduledFuture<?> future = kickTimeoutFuture;
        kickTimeoutFuture = null;
        if (future != null) {
            future.cancel(false);
        }
    }

    private void forceCloseChannel(Channel channel) {
        kickState.set(KickState.CLOSING);
        cancelKickTimeout();
        if (channel.isOpen()) {
            channel.close();
        }
    }

    void clearKickScheduled() {
        kickState.set(KickState.IDLE);
        cancelKickTimeout();
    }

    private boolean consumePacketToken(long now) {
        int rate = Math.max(1, module.getMaxPacketRatePerSecond());
        int burst = Math.max(rate, module.getPacketRateBurst());

        if (packetTokens < 0.0) {
            packetTokens = burst;
            lastRefillNanos = now;
        } else {
            long deltaNanos = Math.max(0L, now - lastRefillNanos);
            lastRefillNanos = now;
            double refill = (deltaNanos / 1_000_000_000.0) * rate;
            packetTokens = Math.min(burst, packetTokens + refill);
        }

        if (packetTokens >= 1.0) {
            packetTokens -= 1.0;
            return true;
        }
        return false;
    }

    private Paper1218PacketInspector.PacketProfile profileFor(Object packet) {
        return PACKET_INSPECTOR.profileFor(packet);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        cleanupRegistration(ctx);
        super.channelInactive(ctx);
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
        cleanupRegistration(ctx);
        super.handlerRemoved(ctx);
    }

    private void cleanupRegistration(ChannelHandlerContext ctx) {
        installed = false;
        kickState.set(KickState.IDLE);
        cancelKickTimeout();
        flushInspected();
        if (!unregistered) {
            unregistered = true;
            module.unregisterChannel(playerUuid, ctx.channel(), this);
        }
    }

    private void flushInspected() {
        if (packetCount > 0) {
            module.addPacketsInspected(packetCount);
            packetCount = 0;
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        if (isBenignNetworkException(cause)) {
            ctx.close();
            return;
        }

        module.getLogger().log(Level.FINE, "[NoLag-Netty] Non-network channel exception for " + playerName + ": " + cause, cause);
        super.exceptionCaught(ctx, cause);
    }

    private boolean isBenignNetworkException(Throwable cause) {
        if (cause == null) {
            return false;
        }
        if (cause instanceof IOException) {
            return true;
        }
        String msg = cause.getMessage();
        return msg != null && (msg.contains("Connection reset")
                || msg.contains("An existing connection was forcibly closed")
                || msg.contains("Broken pipe"));
    }
}
