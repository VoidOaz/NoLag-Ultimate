package me.nolag.modules.netty;

import com.google.common.net.InetAddresses;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.util.concurrent.Future;
import me.nolag.NoLag;
import me.nolag.platform.SchedulerAdapter;
import me.nolag.text.AdventureText;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.logging.Logger;

public final class NettyProtectionModule implements Listener {

    private static final Component KICK_CAPACITY_COMPONENT = AdventureText.deserialize(
            "&c[NoLag] Server is under high connection load. Please try again shortly.");
    private static final Component KICK_THROTTLE_COMPONENT = AdventureText.deserialize(
            "&c[NoLag] Too many connection attempts from your network. Please wait a moment.");
    private static final long WARNING_LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(5);

    private final NoLag plugin;
    private final NettyServerAdapter serverAdapter;
    private final NettyChannelInjector injector;
    private final NettyEarlyStageInjector earlyStageInjector;

    private volatile boolean enabled = true;
    private volatile int maxPacketRatePerSecond = 500;
    private volatile int packetRateBurst = 700;
    private volatile boolean disconnectOnExtremeFlood = true;
    private volatile int extremeFloodThreshold = 1200;

    private volatile boolean protectTabCompleteFlood = true;
    private volatile int maxTabCompletePerSecond = 20;

    private volatile boolean protectCustomPayloadFlood = true;
    private volatile int maxCustomPayloadPerSecond = 30;

    private volatile boolean protectWindowClickFlood = true;
    private volatile int maxWindowClickPerSecond = 60;

    private volatile boolean filterInvalidMovement = true;
    private volatile boolean filterCrashPackets = true;

    private volatile int connectionThrottlePerIpPerSecond = 25;
    private volatile int connectionBurstLimit = 40;

    private volatile boolean whitelistLoopback = true;
    private volatile boolean whitelistSiteLocal = false;
    private volatile boolean logBlockedPackets = false;

    private volatile int maxTrackedIps = 50_000;

    private volatile boolean earlyStageProtectionEnabled = true;
    private volatile int earlyStageMaxPacketsPerSecond = 40;

    private volatile boolean protectConcurrentConnectionFlood = false;
    private volatile int maxConcurrentConnectionsPerIp = 10;

    private final Map<UUID, GuardRegistration> activeChannels = new ConcurrentHashMap<>();
    private final Map<UUID, PendingInjection> pendingInjections = new ConcurrentHashMap<>();
    private final Map<UUID, SchedulerAdapter.TaskHandle> channelRetryTasks = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> channelLookupAttempts = new ConcurrentHashMap<>();
    private final Set<UUID> channelLookupWarnings = ConcurrentHashMap.newKeySet();
    private static final int MAX_CHANNEL_LOOKUP_RETRIES = 10;
    private static final int RELOAD_INJECT_BATCH_SIZE = 32;
    private final AtomicLong injectionGeneration = new AtomicLong();
    private final Set<Channel> quittingChannels = ConcurrentHashMap.newKeySet();
    private static final MethodHandle RAW_ADDRESS_GETTER = resolveRawAddressGetter();

    private volatile boolean protectConnectionThrottle = true;
    private volatile boolean proxyForwardingDetected = false;
    private final AtomicBoolean proxySlotWarningLogged = new AtomicBoolean();
    private volatile Set<String> whitelistedIps = Set.of();
    private volatile Set<String> trustedProxies = Set.of();

    private static final long IP_BUCKET_TTL_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final long IP_RECENT_ACTIVITY_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final int MAX_EVICT_PROBES = 16;
    private static final int TARGET_EVICTIONS = 4;
    private static final int MAX_FORCE_CLEANUP_SCAN_BUDGET = 1024;
    private static final int MAX_QUEUE_DRAIN_PER_PASS = 512;
    private static final long IP_BUCKET_CLEANUP_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(30);

    private final Map<String, IpConnectionBucket> ipBuckets = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<String> ipEvictionQueue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger trackedIpBucketCount = new AtomicInteger();
    private final AtomicLong ipBucketResetGeneration = new AtomicLong();
    private final AtomicBoolean ipBucketCleanupRunning = new AtomicBoolean();
    private final AtomicBoolean forceCleanupRunning = new AtomicBoolean();
    private volatile Iterator<Map.Entry<String, IpConnectionBucket>> ipBucketCleanupCursor;
    private volatile Iterator<Map.Entry<String, IpConnectionBucket>> forceCleanupCursor;

    private final Map<Channel, ChannelFutureListener> connectionSlotListeners = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> concurrentConnectionsPerIp = new ConcurrentHashMap<>();
    private final AtomicLong connectionSlotGeneration = new AtomicLong();
    private final AtomicInteger unprotectedChannelsCounter = new AtomicInteger();
    private final Set<Channel> unprotectedChannels = ConcurrentHashMap.newKeySet();

    private final AtomicLong lastBucketCleanupTime = new AtomicLong(System.nanoTime());
    private final AtomicLong lastWarningNanos = new AtomicLong(Long.MIN_VALUE);

    private final LongAdder totalPacketsInspected = new LongAdder();
    private final LongAdder totalFloodPacketsBlocked = new LongAdder();
    private final LongAdder totalExploitsBlocked = new LongAdder();
    private final LongAdder totalBotBurstsBlocked = new LongAdder();
    private final LongAdder totalConnectionFloodsBlocked = new LongAdder();

    public NettyProtectionModule(NoLag plugin) {
        this.plugin = plugin;
        this.serverAdapter = NettyAdapterFactory.create(plugin, plugin.getLogger(), plugin.getVersionChecker());
        this.injector = new NettyChannelInjector(plugin.getLogger(), serverAdapter);
        this.earlyStageInjector = new NettyEarlyStageInjector(plugin, this, serverAdapter);
        reload();
    }

    public void reload() {
        long generation = injectionGeneration.incrementAndGet();
        pendingInjections.clear();
        cancelAllChannelRetries();
        FileConfiguration cfg = plugin.getConfig();

        this.enabled = cfg.getBoolean("features.netty-protection.enabled", true);
        this.maxPacketRatePerSecond = clampInt(
                cfg.getInt("features.netty-protection.max-packet-rate-per-second", 500), 50, 100_000);
        this.packetRateBurst = clampInt(
                cfg.getInt("features.netty-protection.packet-rate-burst", 700), maxPacketRatePerSecond, 200_000);
        this.disconnectOnExtremeFlood = cfg.getBoolean("features.netty-protection.disconnect-on-extreme-flood", true);
        int minimumExtreme = (int) Math.min(Integer.MAX_VALUE, (long) packetRateBurst + 100L);
        this.extremeFloodThreshold = clampInt(
                cfg.getInt("features.netty-protection.extreme-flood-threshold", 1200), minimumExtreme, 500_000);

        this.protectTabCompleteFlood = cfg.getBoolean("features.netty-protection.protect-tab-complete-flood", true);
        this.maxTabCompletePerSecond = clampInt(
                cfg.getInt("features.netty-protection.max-tab-complete-per-second", 20), 5, 10_000);

        this.protectCustomPayloadFlood = cfg.getBoolean("features.netty-protection.protect-custom-payload-flood", true);
        this.maxCustomPayloadPerSecond = clampInt(
                cfg.getInt("features.netty-protection.max-custom-payload-per-second", 30), 5, 10_000);

        this.protectWindowClickFlood = cfg.getBoolean("features.netty-protection.protect-window-click-flood", true);
        this.maxWindowClickPerSecond = clampInt(
                cfg.getInt("features.netty-protection.max-window-click-per-second", 60), 10, 10_000);

        this.filterInvalidMovement = cfg.getBoolean("features.netty-protection.filter-invalid-movement", true);
        this.filterCrashPackets = cfg.getBoolean("features.netty-protection.filter-crash-packets", true);

        this.protectConnectionThrottle = cfg.getBoolean("features.netty-protection.protect-connection-throttle", true);
        this.connectionThrottlePerIpPerSecond = clampInt(
                cfg.getInt("features.netty-protection.connection-throttle-per-ip-per-second", 25), 5, 10_000);
        this.connectionBurstLimit = clampInt(
                cfg.getInt("features.netty-protection.connection-burst-limit", 40),
                connectionThrottlePerIpPerSecond, 10_000);
        this.whitelistLoopback = cfg.getBoolean("features.netty-protection.whitelist-local-ips", true);
        this.whitelistSiteLocal = cfg.getBoolean("features.netty-protection.whitelist-site-local-ips", false);
        this.logBlockedPackets = cfg.getBoolean("features.netty-protection.log-blocked-packets", false);
        this.maxTrackedIps = clampInt(
                cfg.getInt("features.netty-protection.max-tracked-ips", 50_000), 1_000, 250_000);

        this.earlyStageProtectionEnabled = cfg.getBoolean("features.netty-protection.early-stage-protection-enabled", true);
        this.earlyStageMaxPacketsPerSecond = clampInt(
                cfg.getInt("features.netty-protection.early-stage-max-packets-per-second", 40), 10, 10_000);

        this.protectConcurrentConnectionFlood = cfg.getBoolean("features.netty-protection.protect-concurrent-connection-flood", false);
        this.maxConcurrentConnectionsPerIp = clampInt(
                cfg.getInt("features.netty-protection.max-concurrent-connections-per-ip", 10), 1, 256);
        this.proxyForwardingDetected = detectProxyForwarding();
        if (enabled && protectConcurrentConnectionFlood && proxyForwardingDetected
                && proxySlotWarningLogged.compareAndSet(false, true)) {
            plugin.getLogger().warning("[NettyProtection] Proxy IP forwarding detected; raw pre-handshake concurrent-connection limiting is skipped for proxied sockets.");
        }
        if (enabled && (earlyStageProtectionEnabled || protectConcurrentConnectionFlood)) {
            earlyStageInjector.enable();
        } else {
            earlyStageInjector.disable();
        }
        if (!enabled || !protectConcurrentConnectionFlood) {
            clearConnectionSlotTracking();
        }

        Set<String> nextWhitelistedIps = new HashSet<>();
        if (whitelistLoopback) {
            nextWhitelistedIps.add("127.0.0.1");
            nextWhitelistedIps.add("0:0:0:0:0:0:0:1");
            nextWhitelistedIps.add("::1");
        }
        for (String ip : cfg.getStringList("features.netty-protection.whitelisted-ips")) {
            if (ip == null || ip.isBlank()) {
                continue;
            }
            String trimmed = ip.trim();
            if (!InetAddresses.isInetAddress(trimmed)) {
                plugin.getLogger().warning("[NettyProtection] Ignoring non-IP whitelist entry '" + trimmed
                        + "'; whitelisted-ips accepts IPv4/IPv6 literals only.");
                continue;
            }
            nextWhitelistedIps.add(InetAddresses.forString(trimmed).getHostAddress());
        }
        this.whitelistedIps = Set.copyOf(nextWhitelistedIps);

        Set<String> nextTrustedProxies = new HashSet<>();
        for (String ip : cfg.getStringList("features.netty-protection.trusted-proxies")) {
            if (ip == null || ip.isBlank()) {
                continue;
            }
            String trimmed = ip.trim();
            if (!InetAddresses.isInetAddress(trimmed)) {
                plugin.getLogger().warning("[NettyProtection] Ignoring non-IP trusted-proxies entry '" + trimmed
                        + "'; trusted-proxies accepts IPv4/IPv6 literals only.");
                continue;
            }
            nextTrustedProxies.add(InetAddresses.forString(trimmed).getHostAddress());
        }
        this.trustedProxies = Set.copyOf(nextTrustedProxies);

        if (!enabled) {
            unprotectedChannels.clear();
            resetIpTrackingState();
            for (GuardRegistration registration : activeChannels.values()) {
                injector.uninjectChannel(registration.channel(), registration.handler());
            }
            activeChannels.clear();
        } else {
            if (trackedIpBucketCount.get() >= maxTrackedIps) {
                evictBoundedIpBuckets(System.nanoTime());
            }
            if (injector.isInitialized()) {
                SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
                Runnable scheduleBatch = () -> {
                    if (!enabled || generation != injectionGeneration.get()) {
                        return;
                    }
                    java.util.List<Player> players = new java.util.ArrayList<>(Bukkit.getOnlinePlayers());
                    if (!players.isEmpty()) {
                        reinjectOnlinePlayersBatched(players, 0, generation, scheduler);
                    }
                };
                if (scheduler != null) {
                    scheduler.runGlobal(scheduleBatch);
                } else {
                    scheduleBatch.run();
                }
            }
        }
    }

    private void reinjectOnlinePlayersBatched(java.util.List<Player> players, int startIndex,
                                               long generation, SchedulerAdapter scheduler) {
        if (!enabled || !plugin.isEnabled() || generation != injectionGeneration.get()) {
            return;
        }
        boolean folia = scheduler != null && scheduler.isFolia();
        int endIndex = Math.min(players.size(), startIndex + RELOAD_INJECT_BATCH_SIZE);
        for (int i = startIndex; i < endIndex; i++) {
            Player player = players.get(i);
            if (player == null || !player.isOnline()) {
                continue;
            }
            if (folia) {
                scheduler.runEntity(player, () -> {
                    if (enabled && generation == injectionGeneration.get()) {
                        injectIfAllowed(player);
                    }
                });
            } else {
                injectIfAllowed(player);
            }
        }
        if (endIndex < players.size() && scheduler != null && plugin.isEnabled()
                && enabled && generation == injectionGeneration.get()) {
            scheduler.runGlobalLater(
                    () -> reinjectOnlinePlayersBatched(players, endIndex, generation, scheduler),
                    1L);
        }
    }

    public void stop() {
        enabled = false;
        injectionGeneration.incrementAndGet();
        pendingInjections.clear();
        cancelAllChannelRetries();
        earlyStageInjector.shutdown();
        clearConnectionSlotTracking();
        unprotectedChannels.clear();
        for (GuardRegistration registration : activeChannels.values()) {
            injector.uninjectChannel(registration.channel(), registration.handler());
        }
        activeChannels.clear();
        resetIpTrackingState();
        quittingChannels.clear();
    }

    private void resetIpTrackingState() {
        ipBucketResetGeneration.incrementAndGet();
        ipBuckets.clear();
        ipEvictionQueue.clear();
        trackedIpBucketCount.set(0);
        ipBucketCleanupCursor = null;
        forceCleanupCursor = null;
    }

    private void clearConnectionSlotTracking() {
        connectionSlotGeneration.incrementAndGet();
        connectionSlotListeners.forEach((channel, listener) -> channel.closeFuture().removeListener(listener));
        connectionSlotListeners.clear();
        concurrentConnectionsPerIp.clear();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        if (!enabled) return;

        InetAddress address = event.getAddress();
        InetAddress rawAddress = readRawAddress(event);
        if (shouldSkipPreLoginThrottle(
                protectConnectionThrottle,
                address,
                rawAddress,
                whitelistedIps,
                trustedProxies,
                whitelistLoopback,
                whitelistSiteLocal)) {
            return;
        }

        String hostAddress = address.getHostAddress();
        long now = System.nanoTime();
        cleanupIpBucketsIfDue(now);
        if (!ipBuckets.containsKey(hostAddress) && trackedIpBucketCount.get() >= maxTrackedIps) {
            evictBoundedIpBuckets(now);
        }

        final boolean[] capacityExceeded = {false};
        final boolean[] accepted = {false};
        final long resetGen = ipBucketResetGeneration.get();

        ipBuckets.compute(hostAddress, (ip, bucket) -> {
            if (!enabled || resetGen != ipBucketResetGeneration.get()) {
                accepted[0] = true;
                return bucket;
            }
            if (bucket == null || bucket.resetGeneration() != resetGen) {
                if (bucket == null && !reserveIpBucketSlot()) {
                    capacityExceeded[0] = true;
                    return null;
                }
                bucket = new IpConnectionBucket(connectionBurstLimit, now, resetGen);
                enqueueIpEviction(ip);
            }
            accepted[0] = bucket.tryConsume(connectionThrottlePerIpPerSecond, connectionBurstLimit, now);
            return bucket;
        });

        if (!accepted[0]) {
            totalBotBurstsBlocked.increment();
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, capacityExceeded[0]
                    ? KICK_CAPACITY_COMPONENT
                    : KICK_THROTTLE_COMPONENT);
            if (isWarningLogDue(now)) {
                logWarning(capacityExceeded[0] ? "IP tracking table at capacity; rejecting new IP: " + hostAddress
                        : "Throttled connection flood attempt from IP: " + hostAddress);
            }
        }
    }

    static boolean shouldSkipPreLoginThrottle(
            boolean protectThrottle,
            InetAddress address,
            InetAddress rawAddress,
            Set<String> whitelistedIps,
            Set<String> trustedProxies,
            boolean whitelistLoopback,
            boolean whitelistSiteLocal
    ) {
        if (!protectThrottle || address == null) {
            return true;
        }
        if (isAddressInPolicy(address, whitelistedIps, whitelistLoopback, whitelistSiteLocal)) {
            return true;
        }
        if (rawAddress != null
                && isTrustedProxyAddress(rawAddress, trustedProxies, whitelistLoopback, whitelistSiteLocal)
                && address.equals(rawAddress)) {
            return true;
        }
        return false;
    }

    private static boolean isAddressInPolicy(
            InetAddress address,
            Set<String> literalSet,
            boolean allowLoopback,
            boolean allowSiteLocal
    ) {
        if (address == null) {
            return false;
        }
        if (allowLoopback && address.isLoopbackAddress()) {
            return true;
        }
        if (allowSiteLocal && address.isSiteLocalAddress()) {
            return true;
        }
        return literalSet != null && literalSet.contains(address.getHostAddress());
    }

    private static boolean isTrustedProxyAddress(
            InetAddress address,
            Set<String> trustedProxySet,
            boolean allowLoopback,
            boolean allowSiteLocal
    ) {
        if (address == null) {
            return false;
        }
        if (trustedProxySet != null && trustedProxySet.contains(address.getHostAddress())) {
            return true;
        }
        if (allowLoopback && address.isLoopbackAddress()) {
            return true;
        }
        return allowSiteLocal && address.isSiteLocalAddress();
    }

    private static InetAddress readRawAddress(AsyncPlayerPreLoginEvent event) {
        if (RAW_ADDRESS_GETTER == null || event == null) {
            return null;
        }
        try {
            return (InetAddress) RAW_ADDRESS_GETTER.invokeExact(event);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static MethodHandle resolveRawAddressGetter() {
        try {
            Method method = AsyncPlayerPreLoginEvent.class.getMethod("getRawAddress");
            if (InetAddress.class.isAssignableFrom(method.getReturnType())) {
                return MethodHandles.publicLookup().unreflect(method);
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
        return null;
    }

    private static boolean detectProxyForwarding() {
        try {
            Class<?> spigotConfig = Class.forName("org.spigotmc.SpigotConfig");
            Field bungeeField = spigotConfig.getField("bungee");
            if (bungeeField.getBoolean(null)) {
                return true;
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
        }
        try {
            Class<?> globalConfigClass = Class.forName("io.papermc.paper.configuration.GlobalConfiguration");
            Method getMethod = globalConfigClass.getMethod("get");
            Object globalConfig = getMethod.invoke(null);
            if (globalConfig != null) {
                Field proxiesField = globalConfig.getClass().getField("proxies");
                Object proxies = proxiesField.get(globalConfig);
                if (proxies != null) {
                    try {
                        Field velocityField = proxies.getClass().getField("velocity");
                        Object velocity = velocityField.get(proxies);
                        if (velocity != null) {
                            Field enabledField = velocity.getClass().getField("enabled");
                            if (enabledField.getBoolean(velocity)) {
                                return true;
                            }
                        }
                    } catch (ReflectiveOperationException | RuntimeException ignored) {
                    }
                }
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
        }
        return false;
    }

    private boolean isWhitelisted(InetAddress address) {
        return isAddressInPolicy(address, whitelistedIps, whitelistLoopback, whitelistSiteLocal);
    }

    boolean tryAcquireConnectionSlot(Channel channel) {
        if (!enabled || !protectConcurrentConnectionFlood || proxyForwardingDetected || channel == null) {
            return true;
        }
        SocketAddress remote = channel.remoteAddress();
        if (!(remote instanceof InetSocketAddress inetRemote)) {
            return true;
        }
        InetAddress address = inetRemote.getAddress();
        if (address == null || isWhitelisted(address)
                || isTrustedProxyAddress(address, trustedProxies, whitelistLoopback, whitelistSiteLocal)) {
            return true;
        }

        String host = address.getHostAddress();

        long slotGen = connectionSlotGeneration.get();
        final boolean[] acquired = {false};
        concurrentConnectionsPerIp.compute(host, (key, counter) -> {
            if (!enabled || !protectConcurrentConnectionFlood || slotGen != connectionSlotGeneration.get()) {
                return counter;
            }
            if (counter == null) counter = new AtomicInteger();
            if (counter.get() >= maxConcurrentConnectionsPerIp) return counter;
            counter.incrementAndGet();
            acquired[0] = true;
            return counter;
        });
        if (!enabled || !protectConcurrentConnectionFlood || slotGen != connectionSlotGeneration.get()) {
            if (acquired[0]) {
                releaseConnectionSlot(host);
            }
            return true;
        }
        if (!acquired[0]) {
            totalConnectionFloodsBlocked.increment();
            long now = System.nanoTime();
            if (isWarningLogDue(now)) {
                logWarning("Rejected connection from " + host + ": concurrent-connection limit ("
                        + maxConcurrentConnectionsPerIp + ") reached.");
            }
            return false;
        }
        AtomicBoolean released = new AtomicBoolean();
        Runnable releaseOnce = () -> {
            if (released.compareAndSet(false, true) && slotGen == connectionSlotGeneration.get()) {
                releaseConnectionSlot(host);
            }
        };
        final ChannelFutureListener[] holder = new ChannelFutureListener[1];
        ChannelFutureListener listener = f -> {
            ChannelFutureListener current = holder[0];
            if (current != null) {
                connectionSlotListeners.remove(channel, current);
            } else {
                connectionSlotListeners.remove(channel);
            }
            releaseOnce.run();
        };
        holder[0] = listener;
        connectionSlotListeners.put(channel, listener);
        channel.closeFuture().addListener(listener);
        if ((!enabled || !protectConcurrentConnectionFlood || slotGen != connectionSlotGeneration.get())
                && connectionSlotListeners.remove(channel, listener)) {
            channel.closeFuture().removeListener(listener);
            releaseOnce.run();
        }
        return true;
    }

    private void releaseConnectionSlot(String host) {
        concurrentConnectionsPerIp.computeIfPresent(host, (key, counter) ->
                counter.decrementAndGet() <= 0 ? null : counter);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerJoin(PlayerJoinEvent event) {
        if (!enabled) return;

        Player player = event.getPlayer();
        if (player.hasPermission("nolag.netty.bypass")) {
            removeBypassedPlayerGuard(player);
            return;
        }

        injectPlayer(player);
    }

    private void injectIfAllowed(Player player) {
        if (!enabled || !player.isOnline()) return;
        if (!player.hasPermission("nolag.netty.bypass")) {
            injectPlayer(player);
            return;
        }
        removeBypassedPlayerGuard(player);
    }

    private void removeBypassedPlayerGuard(Player player) {
        UUID uuid = player.getUniqueId();
        cancelChannelRetry(uuid);
        channelLookupWarnings.remove(uuid);
        PendingInjection pending = pendingInjections.remove(uuid);
        if (pending != null) {
            injector.uninjectChannel(pending.channel(), pending.handler());
        }
        Channel bypassed = injector.getChannel(player);
        if (bypassed != null) {
            unprotectedChannels.remove(bypassed);
            earlyStageInjector.removeChildGuard(bypassed);
        }
        GuardRegistration registration = activeChannels.remove(uuid);
        if (registration != null) {
            unprotectedChannels.remove(registration.channel());
            injector.uninjectChannel(registration.channel(), registration.handler());
        }
    }

    private void injectPlayer(Player player) {
        if (!enabled || !plugin.isEnabled() || !player.isOnline() || !injector.isInitialized()) return;

        UUID uuid = player.getUniqueId();
        String name = player.getName();
        Channel channel = injector.getChannel(player);
        if (channel == null) {
            if (channelLookupWarnings.add(uuid)) {
                plugin.getLogger().warning("[NettyProtection] Could not locate channel for " + name
                        + "; retrying channel discovery while the player remains online.");
            }
            scheduleChannelRetry(player);
            return;
        }
        cancelPendingRetryTask(uuid);
        channelLookupWarnings.remove(uuid);
        GuardRegistration current = activeChannels.get(uuid);
        if (current != null && current.channel() == channel
                && current.handler().isInstalled()) {
            channelLookupAttempts.remove(uuid);
            return;
        }
        PendingInjection previousPending = pendingInjections.get(uuid);
        if (previousPending != null && previousPending.channel() == channel) return;
        NettyPacketGuardHandler handler = new NettyPacketGuardHandler(this, uuid, name);
        PendingInjection pending = new PendingInjection(channel, handler);
        long generation = injectionGeneration.get();
        pendingInjections.put(uuid, pending);

        Future<Boolean> injectFuture = injector.inject(channel, handler);
        injectFuture.addListener(f -> {
            boolean success = injectFuture.isSuccess() && Boolean.TRUE.equals(injectFuture.getNow());
            if (!pendingInjections.remove(uuid, pending) || generation != injectionGeneration.get()) {
                injector.uninjectChannel(channel, handler);
                return;
            }
            if (success) {
                channelLookupAttempts.remove(uuid);
                if (enabled && channel.isOpen() && !quittingChannels.contains(channel)) {
                    GuardRegistration registration = new GuardRegistration(channel, handler);
                    GuardRegistration old = activeChannels.put(uuid, registration);

                    if (generation != injectionGeneration.get() || !enabled
                            || quittingChannels.contains(channel)) {
                        activeChannels.remove(uuid, registration);
                        injector.uninjectChannel(channel, handler);
                        if (old != null && old.channel() != channel) {
                            injector.uninjectChannel(old.channel(), old.handler());
                        }
                        return;
                    }
                    if (old != null && old.channel() != channel) {
                        injector.uninjectChannel(old.channel(), old.handler());
                    }
                    unprotectedChannels.remove(channel);
                    earlyStageInjector.markPlayStage(channel);
                    earlyStageInjector.removeChildGuard(channel);
                } else {
                    injector.uninjectChannel(channel, handler);
                }
            } else {
                if (!enabled || !channel.isOpen() || quittingChannels.contains(channel)
                        || isGuarded(uuid, channel)) {
                    channelLookupAttempts.remove(uuid);
                    return;
                }

                if (scheduleChannelRetry(player, false)) {
                    return;
                }

                unprotectedChannelsCounter.incrementAndGet();
                boolean earlyListenerActive = earlyStageProtectionEnabled
                        && earlyStageInjector.hasActiveListener();
                boolean hasEarlyGuard = earlyStageProtectionEnabled
                        && earlyStageInjector.hasChildGuard(channel);
                if (earlyListenerActive && !hasEarlyGuard) {
                    closeUnprotectedChannel(player, channel);
                    plugin.getLogger().warning("[NettyProtection] Full packet guard failed for " + name
                            + " without active early-stage guard; connection closed (fail-closed)."
                            + " Failures: " + unprotectedChannelsCounter.get()
                            + ", unprotected online channels: " + unprotectedChannels.size());
                } else {
                    if (hasEarlyGuard) {
                        earlyStageInjector.markPlayStage(channel);
                    }
                    unprotectedChannels.add(channel);
                    Set<Channel> unprotected = unprotectedChannels;
                    channel.closeFuture().addListener(closed -> unprotected.remove(channel));
                    plugin.getLogger().warning("[NettyProtection] Full packet guard failed for " + name
                            + (hasEarlyGuard
                            ? "; only the pre-login limiter remains, PLAY packets are UNPROTECTED."
                            : "; channel has NO packet guard (UNPROTECTED).")
                            + " Failures: " + unprotectedChannelsCounter.get()
                            + ", unprotected online channels: " + unprotectedChannels.size());
                }
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        cancelChannelRetry(uuid);
        channelLookupWarnings.remove(uuid);
        PendingInjection pending = pendingInjections.remove(uuid);
        GuardRegistration registration = activeChannels.remove(uuid);
        Channel channel = injector.getChannel(player);
        if (channel != null) {
            unprotectedChannels.remove(channel);
            quittingChannels.add(channel);
            Set<Channel> quitting = quittingChannels;
            channel.closeFuture().addListener(f -> quitting.remove(channel));
            if (registration != null && registration.channel() == channel) {
                injector.uninjectChannel(channel, registration.handler());
            } else if (pending != null && pending.channel() == channel) {
                injector.uninjectChannel(channel, pending.handler());
            }
        }
        if (registration != null && registration.channel() != channel) {
            unprotectedChannels.remove(registration.channel());
            injector.uninjectChannel(registration.channel(), registration.handler());
        }
        if (pending != null && pending.channel() != channel) {
            injector.uninjectChannel(pending.channel(), pending.handler());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerKick(PlayerKickEvent event) {
        if (!event.isCancelled()) {
            return;
        }
        GuardRegistration registration = activeChannels.get(event.getPlayer().getUniqueId());
        if (registration != null) {
            registration.handler().clearKickScheduled();
        }
    }

    private void scheduleChannelRetry(Player player) {
        scheduleChannelRetry(player, true);
    }

    private boolean scheduleChannelRetry(Player player, boolean logExhausted) {
        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        if (!enabled || !plugin.isEnabled() || scheduler == null || !player.isOnline()) return false;
        UUID uuid = player.getUniqueId();
        long expectedGeneration = injectionGeneration.get();

        synchronized (channelRetryTasks) {
            if (!enabled || expectedGeneration != injectionGeneration.get()) return false;
            SchedulerAdapter.TaskHandle existing = channelRetryTasks.get(uuid);
            if (existing != null) {
                if (!existing.isCancelled()) return true;
                channelRetryTasks.remove(uuid, existing);
            }

            int attempt = channelLookupAttempts.merge(uuid, 1, Integer::sum);
            if (attempt > MAX_CHANNEL_LOOKUP_RETRIES) {
                channelLookupAttempts.remove(uuid);
                if (logExhausted) {
                    unprotectedChannelsCounter.incrementAndGet();
                    plugin.getLogger().warning("[NettyProtection] Channel discovery exhausted "
                            + MAX_CHANNEL_LOOKUP_RETRIES + " retries for " + player.getName()
                            + "; this connection remains unprotected until the next join or reload.");
                }
                return false;
            }

            AtomicReference<SchedulerAdapter.TaskHandle> ownTask = new AtomicReference<>();
            SchedulerAdapter.TaskHandle task = scheduler.runEntityLater(player, () -> {
                SchedulerAdapter.TaskHandle self = ownTask.get();
                if (self != null) {
                    synchronized (channelRetryTasks) {
                        channelRetryTasks.remove(uuid, self);
                    }
                }
                if (expectedGeneration != injectionGeneration.get()) return;
                if (!enabled || !player.isOnline() || player.hasPermission("nolag.netty.bypass")) {
                    channelLookupAttempts.remove(uuid);
                    channelLookupWarnings.remove(uuid);
                    return;
                }
                injectPlayer(player);
            }, Math.min(20L * attempt, 100L));

            ownTask.set(task);
            if (task == null || task.isCancelled()) {
                channelLookupAttempts.remove(uuid);
                if (logExhausted) {
                    unprotectedChannelsCounter.incrementAndGet();
                    plugin.getLogger().warning("[NettyProtection] Could not schedule channel-discovery retry for "
                            + player.getName() + "; check the server scheduler state.");
                }
                return false;
            }
            channelRetryTasks.put(uuid, task);
            return true;
        }
    }

    private void cancelPendingRetryTask(UUID uuid) {
        synchronized (channelRetryTasks) {
            SchedulerAdapter.TaskHandle task = channelRetryTasks.remove(uuid);
            if (task != null) task.cancel();
        }
    }

    private void cancelChannelRetry(UUID uuid) {
        synchronized (channelRetryTasks) {
            SchedulerAdapter.TaskHandle task = channelRetryTasks.remove(uuid);
            if (task != null) task.cancel();
            channelLookupAttempts.remove(uuid);
        }
    }

    private void cancelAllChannelRetries() {
        synchronized (channelRetryTasks) {
            channelRetryTasks.values().forEach(SchedulerAdapter.TaskHandle::cancel);
            channelRetryTasks.clear();
            channelLookupAttempts.clear();
        }
        channelLookupWarnings.clear();
    }

    private void closeUnprotectedChannel(Player player, Channel channel) {
        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        if (scheduler != null && plugin.isEnabled() && player.isOnline()) {
            scheduler.runEntity(player, () -> {
                if (player.isOnline()) {
                    player.kick(AdventureText.deserialize("&c[NoLag] Connection security initialization failed."));
                } else if (channel.isOpen()) {
                    channel.close();
                }
            }, () -> {
                if (channel.isOpen()) {
                    channel.close();
                }
            });
            try {
                channel.eventLoop().schedule(() -> {
                    if (channel.isOpen()) {
                        channel.close();
                    }
                }, 2L, TimeUnit.SECONDS);
            } catch (RuntimeException ignored) {
            }
            return;
        }
        channel.close();
    }

    private boolean isGuarded(UUID uuid, Channel channel) {
        GuardRegistration registration = activeChannels.get(uuid);
        return registration != null && registration.channel() == channel
                && registration.handler().isInstalled();
    }

    public void unregisterChannel(UUID uuid, Channel channel, NettyPacketGuardHandler handler) {
        if (uuid == null || channel == null) return;
        activeChannels.remove(uuid, new GuardRegistration(channel, handler));
    }

    private record GuardRegistration(Channel channel, NettyPacketGuardHandler handler) { }
    private record PendingInjection(Channel channel, NettyPacketGuardHandler handler) { }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private void enqueueIpEviction(String ip) {
        ipEvictionQueue.offer(ip);
    }

    private boolean reserveIpBucketSlot() {
        while (true) {
            int current = trackedIpBucketCount.get();
            if (current >= maxTrackedIps) return false;
            if (trackedIpBucketCount.compareAndSet(current, current + 1)) return true;
        }
    }

    private void cleanupIpBucketsIfDue(long now) {
        Iterator<Map.Entry<String, IpConnectionBucket>> existingCursor = ipBucketCleanupCursor;
        if (existingCursor == null
                && now - lastBucketCleanupTime.get() < IP_BUCKET_CLEANUP_INTERVAL_NANOS) {
            return;
        }
        if (!ipBucketCleanupRunning.compareAndSet(false, true)) {
            return;
        }
        long resetGen = ipBucketResetGeneration.get();
        try {
            Iterator<Map.Entry<String, IpConnectionBucket>> cursor = ipBucketCleanupCursor;
            if (cursor == null) {
                long last = lastBucketCleanupTime.get();
                if (now - last < IP_BUCKET_CLEANUP_INTERVAL_NANOS
                        || !lastBucketCleanupTime.compareAndSet(last, now)) {
                    return;
                }
                cursor = ipBuckets.entrySet().iterator();
                if (resetGen == ipBucketResetGeneration.get()) {
                    ipBucketCleanupCursor = cursor;
                } else {
                    ipBucketCleanupCursor = null;
                    return;
                }
            }

            int inspected = 0;
            while (inspected++ < 128 && cursor.hasNext() && resetGen == ipBucketResetGeneration.get()) {
                Map.Entry<String, IpConnectionBucket> entry = cursor.next();
                IpConnectionBucket bucket = entry.getValue();
                if (bucket == null || !bucket.isLikelyExpired(now, IP_BUCKET_TTL_NANOS)) {
                    continue;
                }
                ipBuckets.computeIfPresent(entry.getKey(), (key, currentBucket) -> {
                    if (resetGen != ipBucketResetGeneration.get()) {
                        return currentBucket;
                    }
                    if (currentBucket.isExpired(now, IP_BUCKET_TTL_NANOS)) {
                        decrementTrackedIfGenerationMatches(trackedIpBucketCount, currentBucket, resetGen);
                        return null;
                    }
                    return currentBucket;
                });
            }

            if (resetGen != ipBucketResetGeneration.get()) {
                ipBucketCleanupCursor = null;
                return;
            }

            drainExpiredEvictionQueuePass(
                    ipBuckets,
                    ipEvictionQueue,
                    trackedIpBucketCount,
                    ipBucketResetGeneration,
                    resetGen,
                    now,
                    IP_BUCKET_TTL_NANOS,
                    MAX_QUEUE_DRAIN_PER_PASS
            );

            if (resetGen != ipBucketResetGeneration.get() || !cursor.hasNext()) {
                ipBucketCleanupCursor = null;
            }
        } finally {
            ipBucketCleanupRunning.set(false);
        }
    }

    static boolean drainExpiredEvictionQueuePass(
            Map<String, IpConnectionBucket> buckets,
            ConcurrentLinkedQueue<String> evictionQueue,
            AtomicInteger trackedCount,
            AtomicLong resetGeneration,
            long expectedResetGen,
            long now,
            long ttlNanos,
            int maxDrainPolls
    ) {
        String firstRequeued = null;
        int polls = 0;
        while (polls < maxDrainPolls && expectedResetGen == resetGeneration.get()) {
            String candidate = evictionQueue.poll();
            if (candidate == null) {
                return false;
            }
            polls++;
            IpConnectionBucket peek = buckets.get(candidate);
            if (peek != null && !peek.isLikelyExpired(now, ttlNanos)) {
                if (expectedResetGen == resetGeneration.get()) {
                    evictionQueue.offer(candidate);
                }
                if (firstRequeued == null) {
                    firstRequeued = candidate;
                } else if (firstRequeued.equals(candidate)) {
                    return false;
                }
                continue;
            }
            final boolean[] requeue = {false};
            buckets.computeIfPresent(candidate, (key, bucket) -> {
                if (expectedResetGen != resetGeneration.get()) {
                    return bucket;
                }
                if (bucket.isExpired(now, ttlNanos)) {
                    decrementTrackedIfGenerationMatches(trackedCount, bucket, expectedResetGen);
                    return null;
                }
                requeue[0] = true;
                return bucket;
            });
            if (requeue[0]) {
                if (expectedResetGen == resetGeneration.get()) {
                    evictionQueue.offer(candidate);
                }
                if (firstRequeued == null) {
                    firstRequeued = candidate;
                } else if (firstRequeued.equals(candidate)) {
                    return false;
                }
            }
        }
        return expectedResetGen == resetGeneration.get() && !evictionQueue.isEmpty();
    }

    private void evictBoundedIpBuckets(long now) {
        long resetGen = ipBucketResetGeneration.get();
        int tracked = trackedIpBucketCount.get();
        if (resetGen == ipBucketResetGeneration.get() && tracked >= maxTrackedIps) {
            int actualSize = ipBuckets.size();
            if (actualSize < maxTrackedIps && resetGen == ipBucketResetGeneration.get()) {
                trackedIpBucketCount.compareAndSet(tracked, actualSize);
            }
        }
        evictBoundedPass(
                ipBuckets,
                ipEvictionQueue,
                trackedIpBucketCount,
                ipBucketResetGeneration,
                resetGen,
                maxTrackedIps,
                now,
                IP_BUCKET_TTL_NANOS,
                IP_RECENT_ACTIVITY_NANOS,
                MAX_EVICT_PROBES,
                TARGET_EVICTIONS
        );
        if (resetGen == ipBucketResetGeneration.get()
                && trackedIpBucketCount.get() >= maxTrackedIps
                && forceCleanupRunning.compareAndSet(false, true)) {
            try {
                Iterator<Map.Entry<String, IpConnectionBucket>> nextCursor = forceCleanupExpiredPass(
                        ipBuckets,
                        forceCleanupCursor,
                        trackedIpBucketCount,
                        ipBucketResetGeneration,
                        resetGen,
                        maxTrackedIps,
                        now,
                        IP_BUCKET_TTL_NANOS
                );
                forceCleanupCursor = (resetGen == ipBucketResetGeneration.get()) ? nextCursor : null;
            } finally {
                forceCleanupRunning.set(false);
            }
        }
    }

    static boolean decrementTrackedIfGenerationMatches(
            AtomicInteger trackedCount,
            IpConnectionBucket bucket,
            long expectedResetGen
    ) {
        if (bucket == null || bucket.resetGeneration() != expectedResetGen) {
            return false;
        }
        trackedCount.updateAndGet(current -> Math.max(0, current - 1));
        return true;
    }

    static int evictBoundedPass(
            Map<String, IpConnectionBucket> buckets,
            ConcurrentLinkedQueue<String> evictionQueue,
            AtomicInteger trackedCount,
            AtomicLong resetGeneration,
            long expectedResetGen,
            int maxTracked,
            long now,
            long ttlNanos,
            long recentActivityNanos,
            int maxProbes,
            int targetEvictions
    ) {
        if (expectedResetGen != resetGeneration.get()
                || trackedCount.get() < maxTracked || buckets.isEmpty()) {
            return 0;
        }
        int evicted = 0;
        int probes = 0;
        int maxStaleDrains = Math.max(maxProbes, Math.min(4096, Math.max(64, maxTracked * 2)));
        int staleDrains = 0;
        while (probes < maxProbes && evicted < targetEvictions
                && expectedResetGen == resetGeneration.get()
                && trackedCount.get() >= maxTracked) {
            String candidate = evictionQueue.poll();
            if (candidate == null) {
                break;
            }
            IpConnectionBucket peek = buckets.get(candidate);
            if (peek != null && !peek.isLikelyExpired(now, ttlNanos)
                    && peek.isLikelyRecentlyActive(now, recentActivityNanos)) {
                probes++;
                if (expectedResetGen == resetGeneration.get()) {
                    evictionQueue.offer(candidate);
                }
                continue;
            }
            final boolean[] removed = {false};
            final boolean[] requeue = {false};
            buckets.computeIfPresent(candidate, (key, bucket) -> {
                if (expectedResetGen != resetGeneration.get()) {
                    return bucket;
                }
                if (bucket.isExpired(now, ttlNanos) || !bucket.isRecentlyActive(now, recentActivityNanos)) {
                    decrementTrackedIfGenerationMatches(trackedCount, bucket, expectedResetGen);
                    removed[0] = true;
                    return null;
                }
                requeue[0] = true;
                return bucket;
            });
            if (removed[0]) {
                probes++;
                evicted++;
            } else if (requeue[0]) {
                probes++;
                if (expectedResetGen == resetGeneration.get()) {
                    evictionQueue.offer(candidate);
                }
            } else if (++staleDrains >= maxStaleDrains) {
                break;
            }
        }
        return evicted;
    }

    static Iterator<Map.Entry<String, IpConnectionBucket>> forceCleanupExpiredPass(
            Map<String, IpConnectionBucket> buckets,
            Iterator<Map.Entry<String, IpConnectionBucket>> cursor,
            AtomicInteger trackedCount,
            AtomicLong resetGeneration,
            long expectedResetGen,
            int maxTracked,
            long now,
            long ttlNanos
    ) {
        if (expectedResetGen != resetGeneration.get()
                || trackedCount.get() < maxTracked || buckets.isEmpty()) {
            return cursor;
        }
        int scanBudget = Math.max(1, Math.min(buckets.size(), MAX_FORCE_CLEANUP_SCAN_BUDGET));
        boolean wrapped = cursor == null;
        if (cursor == null || !cursor.hasNext()) {
            cursor = buckets.entrySet().iterator();
            wrapped = true;
        }
        int inspected = 0;
        final boolean[] freedSlot = {false};

        while (inspected < scanBudget && !freedSlot[0] && expectedResetGen == resetGeneration.get()) {
            if (!cursor.hasNext()) {
                if (wrapped) {
                    return null;
                }
                cursor = buckets.entrySet().iterator();
                wrapped = true;
                if (!cursor.hasNext()) {
                    return null;
                }
            }
            inspected++;
            Map.Entry<String, IpConnectionBucket> entry = cursor.next();
            IpConnectionBucket entryBucket = entry.getValue();
            if (entryBucket != null && !entryBucket.isLikelyExpired(now, ttlNanos)) {
                continue;
            }
            buckets.computeIfPresent(entry.getKey(), (key, bucket) -> {
                if (expectedResetGen != resetGeneration.get()) {
                    return bucket;
                }
                if (bucket.isExpired(now, ttlNanos)) {
                    decrementTrackedIfGenerationMatches(trackedCount, bucket, expectedResetGen);
                    freedSlot[0] = true;
                    return null;
                }
                return bucket;
            });
        }
        return cursor.hasNext() ? cursor : null;
    }

    public void incrementPacketsInspected() {
        totalPacketsInspected.increment();
    }

    public void addPacketsInspected(long count) {
        if (count > 0) {
            totalPacketsInspected.add(count);
        }
    }

    public void incrementFloodPacketsBlocked() {
        totalFloodPacketsBlocked.increment();
    }

    public void incrementExploitsBlocked() {
        totalExploitsBlocked.increment();
    }

    public void incrementBotBurstsBlocked() {
        totalBotBurstsBlocked.increment();
    }

    public void incrementConnectionFloodsBlocked() {
        totalConnectionFloodsBlocked.increment();
    }

    boolean isWarningLogDue(long nowNanos) {
        if (logBlockedPackets) {
            return true;
        }
        long last = lastWarningNanos.get();
        return last == Long.MIN_VALUE || (nowNanos - last) >= WARNING_LOG_INTERVAL_NANOS;
    }

    public void logWarning(String message) {
        long now = System.nanoTime();
        long last = lastWarningNanos.get();

        if (last == Long.MIN_VALUE || (now - last) >= WARNING_LOG_INTERVAL_NANOS) {
            if (lastWarningNanos.compareAndSet(last, now)) {
                plugin.getLogger().warning("[NoLag-Netty] " + message);
                return;
            }
        }
        if (logBlockedPackets) {
            plugin.getLogger().warning("[NoLag-Netty] " + message);
        }
    }

    public void resetStatistics() {
        totalPacketsInspected.reset();
        totalFloodPacketsBlocked.reset();
        totalExploitsBlocked.reset();
        totalBotBurstsBlocked.reset();
        totalConnectionFloodsBlocked.reset();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public int getMaxPacketRatePerSecond() {
        return maxPacketRatePerSecond;
    }

    public int getPacketRateBurst() {
        return packetRateBurst;
    }

    public boolean isDisconnectOnExtremeFlood() {
        return disconnectOnExtremeFlood;
    }

    public int getExtremeFloodThreshold() {
        return extremeFloodThreshold;
    }

    public boolean isProtectTabCompleteFlood() {
        return protectTabCompleteFlood;
    }

    public int getMaxTabCompletePerSecond() {
        return maxTabCompletePerSecond;
    }

    public boolean isProtectCustomPayloadFlood() {
        return protectCustomPayloadFlood;
    }

    public int getMaxCustomPayloadPerSecond() {
        return maxCustomPayloadPerSecond;
    }

    public boolean isProtectWindowClickFlood() {
        return protectWindowClickFlood;
    }

    public int getMaxWindowClickPerSecond() {
        return maxWindowClickPerSecond;
    }

    public boolean isFilterInvalidMovement() {
        return filterInvalidMovement;
    }

    public boolean isFilterCrashPackets() {
        return filterCrashPackets;
    }

    public boolean isEarlyStageProtectionEnabled() {
        return earlyStageProtectionEnabled;
    }

    public int getEarlyStageMaxPacketsPerSecond() {
        return earlyStageMaxPacketsPerSecond;
    }

    public boolean isProtectConcurrentConnectionFlood() {
        return protectConcurrentConnectionFlood;
    }

    public int getMaxConcurrentConnectionsPerIp() {
        return maxConcurrentConnectionsPerIp;
    }

    public long getTotalConnectionFloodsBlocked() {
        return totalConnectionFloodsBlocked.sum();
    }

    public int getTrackedConcurrentConnectionIpCount() {
        return concurrentConnectionsPerIp.size();
    }

    public int getActiveGuardedChannelCount() {
        return activeChannels.size();
    }

    public int getActiveUnprotectedChannelCount() {
        return unprotectedChannels.size();
    }

    public int getUnprotectedChannelsCount() {
        return unprotectedChannelsCounter.get();
    }

    public boolean isAdapterAvailable() {
        return serverAdapter.isAvailable();
    }

    public boolean isEarlyStageListenerAttached() {
        return earlyStageInjector.hasActiveListener();
    }

    public int getOnlineUnprotectedPlayerCount() {
        if (!enabled) {
            return 0;
        }
        int unprotected = 0;
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player.hasPermission("nolag.netty.bypass")) {
                continue;
            }
            GuardRegistration registration = activeChannels.get(player.getUniqueId());
            if (registration == null
                    || !registration.channel().isOpen()
                    || !registration.handler().isInstalled()) {
                unprotected++;
            }
        }
        return unprotected;
    }

    public long getTotalPacketsInspected() {
        return totalPacketsInspected.sum();
    }

    public long getTotalFloodPacketsBlocked() {
        return totalFloodPacketsBlocked.sum();
    }

    public long getTotalExploitsBlocked() {
        return totalExploitsBlocked.sum();
    }

    public long getTotalBotBurstsBlocked() {
        return totalBotBurstsBlocked.sum();
    }

    public Logger getLogger() {
        return plugin.getLogger();
    }

    public NoLag getPlugin() {
        return plugin;
    }

    public NettyChannelInjector getInjector() {
        return injector;
    }

    static final class IpConnectionBucket {
        private final long resetGeneration;
        private double tokens;
        private volatile long lastUpdate;

        IpConnectionBucket(int burstCapacity, long now) {
            this(burstCapacity, now, 0L);
        }

        IpConnectionBucket(int burstCapacity, long now, long resetGeneration) {
            this.resetGeneration = resetGeneration;
            this.tokens = burstCapacity;
            this.lastUpdate = now;
        }

        long resetGeneration() {
            return resetGeneration;
        }

        synchronized boolean tryConsume(int ratePerSecond, int burstCapacity, long now) {
            long deltaNanos = Math.max(0L, now - lastUpdate);
            lastUpdate = now;

            double refill = (deltaNanos / 1_000_000_000.0D) * ratePerSecond;
            tokens = Math.min(burstCapacity, tokens + refill);

            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }

        boolean isLikelyExpired(long now, long ttlNanos) {
            return (now - lastUpdate) > ttlNanos;
        }

        boolean isLikelyRecentlyActive(long now, long windowNanos) {
            long elapsed = now - lastUpdate;
            return elapsed >= 0L && elapsed <= windowNanos;
        }

        synchronized boolean isExpired(long now, long ttlNanos) {
            return (now - lastUpdate) > ttlNanos;
        }

        synchronized boolean isRecentlyActive(long now, long windowNanos) {
            long elapsed = now - lastUpdate;
            return elapsed >= 0L && elapsed <= windowNanos;
        }
    }
}
