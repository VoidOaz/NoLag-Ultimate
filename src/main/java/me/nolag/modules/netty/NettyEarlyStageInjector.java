package me.nolag.modules.netty;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.util.concurrent.Future;
import me.nolag.NoLag;
import me.nolag.platform.SchedulerAdapter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

final class NettyEarlyStageInjector {
    private static final String ACCEPT_GUARD = "nolag_accept_guard";
    private static final String CHILD_INITIALIZER = "nolag_child_initializer";
    private static final String PENDING_GUARD = "nolag_pending_guard";
    private static final int MAX_ATTEMPTS = 30;

    private final NoLag plugin;
    private final NettyProtectionModule module;
    private final NettyServerAdapter serverAdapter;
    private final Logger logger;
    private final Set<Channel> listeners = ConcurrentHashMap.newKeySet();
    private final Set<Channel> children = ConcurrentHashMap.newKeySet();
    private final Map<Channel, ChannelHandler> childGuards = new ConcurrentHashMap<>();
    private final AtomicLong lifecycleGeneration = new AtomicLong();
    private final Object lifecycleLock = new Object();
    private volatile boolean stopped = true;
    private volatile SchedulerAdapter.TaskHandle retryTask;

    NettyEarlyStageInjector(NoLag plugin, NettyProtectionModule module, NettyServerAdapter serverAdapter) {
        this.plugin = plugin;
        this.module = module;
        this.serverAdapter = serverAdapter;
        this.logger = plugin.getLogger();
    }

    void enable() {
        synchronized (lifecycleLock) {
            if (!module.isEnabled()
                    || !(module.isEarlyStageProtectionEnabled() || module.isProtectConcurrentConnectionFlood())) {
                disable();
                return;
            }
            if (stopped) {
                stopped = false;
                lifecycleGeneration.incrementAndGet();
            }
            scheduleHook();
        }
    }

    boolean hasActiveListener() {
        boolean active = false;
        for (Channel listener : listeners) {
            if (!listener.isOpen() || !listener.isRegistered()) {
                listeners.remove(listener);
            } else {
                active = true;
            }
        }
        return active;
    }

    void scheduleHook() {
        synchronized (lifecycleLock) {
            if (stopped || !plugin.isEnabled() || !module.isEnabled()
                    || !(module.isEarlyStageProtectionEnabled() || module.isProtectConcurrentConnectionFlood())) {
                return;
            }
            if (hasActiveListener()) {
                return;
            }
            SchedulerAdapter.TaskHandle existingTask = retryTask;
            if (existingTask != null && !existingTask.isCancelled()) {
                return;
            }

            SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
            if (scheduler == null) {
                attemptHook(lifecycleGeneration.get(), null);
                return;
            }

            long generation = lifecycleGeneration.get();
            AtomicInteger attempts = new AtomicInteger();
            AtomicBoolean finalDispatched = new AtomicBoolean();
            retryTask = scheduler.runGlobalTimer(() -> {
                if (stopped || lifecycleGeneration.get() != generation || finalDispatched.get()) {
                    cancelRetryTask();
                    return;
                }
                if (hasActiveListener()) {
                    cancelRetryTask();
                    return;
                }
                int attempt = attempts.incrementAndGet();
                if (attempt >= MAX_ATTEMPTS) {
                    finalDispatched.set(true);
                    cancelRetryTask();
                }
                attemptHook(generation, () -> {
                    if (stopped || lifecycleGeneration.get() != generation) {
                        cancelRetryTask();
                        return;
                    }
                    if (hasActiveListener()) {
                        cancelRetryTask();
                        return;
                    }
                    if (attempt >= MAX_ATTEMPTS && module.isEnabled()
                            && (module.isEarlyStageProtectionEnabled() || module.isProtectConcurrentConnectionFlood())) {
                        logger.warning("[NoLag-Netty] Early connection guard is unavailable on this server build. "
                                + "The async pre-login throttle and joined-player guard remain active.");
                    }
                });
            }, 20L, 20L);
        }
    }

    private void cancelRetryTask() {
        synchronized (lifecycleLock) {
            SchedulerAdapter.TaskHandle task = retryTask;
            retryTask = null;
            if (task != null && !task.isCancelled()) {
                task.cancel();
            }
        }
    }

    private void attemptHook(long generation, Runnable onAttemptCompleted) {
        if (stopped || lifecycleGeneration.get() != generation) {
            return;
        }

        List<Future<?>> submitted = new ArrayList<>();
        try {
            for (ChannelFuture future : serverAdapter.findListenerChannels()) {
                Channel listener = future.channel();
                if (listener == null || !listener.isOpen() || !listener.isRegistered()) {
                    continue;
                }

                try {
                    if (listener.eventLoop().inEventLoop()) {
                        attachListenerGuard(listener, generation);
                    } else {
                        submitted.add(listener.eventLoop().submit(() -> attachListenerGuard(listener, generation)));
                    }
                } catch (RejectedExecutionException ignored) {
                }
            }
        } catch (RuntimeException exception) {
            logger.log(Level.FINE, "[NoLag-Netty] Listener discovery failed", exception);
        }

        if (submitted.isEmpty()) {
            if (onAttemptCompleted != null) {
                onAttemptCompleted.run();
            }
            return;
        }

        if (onAttemptCompleted != null) {
            AtomicInteger remaining = new AtomicInteger(submitted.size());
            for (Future<?> taskFuture : submitted) {
                taskFuture.addListener(ignored -> {
                    if (hasActiveListener()) {
                        cancelRetryTask();
                    }
                    if (remaining.decrementAndGet() == 0) {
                        onAttemptCompleted.run();
                    }
                });
            }
        }
    }

    private void attachListenerGuard(Channel listener, long generation) {
        if (stopped || lifecycleGeneration.get() != generation || !listener.isOpen()) {
            return;
        }

        ChannelPipeline pipeline = listener.pipeline();
        if (pipeline.get(ACCEPT_GUARD) != null) {
            registerListener(listener);
            return;
        }

        String acceptor = null;
        for (String name : pipeline.names()) {
            ChannelHandler handler = pipeline.get(name);
            if (handler != null && (handler.getClass().getSimpleName().equals("ServerBootstrapAcceptor")
                    || handler.getClass().getName().contains("ServerBootstrapAcceptor"))) {
                acceptor = name;
                break;
            }
        }
        if (acceptor == null) {
            return;
        }

        try {
            pipeline.addBefore(acceptor, ACCEPT_GUARD, new AcceptGuardHandler(generation));
            if (stopped || lifecycleGeneration.get() != generation) {
                ChannelHandler current = pipeline.get(ACCEPT_GUARD);
                if (current instanceof AcceptGuardHandler guard && guard.generation == generation) {
                    pipeline.remove(guard);
                }
                return;
            }
            registerListener(listener);
        } catch (RuntimeException exception) {
            logger.log(Level.FINE, "[NoLag-Netty] Could not attach listener guard", exception);
        }
    }

    private void registerListener(Channel listener) {
        if (listeners.add(listener)) {
            if (stopped || !listener.isOpen()) {
                listeners.remove(listener);
                return;
            }
            listener.closeFuture().addListener(ignored -> listeners.remove(listener));
        }
    }

    private final class AcceptGuardHandler extends ChannelInboundHandlerAdapter {
        private final long generation;

        private AcceptGuardHandler(long generation) {
            this.generation = generation;
        }

        @Override
        public void channelRead(ChannelHandlerContext context, Object message) throws Exception {
            if (message instanceof Channel child && !stopped
                    && lifecycleGeneration.get() == generation && module.isEnabled()) {
                try {
                    children.add(child);
                    if (stopped || lifecycleGeneration.get() != generation) {
                        children.remove(child);
                        context.fireChannelRead(message);
                        return;
                    }
                    child.closeFuture().addListener(ignored -> {
                        children.remove(child);
                        if (child.eventLoop().inEventLoop()) {
                            childGuards.remove(child);
                        } else {
                            try {
                                child.eventLoop().execute(() -> childGuards.remove(child));
                            } catch (RejectedExecutionException rejected) {
                                childGuards.remove(child);
                            }
                        }
                    });
                    child.pipeline().addLast(CHILD_INITIALIZER, new ChildGuardInitializer(generation));
                } catch (RuntimeException exception) {
                    children.remove(child);
                    logger.log(Level.FINE, "[NoLag-Netty] Child guard setup failed", exception);
                }
            }
            context.fireChannelRead(message);
        }
    }

    private final class ChildGuardInitializer extends ChannelInitializer<Channel> {
        private final long generation;

        private ChildGuardInitializer(long generation) {
            this.generation = generation;
        }

        @Override
        protected void initChannel(Channel channel) {
            if (stopped || lifecycleGeneration.get() != generation
                    || !module.isEnabled() || !channel.isOpen() || !channel.isRegistered()) {
                return;
            }
            if (!module.tryAcquireConnectionSlot(channel)) {
                channel.close();
                return;
            }
            if (!module.isEarlyStageProtectionEnabled() || stopped || lifecycleGeneration.get() != generation) {
                return;
            }
            try {
                ChannelPipeline pipeline = channel.pipeline();
                if (pipeline.get(NettyPreLoginGuardHandler.handlerName()) == null
                        && pipeline.get(PENDING_GUARD) == null) {
                    pipeline.addLast(PENDING_GUARD, new PendingGuardAttachmentHandler(generation));
                }
                channel.eventLoop().execute(() -> installChildGuard(channel, generation, false));
            } catch (RuntimeException ignored) {
            }
        }
    }

    private final class PendingGuardAttachmentHandler extends ChannelInboundHandlerAdapter {
        private final long generation;

        private PendingGuardAttachmentHandler(long generation) {
            this.generation = generation;
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) throws Exception {
            tryAttachAndDetach(ctx, false);
            super.channelActive(ctx);
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            tryAttachAndDetach(ctx, true);
            super.channelRead(ctx, msg);
        }

        private boolean tryAttachAndDetach(ChannelHandlerContext ctx, boolean warnIfUnavailable) {
            Channel channel = ctx.channel();
            if (stopped || lifecycleGeneration.get() != generation
                    || !module.isEnabled() || !module.isEarlyStageProtectionEnabled() || !channel.isOpen()) {
                removeSelf(ctx);
                return true;
            }
            if (installChildGuard(channel, generation, warnIfUnavailable) || warnIfUnavailable) {
                removeSelf(ctx);
                return true;
            }
            return false;
        }

        private void removeSelf(ChannelHandlerContext ctx) {
            try {
                if (ctx.pipeline().get(PENDING_GUARD) == this) {
                    ctx.pipeline().remove(this);
                }
            } catch (RuntimeException ignored) {
            }
        }
    }

    void installChildGuard(Channel child, long generation) {
        installChildGuard(child, generation, true);
    }

    boolean installChildGuard(Channel child, long generation, boolean warnIfUnavailable) {
        if (!child.eventLoop().inEventLoop()) {
            try {
                child.eventLoop().execute(() -> installChildGuard(child, generation, warnIfUnavailable));
            } catch (RejectedExecutionException ignored) {
            }
            return false;
        }
        ChannelPipeline pipeline = child.pipeline();
        if (stopped || lifecycleGeneration.get() != generation
                || !module.isEnabled() || !child.isOpen() || !module.isEarlyStageProtectionEnabled()) {
            removePendingGuard(pipeline, generation);
            return false;
        }
        String name = NettyPreLoginGuardHandler.handlerName();
        if (pipeline.get(name) != null) {
            removePendingGuard(pipeline, generation);
            return true;
        }
        NettyPreLoginGuardHandler guard = new NettyPreLoginGuardHandler(module, generation);
        if (attachDecodedGuard(pipeline, name, guard)) {
            childGuards.put(child, guard);
            removePendingGuard(pipeline, generation);
            if (stopped || lifecycleGeneration.get() != generation) {
                childGuards.remove(child, guard);
                try {
                    if (pipeline.get(name) == guard) {
                        pipeline.remove(guard);
                    }
                } catch (RuntimeException ignored) {
                }
                return false;
            }
            return true;
        }
        if (warnIfUnavailable && child.isActive()) {
            removePendingGuard(pipeline, generation);
            module.logWarning("Early decoded pipeline unavailable; pre-login throttle remains active.");
        }
        return false;
    }

    private void removePendingGuard(ChannelPipeline pipeline, long generation) {
        try {
            ChannelHandler pending = pipeline.get(PENDING_GUARD);
            if (pending instanceof PendingGuardAttachmentHandler attachment && attachment.generation <= generation) {
                pipeline.remove(pending);
            }
        } catch (RuntimeException ignored) {
        }
    }

    static boolean attachDecodedGuard(ChannelPipeline pipeline, String name, ChannelHandler guard) {
        if (pipeline.get("packet_handler") != null) {
            pipeline.addBefore("packet_handler", name, guard);
            return true;
        }
        if (pipeline.get("decoder") != null) {
            pipeline.addAfter("decoder", name, guard);
            return true;
        }
        return false;
    }

    boolean hasChildGuard(Channel child) {
        return child != null
                && child.isOpen()
                && children.contains(child)
                && child.pipeline().get(NettyPreLoginGuardHandler.handlerName()) != null;
    }

    void markPlayStage(Channel child) {
        if (!child.isOpen() || !child.isRegistered()) {
            return;
        }
        Runnable task = () -> {
            ChannelHandler guard = childGuards.get(child);
            if (guard instanceof NettyPreLoginGuardHandler earlyGuard) {
                earlyGuard.markPlayStage();
            }
            if (!child.isOpen() || !child.isRegistered()) {
                return;
            }
            try {
                ChannelHandler pipelineGuard = child.pipeline().get(NettyPreLoginGuardHandler.handlerName());
                if (pipelineGuard instanceof NettyPreLoginGuardHandler earlyGuard && earlyGuard != guard) {
                    earlyGuard.markPlayStage();
                }
            } catch (RuntimeException ignored) {
            }
        };
        if (child.eventLoop().inEventLoop()) {
            task.run();
        } else {
            try {
                child.eventLoop().execute(task);
            } catch (RejectedExecutionException ignored) {
            }
        }
    }

    void removeChildGuard(Channel child) {
        if (!child.isOpen() || !child.isRegistered()) {
            childGuards.remove(child);
            return;
        }
        Runnable task = () -> {
            ChannelHandler expected = childGuards.remove(child);
            try {
                ChannelPipeline pipeline = child.pipeline();
                String name = NettyPreLoginGuardHandler.handlerName();
                ChannelHandler current = pipeline.get(name);
                if (current != null && (expected == null || current == expected)) {
                    pipeline.remove(name);
                }
            } catch (RuntimeException ignored) {
            }
        };
        if (child.eventLoop().inEventLoop()) {
            task.run();
        } else {
            try {
                child.eventLoop().execute(task);
            } catch (RejectedExecutionException ignored) {
                childGuards.remove(child);
            }
        }
    }

    void disable() {
        detachAllAsync();
    }

    void shutdown() {
        detachAllAsync();
    }

    private void detachAllAsync() {
        long removeUpToGeneration;
        List<Channel> listenerSnapshot;
        List<Channel> childSnapshot;
        synchronized (lifecycleLock) {
            stopped = true;
            removeUpToGeneration = lifecycleGeneration.getAndIncrement();
            cancelRetryTask();
            listenerSnapshot = new ArrayList<>(listeners);
            childSnapshot = new ArrayList<>(children);
            listeners.clear();
            children.clear();
        }

        for (Channel listener : listenerSnapshot) {
            if (!listener.isOpen() || !listener.isRegistered()) {
                continue;
            }
            Runnable detachListener = () -> {
                try {
                    ChannelHandler current = listener.pipeline().get(ACCEPT_GUARD);
                    if (current instanceof AcceptGuardHandler guard && guard.generation <= removeUpToGeneration) {
                        listener.pipeline().remove(guard);
                    }
                } catch (RuntimeException ignored) {
                }
            };
            try {
                if (listener.eventLoop().inEventLoop()) {
                    detachListener.run();
                } else {
                    listener.eventLoop().execute(detachListener);
                }
            } catch (RejectedExecutionException ignored) {
            }
        }

        for (Channel child : childSnapshot) {
            if (!child.isOpen() || !child.isRegistered()) {
                childGuards.remove(child);
                continue;
            }
            Runnable detachChild = () -> {
                ChannelHandler expectedGuard = childGuards.remove(child);
                try {
                    ChannelPipeline pipeline = child.pipeline();
                    ChannelHandler initializer = pipeline.get(CHILD_INITIALIZER);
                    if (initializer instanceof ChildGuardInitializer init && init.generation <= removeUpToGeneration) {
                        pipeline.remove(init);
                    }
                    removePendingGuard(pipeline, removeUpToGeneration);
                    detachStaleChildPreLoginGuard(pipeline, expectedGuard, removeUpToGeneration);
                } catch (RuntimeException ignored) {
                }
            };
            try {
                if (child.eventLoop().inEventLoop()) {
                    detachChild.run();
                } else {
                    child.eventLoop().execute(detachChild);
                }
            } catch (RejectedExecutionException ignored) {
                childGuards.remove(child);
            }
        }
    }

    static boolean detachStaleChildPreLoginGuard(ChannelPipeline pipeline,
                                                 ChannelHandler expectedGuard,
                                                 long removeUpToGeneration) {
        String name = NettyPreLoginGuardHandler.handlerName();
        ChannelHandler currentGuard = pipeline.get(name);
        if (currentGuard == null) {
            return false;
        }
        boolean matchesExpected = expectedGuard != null && currentGuard == expectedGuard;
        boolean matchesStaleGeneration = currentGuard instanceof NettyPreLoginGuardHandler earlyGuard
                && earlyGuard.generation() <= removeUpToGeneration;
        if (matchesExpected || matchesStaleGeneration) {
            pipeline.remove(currentGuard);
            return true;
        }
        return false;
    }
}
