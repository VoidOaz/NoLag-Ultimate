package me.nolag.modules.netty;

import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.util.ReferenceCountUtil;
import me.nolag.text.AdventureText;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

public final class NettyPacketGuardHandler extends ChannelDuplexHandler {

    private static final Paper1218PacketInspector PACKET_INSPECTOR = new Paper1218PacketInspector();

    private final NettyProtectionModule module;
    private final UUID playerUuid;
    private final String playerName;

    private long currentSecond = Long.MIN_VALUE;
    private int packetCount;
    private int tabCompleteCount;
    private int customPayloadCount;
    private int windowClickCount;
    private boolean extremeExceededThisSecond;
    private volatile boolean installed;
    private volatile boolean kickScheduled;
    private boolean unregistered;
    private int consecutiveFloodSeconds;
    private int lastFloodSecondPackets;

    private double packetTokens = -1.0;
    private long lastRefillNanos = Long.MIN_VALUE;

    public NettyPacketGuardHandler(NettyProtectionModule module, UUID playerUuid, String playerName) {
        this.module = module;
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
        if (msg == null || !module.isEnabled()) {
            super.channelRead(ctx, msg);
            return;
        }

        if (kickScheduled) {
            module.incrementFloodPacketsBlocked();
            ReferenceCountUtil.release(msg);
            return;
        }

        long nowNanos = System.nanoTime();
        long nowSecond = Math.floorDiv(nowNanos, 1_000_000_000L);
        if (nowSecond != currentSecond) {
            rollSecondWindow(nowSecond);
        }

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
            kickScheduled = true;
            module.incrementFloodPacketsBlocked();
            if (module.isWarningLogDue(nowNanos)) {
                module.logWarning("Terminating connection of " + playerName + " due to extreme packet flood sustained over "
                        + sustainedSeconds + " consecutive seconds (" + sustainedPackets
                        + " packets/s, threshold " + extremeThreshold + ")");
            }
            ReferenceCountUtil.release(msg);
            kickPlayer(ctx, "Extreme packet flood");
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
                if (module.isWarningLogDue(nowNanos)) {
                    module.logWarning("Inventory window-click flood from " + playerName
                            + "; closing connection to avoid inventory desync");
                }
                kickScheduled = true;
                ReferenceCountUtil.release(msg);
                kickPlayer(ctx, "Inventory packet flood");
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

    void rollSecondWindow(long nowSecond) {
        if (packetCount > 0) {
            module.addPacketsInspected(packetCount);
        }

        if (currentSecond != Long.MIN_VALUE) {
            long elapsedSeconds = Math.max(1L, nowSecond - currentSecond);
            if (elapsedSeconds == 1L && extremeExceededThisSecond) {
                consecutiveFloodSeconds++;
                lastFloodSecondPackets = packetCount;
            } else {
                int decay = (int) Math.min(consecutiveFloodSeconds, elapsedSeconds);
                consecutiveFloodSeconds = Math.max(0, consecutiveFloodSeconds - decay);
                if (consecutiveFloodSeconds == 0) {
                    lastFloodSecondPackets = 0;
                }
            }
        } else {
            consecutiveFloodSeconds = 0;
            lastFloodSecondPackets = 0;
        }
        currentSecond = nowSecond;
        packetCount = 0;
        tabCompleteCount = 0;
        customPayloadCount = 0;
        windowClickCount = 0;
        extremeExceededThisSecond = false;
    }

    private void kickPlayer(ChannelHandlerContext ctx, String reason) {
        var scheduler = module.getPlugin().isEnabled() ? module.getPlugin().getSchedulerAdapter() : null;
        if (scheduler == null) {
            ctx.close();
            kickScheduled = false;
            return;
        }

        Channel channel = ctx.channel();
        if (channel.isOpen()) {
            try {
                channel.eventLoop().schedule(() -> {
                    if (channel.isOpen() && kickScheduled) {
                        channel.close();
                    }
                }, 2L, TimeUnit.SECONDS);
            } catch (RejectedExecutionException ignored) {
            }
        }

        var dispatch = scheduler.runGlobal(() -> {
            if (!module.getPlugin().isEnabled()) {
                kickScheduled = false;
                if (channel.isOpen()) {
                    channel.close();
                }
                return;
            }
            Player player = Bukkit.getPlayer(playerUuid);
            if (player == null || !player.isOnline()) {
                kickScheduled = false;
                if (channel.isOpen()) {
                    channel.close();
                }
                return;
            }
            var kickTask = scheduler.runEntity(player, () -> {
                try {
                    if (player.isOnline()) {
                        player.kick(AdventureText.deserialize("&c[NoLag] ").append(Component.text(reason)));
                    } else if (channel.isOpen()) {
                        channel.close();
                    }
                } finally {
                    kickScheduled = false;
                }
            }, () -> {
                kickScheduled = false;
                if (channel.isOpen()) {
                    channel.close();
                }
            });
            if (kickTask == null || kickTask.isCancelled()) {
                kickScheduled = false;
                if (channel.isOpen()) {
                    channel.close();
                }
            }
        });
        if (dispatch == null || dispatch.isCancelled()) {
            kickScheduled = false;
            ctx.close();
        }
    }

    void clearKickScheduled() {
        kickScheduled = false;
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
        kickScheduled = false;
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
