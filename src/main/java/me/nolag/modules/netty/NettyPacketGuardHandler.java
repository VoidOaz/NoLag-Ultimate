package me.nolag.modules.netty;

import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.util.ReferenceCountUtil;
import me.nolag.text.AdventureText;
import net.kyori.adventure.text.Component;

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
    private int packetCount = 0;
    private int tabCompleteCount = 0;
    private int customPayloadCount = 0;
    private int windowClickCount = 0;
    private boolean extremeExceededThisSecond = false;
    private volatile boolean installed;
    private volatile boolean kickScheduled;
    private int consecutiveFloodSeconds = 0;
    private int lastFloodSecondPackets = 0;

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
        super.handlerAdded(ctx);
    }

    boolean isInstalled() {
        return installed;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (msg == null || module == null || !module.isEnabled()) {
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
            module.logWarning("Terminating connection of " + playerName + " due to extreme packet flood sustained over "
                    + sustainedSeconds + " consecutive seconds (" + sustainedPackets
                    + " packets/s, threshold " + extremeThreshold + ")");
            ReferenceCountUtil.release(msg);
            kickPlayer(ctx, "Extreme packet flood");
            return;
        }

        if (!consumePacketToken(nowNanos)) {
            module.incrementFloodPacketsBlocked();
            module.logWarning("Packet rate exceeded for " + playerName);
            ReferenceCountUtil.release(msg);
            return;
        }

        // Resolve the profile only for packets that passed the token bucket: dropped flood
        // packets used to pay for a profile lookup too.
        Paper1218PacketInspector.PacketProfile profile = profileFor(msg);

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
                module.logWarning("Inventory window-click flood from " + playerName
                        + "; closing connection to avoid inventory desync");
                kickScheduled = true;
                ReferenceCountUtil.release(msg);
                kickPlayer(ctx, "Inventory packet flood");
                return;
            }
        }

        if (module.isFilterCrashPackets() && profile.crashProne() && PACKET_INSPECTOR.isLikelyCrashPacket(msg, profile)) {
            module.incrementExploitsBlocked();
            module.logWarning("Blocked potential crash-exploit packet (" + msg.getClass().getSimpleName() + ") from " + playerName);
            ReferenceCountUtil.release(msg);
            return;
        }

        if (module.isFilterInvalidMovement() && PACKET_INSPECTOR.isInvalidMovementPacket(msg)) {
            module.incrementExploitsBlocked();
            module.logWarning("Blocked invalid coordinate exploit packet from " + playerName);
            ReferenceCountUtil.release(msg);
            return;
        }

        super.channelRead(ctx, msg);
    }

    void rollSecondWindow(long nowSecond) {
        if (packetCount > 0 && module != null) {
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
        NettyProtectionModule owner = module;
        var scheduler = (owner != null && owner.getPlugin() != null && owner.getPlugin().isEnabled())
                ? owner.getPlugin().getSchedulerAdapter()
                : null;
        if (scheduler == null) {
            if (ctx != null) {
                ctx.close();
            }
            kickScheduled = false;
            return;
        }

        Channel channel = ctx != null ? ctx.channel() : null;
        if (channel != null && channel.isOpen()) {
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
            if (!owner.getPlugin().isEnabled()) {
                kickScheduled = false;
                if (channel != null && channel.isOpen()) {
                    channel.close();
                }
                return;
            }
            org.bukkit.entity.Player player = org.bukkit.Bukkit.getPlayer(playerUuid);
            if (player == null || !player.isOnline()) {
                kickScheduled = false;
                if (channel != null && channel.isOpen()) {
                    channel.close();
                }
                return;
            }
            var kickTask = scheduler.runEntity(player, () -> {
                try {
                    if (player.isOnline()) {
                        player.kick(AdventureText.deserialize("&c[NoLag] ").append(Component.text(reason)));
                    } else if (channel != null && channel.isOpen()) {
                        channel.close();
                    }
                } finally {
                    kickScheduled = false;
                }
            }, () -> {
                kickScheduled = false;
                if (channel != null && channel.isOpen()) {
                    channel.close();
                }
            });
            if (kickTask == null || kickTask.isCancelled()) {
                kickScheduled = false;
                if (channel != null && channel.isOpen()) {
                    channel.close();
                }
            }
        });
        if (dispatch == null || dispatch.isCancelled()) {
            kickScheduled = false;
            if (ctx != null) {
                ctx.close();
            }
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
        installed = false;
        flushInspected();

        if (module != null) {
            module.unregisterChannel(playerUuid, ctx.channel(), this);
        }
        super.channelInactive(ctx);
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
        installed = false;
        flushInspected();
        if (module != null) {
            module.unregisterChannel(playerUuid, ctx.channel(), this);
        }
        super.handlerRemoved(ctx);
    }

    private void flushInspected() {
        if (packetCount > 0) {
            if (module != null) {
                module.addPacketsInspected(packetCount);
            }
            packetCount = 0;
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        if (isBenignNetworkException(cause)) {

            ctx.close();
            return;
        }

        if (module != null) {
            module.getLogger().log(Level.FINE, "[NoLag-Netty] Non-network channel exception for " + playerName + ": " + cause, cause);
        }
        super.exceptionCaught(ctx, cause);
    }

    private boolean isBenignNetworkException(Throwable cause) {
        if (cause == null) {
            return false;
        }
        if (cause instanceof java.io.IOException) {
            return true;
        }
        String msg = cause.getMessage();
        return msg != null && (msg.contains("Connection reset")
                || msg.contains("An existing connection was forcibly closed")
                || msg.contains("Broken pipe"));
    }

}
