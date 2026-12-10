package me.nolag.modules.netty;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.util.ReferenceCountUtil;

final class NettyPreLoginGuardHandler extends ChannelInboundHandlerAdapter {

    private static final String NAME = "nolag_netty_early_guard";

    private final NettyProtectionModule module;
    private final long generation;

    private double tokens = -1.0;
    private long lastRefillNanos;
    private volatile boolean playStage;
    private volatile boolean closing;

    NettyPreLoginGuardHandler(NettyProtectionModule module, long generation) {
        this.module = module;
        this.generation = generation;
    }

    long generation() {
        return generation;
    }

    static String handlerName() {
        return NAME;
    }

    void markPlayStage() {
        playStage = true;
    }

    boolean isPlayStage() {
        return playStage;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (msg == null || module == null || !module.isEnabled() || !module.isEarlyStageProtectionEnabled()) {
            ctx.fireChannelRead(msg);
            return;
        }
        if (closing) {
            module.incrementFloodPacketsBlocked();
            ReferenceCountUtil.release(msg);
            return;
        }
        if (playStage) {
            ctx.fireChannelRead(msg);
            return;
        }

        int rate = Math.max(1, module.getEarlyStageMaxPacketsPerSecond());
        long now = System.nanoTime();
        if (tokens < 0) {
            tokens = rate;
        } else {
            tokens = Math.min(rate, tokens + Math.max(0L, now - lastRefillNanos) / 1_000_000_000.0 * rate);
        }
        lastRefillNanos = now;
        if (tokens < 1.0) {
            closing = true;
            module.incrementFloodPacketsBlocked();
            module.logWarning("Pre-login packet rate exceeded for " + remoteAddress(ctx));
            ReferenceCountUtil.release(msg);
            ctx.close();
            return;
        }
        tokens -= 1.0;
        ctx.fireChannelRead(msg);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        ctx.fireExceptionCaught(cause);
    }

    private String remoteAddress(ChannelHandlerContext ctx) {
        try {
            var channel = ctx.channel();
            return channel == null ? "unknown" : String.valueOf(channel.remoteAddress());
        } catch (RuntimeException exception) {
            return "unknown";
        }
    }
}
