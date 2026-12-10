package me.nolag.modules.netty;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelPipeline;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.GlobalEventExecutor;
import io.netty.util.concurrent.Promise;
import org.bukkit.entity.Player;

import java.util.concurrent.RejectedExecutionException;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class NettyChannelInjector {
    public static final String HANDLER_NAME = "nolag_netty_guard";

    private final Logger logger;
    private final NettyServerAdapter serverAdapter;

    NettyChannelInjector(Logger logger, NettyServerAdapter serverAdapter) {
        this.logger = logger;
        this.serverAdapter = serverAdapter;
    }

    public Channel getChannel(Player player) {
        return serverAdapter.getPlayerChannel(player);
    }

    public Future<Boolean> inject(Channel channel, ChannelHandler handler) {
        if (channel == null || handler == null || !channel.isOpen() || !channel.isRegistered()) {
            return GlobalEventExecutor.INSTANCE.newSucceededFuture(Boolean.FALSE);
        }

        ChannelPipeline pipeline = channel.pipeline();
        if (pipeline == null) {
            return GlobalEventExecutor.INSTANCE.newSucceededFuture(Boolean.FALSE);
        }

        EventExecutor executor = channel.eventLoop();
        Promise<Boolean> promise = executor.newPromise();
        Runnable task = () -> {
            boolean success;
            try {
                success = channel.isOpen() && performInjection(pipeline, handler);
            } catch (RuntimeException | LinkageError exception) {
                logger.log(Level.FINE, "[NoLag-Netty] Failed to inject pipeline", exception);
                success = false;
            }
            promise.setSuccess(success);
        };

        if (executor.inEventLoop()) {
            task.run();
        } else {
            try {
                executor.execute(task);
            } catch (RejectedExecutionException exception) {
                promise.setSuccess(false);
            }
        }
        return promise;
    }

    private boolean performInjection(ChannelPipeline pipeline, ChannelHandler handler) {
        ChannelHandler existing = pipeline.get(HANDLER_NAME);
        if (existing == handler) {
            return true;
        }

        if (pipeline.get("packet_handler") == null) {
            return false;
        }

        if (existing != null) {
            pipeline.remove(HANDLER_NAME);
        }
        pipeline.addBefore("packet_handler", HANDLER_NAME, handler);
        return pipeline.get(HANDLER_NAME) == handler;
    }

    public Future<?> uninject(Player player) {
        Channel channel = getChannel(player);
        if (channel == null) {
            return GlobalEventExecutor.INSTANCE.newSucceededFuture(null);
        }
        return uninjectChannel(channel);
    }

    public Future<?> uninjectChannel(Channel channel) {
        return uninjectChannel(channel, null);
    }

    Future<?> uninjectChannel(Channel channel, ChannelHandler expected) {
        if (channel == null) {
            return GlobalEventExecutor.INSTANCE.newSucceededFuture(null);
        }

        ChannelPipeline pipeline = channel.pipeline();
        if (pipeline == null) {
            return GlobalEventExecutor.INSTANCE.newSucceededFuture(null);
        }

        EventExecutor executor = channel.eventLoop();
        if (executor.inEventLoop()) {
            removeHandler(pipeline, expected);
            return executor.newSucceededFuture(null);
        }
        try {
            return executor.submit(() -> removeHandler(pipeline, expected));
        } catch (RejectedExecutionException exception) {
            return GlobalEventExecutor.INSTANCE.newSucceededFuture(null);
        }
    }

    private void removeHandler(ChannelPipeline pipeline, ChannelHandler expected) {
        try {
            ChannelHandler installed = pipeline.get(HANDLER_NAME);
            if (installed != null && (expected == null || installed == expected)) {
                pipeline.remove(HANDLER_NAME);
            }
        } catch (RuntimeException | LinkageError exception) {
            logger.log(Level.FINE, "[NoLag-Netty] Failed to remove pipeline handler", exception);
        }
    }

    public boolean isInitialized() {
        return serverAdapter.isAvailable();
    }
}
