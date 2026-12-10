package me.nolag.modules.plugins;

import me.nolag.NoLag;
import me.nolag.platform.PlatformDetector;
import me.nolag.platform.SchedulerAdapter.TaskHandle;
import me.nolag.text.AdventureText;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredListener;
import org.bukkit.plugin.TimedRegisteredListener;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;

/**
 * Estimates per-plugin tick cost from Paper {@link TimedRegisteredListener} deltas and listener
 * counts.
 *
 * <p>The estimates are diagnostic hints, not causal proof. When the server has no timed listeners
 * the MSPT estimates are unavailable; the module then reports {@code timingsAvailable == false} so
 * callers can label the numbers as "n/a" instead of showing a false {@code 0.00 ms / CLEAN}.</p>
 */
public final class PluginLagWatcherModule {

    private static final int MIN_SAMPLING_INTERVAL_TICKS = 20;
    private static final int MAX_SAMPLING_INTERVAL_TICKS = 1_200;
    private static final long HANDLER_LIST_CACHE_NANOS = 5_000_000_000L;
    private static final int LISTENER_GROWTH_ALERT = 25;
    private static final int LISTENER_COUNT_ALERT = 80;
    private static final int LISTENER_GROWTH_STREAK_ALERT = 3;

    private final NoLag plugin;
    private volatile boolean enabled = true;
    private volatile boolean active;
    private volatile boolean notifyOps = true;
    private volatile boolean notifyConsole = true;
    private volatile boolean requireTimings;
    private volatile double msptAlertThreshold = 8.0;
    private volatile long alertCooldownNanos = 60_000_000_000L;
    private volatile int samplingIntervalTicks = 60;
    private volatile String inspectCommand = "/nolag plugins";
    private volatile boolean timingsAvailable;
    private volatile boolean timingsUnavailableWarned;
    private final AtomicLong analysisCycles = new AtomicLong();
    private final AtomicBoolean samplingInProgress = new AtomicBoolean();
    private volatile long lastAnalysisTimestamp;
    private volatile long lastSampleNanos;
    private TaskHandle monitorTask;
    private final ConcurrentMap<String, PluginMetrics> metricsMap = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Long> lastAlertTimestamps = new ConcurrentHashMap<>();
    private final Set<String> warnedKeys = ConcurrentHashMap.newKeySet();

    /**
     * Listener bookkeeping. One lock replaces the previous per-call synchronized map, and the
     * identity maps remove the boxing and hashing cost of the {@code RegisteredListener} keys.
     */
    private final Object listenerIndexLock = new Object();
    private final IdentityHashMap<RegisteredListener, Long> lastTimedListenerNanos = new IdentityHashMap<>();
    private List<HandlerList> handlerListCache;
    private long handlerListCacheNanos;

    public PluginLagWatcherModule(NoLag plugin) {
        this.plugin = plugin;
        loadConfiguration();
    }

    public synchronized void reload() {
        boolean wasActive = active && monitorTask != null && !monitorTask.isCancelled();
        int previousInterval = samplingIntervalTicks;
        loadConfiguration();

        if (!enabled) {
            stop();
        } else if (!wasActive || previousInterval != samplingIntervalTicks) {
            start();
        }
    }

    private void loadConfiguration() {
        var cfg = plugin.getConfig();
        enabled = cfg.getBoolean("features.plugin-lag-watcher.enabled", true)
                && !PlatformDetector.isFolia(plugin.getSchedulerAdapter());
        notifyOps = cfg.getBoolean("features.plugin-lag-watcher.notify-ops", true);
        notifyConsole = cfg.getBoolean("features.plugin-lag-watcher.notify-console", true);
        requireTimings = cfg.getBoolean("features.plugin-lag-watcher.require-timings", false);
        double configuredThreshold = cfg.getDouble("features.plugin-lag-watcher.mspt-alert-threshold", 8.0);
        msptAlertThreshold = Double.isFinite(configuredThreshold)
                ? Math.max(2.0, Math.min(100.0, configuredThreshold)) : 8.0;
        long cooldownSeconds = Math.max(10L, Math.min(86_400L,
                cfg.getLong("features.plugin-lag-watcher.alert-cooldown-seconds", 60L)));
        alertCooldownNanos = cooldownSeconds * 1_000_000_000L;
        samplingIntervalTicks = Math.max(MIN_SAMPLING_INTERVAL_TICKS, Math.min(MAX_SAMPLING_INTERVAL_TICKS,
                cfg.getInt("features.plugin-lag-watcher.sampling-interval-ticks", 60)));
        String configuredCommand = cfg.getString("features.plugin-lag-watcher.inspect-command", "/nolag plugins");
        inspectCommand = (configuredCommand == null || configuredCommand.isBlank())
                ? "/nolag plugins" : configuredCommand.trim();
    }

    public synchronized void start() {
        active = false;
        cancelTasks();
        clearTrackedState();
        if (!enabled) {
            return;
        }
        Plugin[] plugins = Bukkit.getPluginManager().getPlugins();
        refreshPluginIndex(plugins);
        if (!inspectRegisteredListeners(plugins)) {
            return;
        }
        var scheduler = plugin.getSchedulerAdapter();
        if (scheduler == null) {
            plugin.getLogger().warning("[PluginLagWatcher] Scheduler adapter is unavailable; watcher was stopped.");
            return;
        }
        monitorTask = scheduler.runGlobalTimer(
                this::analyzeAndCheckAlerts,
                samplingIntervalTicks,
                samplingIntervalTicks
        );
        if (monitorTask == null || monitorTask.isCancelled()) {
            cancelTasks();
            clearTrackedState();
            plugin.getLogger().warning("[PluginLagWatcher] Monitor scheduler unavailable; watcher was stopped.");
            return;
        }
        active = true;
    }

    public synchronized void stop() {
        active = false;
        cancelTasks();
        clearTrackedState();
    }

    private void clearTrackedState() {
        analysisCycles.set(0L);
        lastAnalysisTimestamp = 0L;
        lastSampleNanos = 0L;
        timingsAvailable = false;
        timingsUnavailableWarned = false;
        warnedKeys.clear();
        metricsMap.clear();
        lastAlertTimestamps.clear();
        synchronized (listenerIndexLock) {
            lastTimedListenerNanos.clear();
            handlerListCache = null;
            handlerListCacheNanos = 0L;
        }
    }

    private void cancelTasks() {
        if (monitorTask != null) {
            monitorTask.cancel();
            monitorTask = null;
        }
    }

    public boolean isEnabled() {
        return enabled && active;
    }

    public boolean isTimingsAvailable() {
        return timingsAvailable;
    }

    public long getAnalysisCycles() {
        return analysisCycles.get();
    }

    public long getLastAnalysisTimestamp() {
        return lastAnalysisTimestamp;
    }

    private void refreshPluginIndex(Plugin[] plugins) {
        Set<String> presentPluginNames = ConcurrentHashMap.newKeySet(plugins.length);
        for (Plugin candidate : plugins) {
            if (candidate == null || candidate == plugin) {
                continue;
            }
            String pluginName = candidate.getName();
            presentPluginNames.add(pluginName);
            PluginMetrics metrics = metricsMap.get(pluginName);
            if (metrics == null || metrics.plugin != candidate) {
                metrics = new PluginMetrics(candidate);
                metricsMap.put(pluginName, metrics);
            }
            if (!candidate.isEnabled()) {
                metrics.resetForDisabled();
            }
        }

        metricsMap.keySet().removeIf(name -> !presentPluginNames.contains(name));
        lastAlertTimestamps.keySet().removeIf(name -> !presentPluginNames.contains(name));
    }

    private void analyzeAndCheckAlerts() {
        if (!isEnabled() || !samplingInProgress.compareAndSet(false, true)) {
            return;
        }
        try {
            var worldModule = plugin.getWorldModule();
            if (worldModule != null && worldModule.shouldSuppressTransientTpsActions()) {
                lastSampleNanos = 0L;
                return;
            }
            var tpsMonitor = plugin.getTPSMonitor();
            if (tpsMonitor == null) {
                return;
            }

            long nowNanos = System.nanoTime();
            long previousSampleNanos = lastSampleNanos;
            Plugin[] plugins = Bukkit.getPluginManager().getPlugins();
            refreshPluginIndex(plugins);
            double currentTps = tpsMonitor.getTPS();
            double currentMspt = tpsMonitor.getMSPT();
            if (!inspectRegisteredListeners(plugins) || !isEnabled()) {
                return;
            }

            if (shouldResetSampleWindow(previousSampleNanos, nowNanos)) {
                for (PluginMetrics metrics : metricsMap.values()) {
                    metrics.resetTimedSample();
                }
                lastSampleNanos = nowNanos;
                return;
            }

            // Measure the real wall-clock window instead of assuming the configured interval, so
            // a spike cannot push activityPercent to 100% for every plugin.
            long elapsedNanos = nowNanos - previousSampleNanos;
            double windowMillis = elapsedNanos > 0L
                    ? elapsedNanos / 1_000_000.0 : samplingIntervalTicks * 50.0;
            double actualWindowTicks = Math.max(1.0D, windowMillis / 50.0D);
            lastSampleNanos = nowNanos;
            long cycle = analysisCycles.incrementAndGet();
            lastAnalysisTimestamp = System.currentTimeMillis();
            double alertThreshold = msptAlertThreshold;

            for (Plugin other : plugins) {
                if (!isEnabled()) {
                    return;
                }
                if (other == null || other == plugin || !other.isEnabled()) {
                    continue;
                }
                PluginMetrics metrics = metricsMap.get(other.getName());
                if (metrics == null) {
                    continue;
                }
                metrics.rollWindow(actualWindowTicks, windowMillis);
                if (cycle < 2L) {
                    continue;
                }
                try {
                    double msptImpact = metrics.getEstimatedMspt();
                    int listenerCount = metrics.getListenerCount();
                    if (timingsAvailable && msptImpact >= alertThreshold) {
                        String reason = String.format(Locale.ROOT, "High estimated tick execution time (~%.2f ms MSPT)", msptImpact);
                        triggerAlert(other, "High MSPT Usage", msptImpact, currentTps, currentMspt, reason);
                        continue;
                    }
                    if (timingsAvailable && currentTps < 18.0 && metrics.getActivityPercent() >= 20.0
                            && msptImpact >= alertThreshold * 0.5) {
                        String reason = String.format(Locale.ROOT, "Frequent listener activity (%.1f%% activity) while server TPS is dropping", metrics.getActivityPercent());
                        triggerAlert(other, "Lag Spike Contributor", msptImpact, currentTps, currentMspt, reason);
                        continue;
                    }
                    // Growth must be sustained: a plugin that registers listeners while a world
                    // loads is not a leak, three cycles of continuous growth is a strong hint.
                    int growthStreak = metrics.updateListenerGrowthStreak(LISTENER_GROWTH_ALERT);
                    if (growthStreak >= LISTENER_GROWTH_STREAK_ALERT && listenerCount > LISTENER_COUNT_ALERT) {
                        String reason = String.format(Locale.ROOT,
                                "Sustained event listener growth (%d active listeners, +%d new for %d cycles)",
                                listenerCount, metrics.getListenerGrowth(), growthStreak);
                        triggerAlert(other, "Suspected Listener Leak", msptImpact, currentTps, currentMspt, reason);
                    }
                } finally {
                    metrics.commitListenerBaseline();
                }
            }
        } finally {
            samplingInProgress.set(false);
        }
    }

    private List<HandlerList> handlerLists() {
        long now = System.nanoTime();
        List<HandlerList> cached = handlerListCache;
        if (cached != null && now - handlerListCacheNanos < HANDLER_LIST_CACHE_NANOS) {
            return cached;
        }
        List<HandlerList> fresh;
        try {
            fresh = HandlerList.getHandlerLists();
        } catch (RuntimeException | LinkageError exception) {
            warnOnce("handler-lists-cache",
                    "[PluginLagWatcher] Failed to enumerate Bukkit HandlerLists.", exception);
            return cached != null ? cached : List.of();
        }
        if (fresh == null || fresh.isEmpty()) {
            fresh = cached != null ? cached : List.of();
        } else {
            fresh = List.copyOf(fresh);
        }
        handlerListCache = fresh;
        handlerListCacheNanos = now;
        return fresh;
    }

    /**
     * Walks every registered listener once, under a single lock. Per-plugin listener counts are
     * kept in {@code int[1]} cells so the pass does not allocate boxed counters.
     */
    private boolean inspectRegisteredListeners(Plugin[] plugins) {
        IdentityHashMap<Plugin, int[]> listenerCounts = new IdentityHashMap<>();
        Set<RegisteredListener> seenListeners = Collections.newSetFromMap(new IdentityHashMap<>());
        boolean completePass = false;
        int totalListeners = 0;
        int timedListeners = 0;
        boolean stayActive = true;

        try {
            List<HandlerList> handlerLists = handlerLists();
            synchronized (listenerIndexLock) {
                for (HandlerList handlerList : handlerLists) {
                    if (handlerList == null) {
                        continue;
                    }
                    RegisteredListener[] registered;
                    try {
                        registered = handlerList.getRegisteredListeners();
                    } catch (RuntimeException | LinkageError exception) {
                        warnOnce("handler-list-read",
                                "[PluginLagWatcher] Failed to read a HandlerList; skipping broken list.", exception);
                        continue;
                    }
                    for (RegisteredListener listener : registered) {
                        if (listener == null) {
                            continue;
                        }
                        Plugin owner = listener.getPlugin();
                        if (owner == null || owner == plugin || !owner.isEnabled()) {
                            continue;
                        }
                        totalListeners++;
                        int[] counter = listenerCounts.get(owner);
                        if (counter == null) {
                            counter = new int[1];
                            listenerCounts.put(owner, counter);
                        }
                        counter[0]++;
                        seenListeners.add(listener);
                        if (listener instanceof TimedRegisteredListener timedListener) {
                            timedListeners++;
                            long delta = timedDelta(listener, timedListener, owner);
                            if (delta > 0L) {
                                recordTimedDelta(owner, delta);
                            }
                        }
                    }
                }
                lastTimedListenerNanos.keySet().removeIf(listener -> !seenListeners.contains(listener));
            }
            completePass = true;
        } catch (RuntimeException | LinkageError exception) {
            warnOnce("handler-lists-enumeration",
                    "[PluginLagWatcher] Failed to enumerate Bukkit HandlerLists.", exception);
        } finally {
            if (completePass) {
                for (Plugin candidate : plugins) {
                    if (candidate == null || candidate == plugin) {
                        continue;
                    }
                    String candidateName = candidate.getName();
                    PluginMetrics metrics = metricsMap.get(candidateName);
                    if (metrics == null || metrics.plugin != candidate) {
                        metrics = new PluginMetrics(candidate);
                        metricsMap.put(candidateName, metrics);
                    }
                    if (candidate.isEnabled()) {
                        int[] counter = listenerCounts.get(candidate);
                        metrics.updateListenerCount(counter == null ? 0 : counter[0]);
                    } else {
                        metrics.resetForDisabled();
                    }
                }
                stayActive = updateTimingsAvailability(totalListeners, timedListeners);
            } else {
                synchronized (listenerIndexLock) {
                    lastTimedListenerNanos.keySet().removeIf(listener -> {
                        Plugin owner = listener.getPlugin();
                        return owner == null || !owner.isEnabled();
                    });
                }
            }
        }
        return stayActive;
    }

    /** Must be called while holding {@link #listenerIndexLock}. */
    private long timedDelta(RegisteredListener listener, TimedRegisteredListener timedListener, Plugin owner) {
        long currentNanos;
        try {
            currentNanos = timedListener.getTotalTime();
        } catch (RuntimeException | LinkageError exception) {
            warnOnce("timed-listener-read",
                    "[PluginLagWatcher] Failed to read TimedRegisteredListener total time.", exception);
            warnOnce("timed-listener-read-owner-" + owner.getName(),
                    "[PluginLagWatcher] Timing data is unreadable for plugin '" + owner.getName() + "'.", null);
            return 0L;
        }
        if (currentNanos < 0L) {
            warnOnce("timed-listener-negative",
                    "[PluginLagWatcher] TimedRegisteredListener returned negative timing value; ignoring negative sample.", null);
            return 0L;
        }
        Long previousNanos = lastTimedListenerNanos.put(listener, currentNanos);
        if (previousNanos == null) {
            return 0L;
        }
        long delta = currentNanos >= previousNanos ? currentNanos - previousNanos : currentNanos;
        return delta > 0L ? delta : 0L;
    }

    private void recordTimedDelta(Plugin owner, long delta) {
        String ownerName = owner.getName();
        PluginMetrics metrics = metricsMap.get(ownerName);
        if (metrics == null || metrics.plugin != owner) {
            metrics = new PluginMetrics(owner);
            metricsMap.put(ownerName, metrics);
        }
        metrics.recordTimedListenerNanos(delta);
    }

    private boolean updateTimingsAvailability(int totalListeners, int timedListeners) {
        if (totalListeners == 0) {
            return true;
        }
        if (timedListeners > 0) {
            timingsAvailable = true;
            timingsUnavailableWarned = false;
            return true;
        }
        timingsAvailable = false;
        if (requireTimings) {
            if (!timingsUnavailableWarned) {
                timingsUnavailableWarned = true;
                plugin.getLogger().warning("[PluginLagWatcher] TimedRegisteredListener timings are unavailable and require-timings is enabled; stopping watcher.");
            }
            stop();
            return false;
        }
        if (!timingsUnavailableWarned) {
            timingsUnavailableWarned = true;
            plugin.getLogger().warning("[PluginLagWatcher] Plugin timings (TimedRegisteredListener) are unavailable on this server; MSPT estimation is disabled and listener-count heuristics remain active.");
        }
        return true;
    }

    private void warnOnce(String key, String message, Throwable throwable) {
        if (!warnedKeys.add(key)) {
            return;
        }
        if (throwable == null) {
            plugin.getLogger().warning(message);
        } else {
            plugin.getLogger().log(Level.WARNING, message, throwable);
        }
    }

    private void triggerAlert(Plugin targetPlugin, String alertType, double msptImpact, double serverTps, double serverMspt, String reason) {
        if (!notifyConsole && !notifyOps) {
            return;
        }
        String name = targetPlugin.getName();
        long now = System.nanoTime();
        Long lastAlert = lastAlertTimestamps.get(name);
        if (lastAlert != null && now - lastAlert < alertCooldownNanos) {
            return;
        }
        lastAlertTimestamps.put(name, now);
        String version = safeVersion(targetPlugin);
        if (notifyConsole) {
            plugin.getLogger().warning(String.format(
                    Locale.ROOT,
                    "[PluginLagWatcher] PERFORMANCE WARNING: Plugin '%s' (v%s) may be contributing to performance degradation. Issue: %s | Estimated MSPT impact: %.2fms (Server MSPT: %s, TPS: %.2f) | Details: %s",
                    name, version, alertType, msptImpact,
                    Double.isFinite(serverMspt) && serverMspt >= 0.0D
                            ? String.format(Locale.ROOT, "%.2fms", serverMspt) : "unavailable",
                    serverTps, reason
            ));
        }
        if (!notifyOps) {
            return;
        }
        Component prefix = AdventureText.deserialize("&8[&6&lNoLag-Watcher&8] ");
        Component separator = AdventureText.deserialize("&8----------------------------------------");
        Component line1 = prefix.append(AdventureText.deserialize("&c&lPERFORMANCE WARNING!"));
        Component line2 = prefix
                .append(AdventureText.deserialize("&7• Plugin: "))
                .append(Component.text(name, NamedTextColor.YELLOW, TextDecoration.BOLD))
                .append(AdventureText.deserialize("&7 (v"))
                .append(Component.text(version, NamedTextColor.GRAY))
                .append(Component.text(")", NamedTextColor.GRAY));
        Component line3 = prefix
                .append(AdventureText.deserialize("&7• Detected issue: "))
                .append(Component.text(alertType, NamedTextColor.RED));
        Component line4 = prefix.append(AdventureText.deserialize("&7• Estimated MSPT impact: &e"
                + String.format(Locale.ROOT, "~%.2f ms", msptImpact) + "&7 | Server TPS: "
                + (serverTps < 18.0 ? "&c" : "&a") + String.format(Locale.ROOT, "%.2f", serverTps)));
        Component line5 = prefix
                .append(AdventureText.deserialize("&7• Details: "))
                .append(Component.text(reason, NamedTextColor.WHITE));
        Component line6 = prefix
                .append(AdventureText.deserialize("&7• Inspect: "))
                .append(Component.text(inspectCommand, NamedTextColor.AQUA));
        // One packet per player instead of eight.
        Component message = separator.append(Component.newline())
                .append(line1).append(Component.newline())
                .append(line2).append(Component.newline())
                .append(line3).append(Component.newline())
                .append(line4).append(Component.newline())
                .append(line5).append(Component.newline())
                .append(line6).append(Component.newline())
                .append(separator);
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player == null) {
                continue;
            }
            if (player.isOp() || player.hasPermission("nolag.admin") || player.hasPermission("nolag.plugins")) {
                player.sendMessage(message);
            }
        }
    }

    static boolean shouldResetSampleWindow(long previousSampleNanos, long nowNanos) {
        return previousSampleNanos == 0L || nowNanos - previousSampleNanos <= 0L;
    }

    /**
     * Reads a plugin version without assuming Paper: {@code getPluginMeta()} is Paper-only and
     * throws {@link NoSuchMethodError} (a {@link LinkageError}) on Spigot.
     */
    private static String safeVersion(Plugin target) {
        try {
            String version = target.getPluginMeta().getVersion();
            if (version != null && !version.isBlank()) {
                return version;
            }
        } catch (RuntimeException | LinkageError ignored) {
            // Fall through to the universal Bukkit API.
        }
        try {
            String version = target.getDescription().getVersion();
            return (version == null || version.isBlank()) ? "?" : version;
        } catch (RuntimeException | LinkageError ignored) {
            return "?";
        }
    }

    public List<PluginProfile> getTopLaggingPlugins() {
        double alertThreshold = msptAlertThreshold;
        List<PluginProfile> profiles = new ArrayList<>(metricsMap.size());
        for (PluginMetrics metrics : metricsMap.values()) {
            Plugin target = metrics.plugin;
            if (target == null || target == plugin || !target.isEnabled()) {
                continue;
            }
            double msptImpact = metrics.getEstimatedMspt();
            int listenerCount = metrics.getListenerCount();
            if (msptImpact <= 0.0D && listenerCount <= 0) {
                // An idle plugin with no listeners and no timing data is not a lag candidate;
                // listing it only filled the top-10 with CLEAN zero rows.
                continue;
            }
            profiles.add(new PluginProfile(
                    target.getName(),
                    safeVersion(target),
                    msptImpact,
                    metrics.getActivityPercent(),
                    listenerCount,
                    metrics.getRiskLevel(alertThreshold)
            ));
        }
        profiles.sort(Comparator.comparingDouble(PluginProfile::msptImpact).reversed()
                .thenComparing(Comparator.comparingDouble(PluginProfile::activityPercent).reversed())
                .thenComparing(PluginProfile::name, String.CASE_INSENSITIVE_ORDER));
        return Collections.unmodifiableList(profiles);
    }

    public record PluginProfile(
            String name,
            String version,
            double msptImpact,
            double activityPercent,
            int listenerCount,
            RiskLevel riskLevel
    ) {}

    public enum RiskLevel {
        CLEAN("&aCLEAN"),
        MODERATE("&eMODERATE"),
        HIGH("&cHIGH"),
        CRITICAL("&4CRITICAL");

        private final String display;

        RiskLevel(String display) {
            this.display = display;
        }

        public String getDisplay() {
            return display;
        }
    }

    private static final class PluginMetrics {
        private final Plugin plugin;
        private final AtomicLong timedNanos = new AtomicLong();
        private volatile int listenerCount;
        private volatile int previousListenerCount;
        private volatile int listenerGrowthStreak;
        private volatile boolean hasListenerSample;
        private volatile double estimatedMspt;
        private volatile double activityPercent;

        private PluginMetrics(Plugin plugin) {
            this.plugin = plugin;
        }

        private void recordTimedListenerNanos(long nanos) {
            timedNanos.addAndGet(nanos);
        }

        private void updateListenerCount(int count) {
            if (!hasListenerSample) {
                previousListenerCount = count;
                listenerCount = count;
                hasListenerSample = true;
                return;
            }
            listenerCount = count;
        }

        private void commitListenerBaseline() {
            previousListenerCount = listenerCount;
            hasListenerSample = true;
        }

        private int updateListenerGrowthStreak(int growthThreshold) {
            if (getListenerGrowth() >= growthThreshold) {
                listenerGrowthStreak = Math.min(30, listenerGrowthStreak + 1);
            } else {
                listenerGrowthStreak = 0;
            }
            return listenerGrowthStreak;
        }

        private void resetForDisabled() {
            timedNanos.set(0L);
            listenerCount = 0;
            previousListenerCount = 0;
            listenerGrowthStreak = 0;
            hasListenerSample = false;
            estimatedMspt = 0.0D;
            activityPercent = 0.0D;
        }

        private int getListenerCount() {
            return listenerCount;
        }

        private int getListenerGrowth() {
            return Math.max(0, listenerCount - previousListenerCount);
        }

        private void resetTimedSample() {
            timedNanos.set(0L);
        }

        /**
         * @param windowTicks  real ticks covered by the sample, from the elapsed wall clock
         * @param windowMillis real wall-clock duration of the sample, used as the activity basis
         */
        private void rollWindow(double windowTicks, double windowMillis) {
            long nanos = timedNanos.getAndSet(0L);
            double ticks = Math.max(1.0D, windowTicks);
            double millis = Math.max(1.0D, windowMillis);
            double currentEstimate = (nanos / 1_000_000.0) / ticks;
            activityPercent = Math.min(100.0, (nanos / 1_000_000.0) / millis * 100.0);
            if (currentEstimate <= 0.0) {
                estimatedMspt *= 0.35;
                if (estimatedMspt < 0.02) {
                    estimatedMspt = 0.0;
                }
            } else if (estimatedMspt == 0.0) {
                estimatedMspt = currentEstimate;
            } else {
                estimatedMspt = estimatedMspt * 0.45 + currentEstimate * 0.55;
            }
        }

        private double getEstimatedMspt() {
            return Math.max(0.0, estimatedMspt);
        }

        private double getActivityPercent() {
            return activityPercent;
        }

        private RiskLevel getRiskLevel(double alertThreshold) {
            if (estimatedMspt >= alertThreshold) return RiskLevel.CRITICAL;
            if (estimatedMspt >= alertThreshold * 0.5 || activityPercent >= 35.0) return RiskLevel.HIGH;
            if (estimatedMspt >= alertThreshold * 0.2 || activityPercent >= 15.0) return RiskLevel.MODERATE;
            return RiskLevel.CLEAN;
        }
    }
}
