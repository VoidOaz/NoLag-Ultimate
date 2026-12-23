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

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;

public final class PluginLagWatcherModule {

    private static final int MIN_SAMPLING_INTERVAL_TICKS = 20;
    private static final int MAX_SAMPLING_INTERVAL_TICKS = 1_200;
    private static final long HANDLER_LIST_CACHE_NANOS = 15_000_000_000L;
    private static final int MAX_ALERTS_PER_CYCLE = 3;

    private static final long DEFAULT_LEAK_WINDOW_SECONDS = 180L;
    private static final int DEFAULT_LEAK_MIN_GROWTH = 20;
    private static final int DEFAULT_LEAK_MIN_COUNT = 80;
    private static final int DEFAULT_LEAK_MIN_INCREASING_SAMPLES = 4;

    private static final boolean HAS_GET_CURRENT_TICK = hasMethod(Bukkit.class, "getCurrentTick");
    private static final boolean HAS_ADVENTURE_PLAYER_SEND = hasMethod(Player.class, "sendMessage", Component.class);
    private static final boolean HAS_PLUGIN_META = hasMethod(Plugin.class, "getPluginMeta");

    private static final Component ALERT_PREFIX = AdventureText.deserialize("&8[&6&lNoLag-Watcher&8] ");
    private static final Component ALERT_SEPARATOR = AdventureText.deserialize("&8----------------------------------------");
    private static final Component ALERT_TITLE = ALERT_PREFIX.append(AdventureText.deserialize("&c&lPERFORMANCE WARNING!"));
    private static final Component ALERT_PLUGIN_LABEL = ALERT_PREFIX.append(AdventureText.deserialize("&7• Plugin: "));
    private static final Component ALERT_ISSUE_LABEL = ALERT_PREFIX.append(AdventureText.deserialize("&7• Detected issue: "));
    private static final Component ALERT_IMPACT_LABEL = ALERT_PREFIX.append(AdventureText.deserialize("&7• Estimated listener time: "));
    private static final Component ALERT_DETAILS_LABEL = ALERT_PREFIX.append(AdventureText.deserialize("&7• Details: "));
    private static final Component ALERT_INSPECT_LABEL = ALERT_PREFIX.append(AdventureText.deserialize("&7• Inspect: "));

    private final NoLag plugin;
    private final Object inspectionLock = new Object();
    private volatile boolean enabled = true;
    private volatile boolean active;
    private volatile boolean notifyOps = true;
    private volatile boolean notifyConsole = true;
    private volatile boolean requireTimings;
    private volatile double msptAlertThreshold = 8.0;
    private volatile long alertCooldownNanos = 60_000_000_000L;
    private volatile int samplingIntervalTicks = 60;
    private volatile String inspectCommand = "/nolag plugins";

    private volatile long listenerLeakWindowNanos = DEFAULT_LEAK_WINDOW_SECONDS * 1_000_000_000L;
    private volatile int listenerLeakMinGrowth = DEFAULT_LEAK_MIN_GROWTH;
    private volatile int listenerLeakMinCount = DEFAULT_LEAK_MIN_COUNT;
    private volatile int listenerLeakMinIncreasingSamples = DEFAULT_LEAK_MIN_INCREASING_SAMPLES;

    private static final long SAMPLING_STALE_NANOS = 30_000_000_000L;

    private volatile boolean timingsAvailable;
    private volatile boolean timingsUnavailableWarned;
    private volatile boolean sparkAvailable;
    private final AtomicLong analysisCycles = new AtomicLong();
    private final AtomicLong samplingEpoch = new AtomicLong();
    private final AtomicReference<SamplingAttempt> activeSamplingAttempt = new AtomicReference<>();
    private volatile long lastAnalysisTimestamp;
    private volatile long lastSampleNanos;
    private volatile int lastSampleTick = -1;
    private TaskHandle monitorTask;
    private final ConcurrentMap<String, PluginMetrics> metricsMap = new ConcurrentHashMap<>();
    private final ConcurrentMap<AlertKey, Long> lastAlertTimestamps = new ConcurrentHashMap<>();
    private final Set<String> warnedKeys = ConcurrentHashMap.newKeySet();

    private final IdentityHashMap<RegisteredListener, TimedEntry> lastTimedListenerNanos = new IdentityHashMap<>();
    private final IdentityHashMap<Plugin, ListenerCounter> listenerCountScratch = new IdentityHashMap<>();
    private final Set<String> presentPluginNameScratch = new HashSet<>(64);
    private List<HandlerList> handlerListCache;
    private long handlerListCacheNanos;
    private volatile long lastListenerInventoryNanos = Long.MIN_VALUE;
    private long timedSweepGeneration;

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
        double threshold = cfg.getDouble("features.plugin-lag-watcher.mspt-alert-threshold", 8.0D);
        msptAlertThreshold = Double.isFinite(threshold) ? Math.max(1.0D, Math.min(100.0D, threshold)) : 8.0D;
        alertCooldownNanos = TimeUnit.SECONDS.toNanos(Math.max(5L, Math.min(3600L,
                cfg.getLong("features.plugin-lag-watcher.alert-cooldown-seconds", 60L))));
        samplingIntervalTicks = Math.max(MIN_SAMPLING_INTERVAL_TICKS, Math.min(MAX_SAMPLING_INTERVAL_TICKS,
                cfg.getInt("features.plugin-lag-watcher.sampling-interval-ticks", 60)));
        String command = cfg.getString("features.plugin-lag-watcher.inspect-command", "/nolag plugins");
        inspectCommand = command == null || command.isBlank() ? "/nolag plugins" : command;

        listenerLeakWindowNanos = TimeUnit.SECONDS.toNanos(Math.max(30L, Math.min(3600L,
                cfg.getLong("features.plugin-lag-watcher.leak.window-seconds", DEFAULT_LEAK_WINDOW_SECONDS))));
        listenerLeakMinGrowth = Math.max(1, Math.min(10000,
                cfg.getInt("features.plugin-lag-watcher.leak.minimum-growth", DEFAULT_LEAK_MIN_GROWTH)));
        listenerLeakMinCount = Math.max(1, Math.min(100000,
                cfg.getInt("features.plugin-lag-watcher.leak.minimum-count", DEFAULT_LEAK_MIN_COUNT)));
        listenerLeakMinIncreasingSamples = Math.max(2, Math.min(20,
                cfg.getInt("features.plugin-lag-watcher.leak.minimum-increasing-samples", DEFAULT_LEAK_MIN_INCREASING_SAMPLES)));
    }

    public synchronized void start() {
        active = false;
        cancelTasks();
        clearTrackedState();
        if (!enabled) {
            return;
        }
        sparkAvailable = detectSpark();
        PluginSnapshot[] plugins = capturePluginSnapshots();
        long nowNanos = System.nanoTime();
        ListenerTimingSample[] snapshot = captureListenerSnapshot(nowNanos);
        boolean stayActive;
        synchronized (inspectionLock) {
            stayActive = inspectListenerSnapshot(plugins, snapshot, nowNanos);
        }
        if (!stayActive) {
            stop();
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
        samplingEpoch.incrementAndGet();
        SamplingAttempt attempt = activeSamplingAttempt.getAndSet(null);
        if (attempt != null && attempt.task != null) {
            attempt.task.cancel();
        }
        analysisCycles.set(0L);
        lastAnalysisTimestamp = 0L;
        lastSampleNanos = 0L;
        lastSampleTick = -1;
        timingsAvailable = false;
        warnedKeys.clear();
        metricsMap.clear();
        lastAlertTimestamps.clear();
        synchronized (inspectionLock) {
            lastTimedListenerNanos.clear();
            handlerListCache = null;
            handlerListCacheNanos = 0L;
            lastListenerInventoryNanos = Long.MIN_VALUE;
            timedSweepGeneration = 0L;
            listenerCountScratch.clear();
            presentPluginNameScratch.clear();
        }
    }

    private void cancelTasks() {
        samplingEpoch.incrementAndGet();
        SamplingAttempt attempt = activeSamplingAttempt.getAndSet(null);
        if (attempt != null && attempt.task != null) {
            attempt.task.cancel();
        }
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

    public boolean isSparkAvailable() {
        return sparkAvailable;
    }

    public long getAnalysisCycles() {
        return analysisCycles.get();
    }

    public long getLastAnalysisTimestamp() {
        return lastAnalysisTimestamp;
    }

    private void analyzeAndCheckAlerts() {
        if (!isEnabled()) {
            return;
        }
        long nowNanos = System.nanoTime();
        SamplingAttempt existingAttempt = activeSamplingAttempt.get();
        if (existingAttempt != null) {
            if (!isSamplingAttemptStale(existingAttempt, nowNanos)) {
                return;
            }
            activeSamplingAttempt.compareAndSet(existingAttempt, null);
        }
        SamplingAttempt attempt = new SamplingAttempt(samplingEpoch.incrementAndGet(), nowNanos);
        if (!activeSamplingAttempt.compareAndSet(null, attempt)) {
            return;
        }
        boolean dispatchedAsync = false;
        try {
            var worldModule = plugin.getWorldModule();
            if (worldModule != null && worldModule.shouldSuppressTransientTpsActions()) {
                lastSampleNanos = 0L;
                lastSampleTick = -1;
                return;
            }
            var tpsMonitor = plugin.getTPSMonitor();
            var scheduler = plugin.getSchedulerAdapter();
            if (tpsMonitor == null || scheduler == null) {
                return;
            }

            int currentTick = readCurrentTick();
            double currentTps = tpsMonitor.getTPS();
            double currentMspt = resolveServerMspt(tpsMonitor.getMSPT());
            PluginSnapshot[] plugins = capturePluginSnapshots();
            ListenerTimingSample[] snapshot = shouldCollectListenerSnapshot(nowNanos)
                    ? captureListenerSnapshot(nowNanos)
                    : null;

            TaskHandle asyncHandle = scheduler.runAsync(() ->
                    runAsyncAnalysis(attempt, plugins, snapshot, nowNanos, currentTick, currentTps, currentMspt));
            if (asyncHandle != null && !asyncHandle.isCancelled()) {
                attempt.task = asyncHandle;
                dispatchedAsync = true;
                if (!isEnabled() || activeSamplingAttempt.get() != attempt) {
                    asyncHandle.cancel();
                    activeSamplingAttempt.compareAndSet(attempt, null);
                }
            }
        } finally {
            if (!dispatchedAsync) {
                activeSamplingAttempt.compareAndSet(attempt, null);
            }
        }
    }

    static boolean isSamplingAttemptStale(SamplingAttempt attempt, long nowNanos) {
        if (attempt == null) {
            return false;
        }
        TaskHandle task = attempt.task;
        if (task != null && task.isCancelled()) {
            return true;
        }
        return nowNanos - attempt.startedAtNanos > SAMPLING_STALE_NANOS;
    }

    static final class SamplingAttempt {
        final long epoch;
        final long startedAtNanos;
        volatile TaskHandle task;

        SamplingAttempt(long epoch, long startedAtNanos) {
            this.epoch = epoch;
            this.startedAtNanos = startedAtNanos;
        }
    }

    private void runAsyncAnalysis(SamplingAttempt attempt, PluginSnapshot[] plugins, ListenerTimingSample[] snapshot,
                                  long nowNanos, int currentTick, double currentTps, double currentMspt) {
        try {
            if (!isEnabled() || activeSamplingAttempt.get() != attempt) {
                return;
            }
            List<PendingAlert> pendingAlerts = null;
            boolean shouldStop = false;

            synchronized (inspectionLock) {
                if (!isEnabled() || activeSamplingAttempt.get() != attempt) {
                    return;
                }
                if (snapshot != null) {
                    boolean stayActive = inspectListenerSnapshot(plugins, snapshot, nowNanos);
                    if (!stayActive) {
                        shouldStop = true;
                    }
                }
                if (!shouldStop && isEnabled()) {
                    long previousSampleNanos = lastSampleNanos;
                    int previousSampleTick = lastSampleTick;
                    if (shouldResetSampleWindow(previousSampleNanos, nowNanos)) {
                        for (PluginMetrics metrics : metricsMap.values()) {
                            metrics.resetTimedSample();
                        }
                        lastSampleNanos = nowNanos;
                        lastSampleTick = currentTick;
                        return;
                    }

                    long elapsedNanos = nowNanos - previousSampleNanos;
                    double windowMillis = elapsedNanos > 0L
                            ? elapsedNanos / 1_000_000.0 : samplingIntervalTicks * 50.0;
                    double actualWindowTicks = resolveActualWindowTicks(
                            previousSampleTick, currentTick, windowMillis, currentTps);
                    lastSampleNanos = nowNanos;
                    lastSampleTick = currentTick;
                    long cycle = analysisCycles.incrementAndGet();
                    lastAnalysisTimestamp = System.currentTimeMillis();
                    double alertThreshold = msptAlertThreshold;

                    long leakWindow = listenerLeakWindowNanos;
                    int minGrowth = listenerLeakMinGrowth;
                    int minCount = listenerLeakMinCount;
                    int minIncreasing = listenerLeakMinIncreasingSamples;

                    for (PluginSnapshot other : plugins) {
                        if (!isEnabled()) {
                            return;
                        }
                        if (other == null || other.plugin() == plugin || !other.enabled()) {
                            continue;
                        }
                        PluginMetrics metrics = metricsMap.get(other.name());
                        if (metrics == null) {
                            continue;
                        }
                        metrics.rollWindow(actualWindowTicks, windowMillis);
                        metrics.recordListenerTrendSample(nowNanos, leakWindow);
                        if (cycle < 2L) {
                            continue;
                        }
                        double msptImpact = metrics.getEstimatedMspt();
                        int listenerCount = metrics.getListenerCount();
                        if (timingsAvailable && msptImpact >= alertThreshold) {
                            String reason = String.format(Locale.ROOT,
                                    "High listener execution time (~%.2f ms/tick; tasks and commands excluded)", msptImpact);
                            pendingAlerts = appendAlertIfAllowed(pendingAlerts, other, "High Listener Time",
                                    msptImpact, currentTps, currentMspt, reason, nowNanos);
                        } else if (timingsAvailable && currentTps < 18.0 && metrics.getActivityPercent() >= 20.0
                                && msptImpact >= alertThreshold * 0.5) {
                            String reason = String.format(Locale.ROOT,
                                    "Frequent listener time (%.1f%% of window) while server TPS is dropping",
                                    metrics.getActivityPercent());
                            pendingAlerts = appendAlertIfAllowed(pendingAlerts, other, "Listener Lag Contributor",
                                    msptImpact, currentTps, currentMspt, reason, nowNanos);
                        }
                        ListenerTrendResult trend = metrics.evaluateListenerLeakTrend(
                                nowNanos, leakWindow, minGrowth, minCount, minIncreasing);
                        if (trend != null) {
                            String reason = String.format(Locale.ROOT,
                                    "Sustained listener growth over %ds (%d active listeners, +%d net growth across %d steps)",
                                    leakWindow / 1_000_000_000L, listenerCount, trend.netGrowth(), trend.increasingSteps());
                            pendingAlerts = appendAlertIfAllowed(pendingAlerts, other, "Suspected Listener Leak",
                                    msptImpact, currentTps, currentMspt, reason, nowNanos);
                        }
                    }
                }
            }

            if (shouldStop) {
                var scheduler = plugin.getSchedulerAdapter();
                if (scheduler != null) {
                    scheduler.runGlobal(this::stop);
                }
                return;
            }
            if (pendingAlerts != null && !pendingAlerts.isEmpty()) {
                dispatchPendingAlerts(pendingAlerts);
            }
        } finally {
            activeSamplingAttempt.compareAndSet(attempt, null);
        }
    }

    private double resolveActualWindowTicks(int previousTick, int currentTick, double windowMillis, double currentTps) {
        if (currentTick >= 0 && previousTick >= 0 && currentTick > previousTick) {
            return currentTick - previousTick;
        }
        double effectiveTps = Double.isFinite(currentTps) && currentTps > 0.0D
                ? Math.min(20.0D, currentTps) : 20.0D;
        return Math.max(1.0D, (windowMillis / 1_000.0D) * effectiveTps);
    }

    public double resolveServerMspt(double tpsMonitorMspt) {
        if (Double.isFinite(tpsMonitorMspt) && tpsMonitorMspt >= 0.0D) {
            return tpsMonitorMspt;
        }
        return sparkAvailable ? readSparkServerMspt() : Double.NaN;
    }

    private boolean shouldCollectListenerSnapshot(long nowNanos) {
        long inventoryIntervalNanos = Math.max(5_000_000_000L, listenerLeakWindowNanos / 12L);
        return timingsAvailable
                || lastListenerInventoryNanos == Long.MIN_VALUE
                || nowNanos - lastListenerInventoryNanos >= inventoryIntervalNanos;
    }

    private List<HandlerList> handlerLists(long nowNanos) {
        List<HandlerList> cached = handlerListCache;
        if (cached != null && nowNanos - handlerListCacheNanos < HANDLER_LIST_CACHE_NANOS) {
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
        handlerListCacheNanos = nowNanos;
        return fresh;
    }

    private PluginSnapshot[] capturePluginSnapshots() {
        Plugin[] rawPlugins = Bukkit.getPluginManager().getPlugins();
        List<PluginSnapshot> snapshots = new ArrayList<>(rawPlugins.length);
        for (Plugin candidate : rawPlugins) {
            if (candidate == null || candidate == plugin) {
                continue;
            }
            snapshots.add(new PluginSnapshot(
                    candidate, candidate.getName(), safeVersion(candidate), candidate.isEnabled()));
        }
        return snapshots.toArray(new PluginSnapshot[0]);
    }

    private ListenerTimingSample[] captureListenerSnapshot(long nowNanos) {
        List<HandlerList> handlerLists = handlerLists(nowNanos);
        if (handlerLists.isEmpty()) {
            return new ListenerTimingSample[0];
        }
        List<ListenerTimingSample> samples = new ArrayList<>(128);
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
            if (registered == null || registered.length == 0) {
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
                String ownerName = owner.getName();
                boolean timed = listener instanceof TimedRegisteredListener;
                long totalTimeNanos = 0L;
                boolean readFailed = false;
                if (timed) {
                    TimedRegisteredListener timedListener = (TimedRegisteredListener) listener;
                    try {
                        totalTimeNanos = timedListener.getTotalTime();
                    } catch (RuntimeException | LinkageError exception) {
                        readFailed = true;
                        warnOnce("timed-listener-read",
                                "[PluginLagWatcher] Failed to read TimedRegisteredListener total time.", exception);
                        warnOnce("timed-listener-read-owner-" + ownerName,
                                "[PluginLagWatcher] Timing data is unreadable for plugin '" + ownerName + "'.", null);
                    }
                }
                samples.add(new ListenerTimingSample(
                        listener, owner, ownerName, timed, totalTimeNanos, readFailed));
            }
        }
        return samples.toArray(new ListenerTimingSample[0]);
    }

    private boolean inspectListenerSnapshot(PluginSnapshot[] plugins, ListenerTimingSample[] snapshot, long nowNanos) {
        lastListenerInventoryNanos = nowNanos;
        long generation = ++timedSweepGeneration;
        for (ListenerCounter counter : listenerCountScratch.values()) {
            counter.value = 0;
        }

        boolean completePass = false;
        int totalListeners = 0;
        int timedListeners = 0;
        boolean stayActive = true;
        Set<Plugin> enabledPlugins = Collections.newSetFromMap(new IdentityHashMap<>());
        for (PluginSnapshot candidate : plugins) {
            if (candidate != null && candidate.plugin() != plugin && candidate.enabled()) {
                enabledPlugins.add(candidate.plugin());
            }
        }

        try {
            if (snapshot != null) {
                for (ListenerTimingSample sample : snapshot) {
                    if (sample == null || sample.owner() == null || sample.owner() == plugin) {
                        continue;
                    }
                    totalListeners++;
                    ListenerCounter counter = listenerCountScratch.get(sample.owner());
                    if (counter == null) {
                        counter = new ListenerCounter();
                        listenerCountScratch.put(sample.owner(), counter);
                    }
                    counter.value++;
                    if (sample.timed()) {
                        timedListeners++;
                        long delta = timedDelta(sample, generation);
                        if (delta > 0L) {
                            PluginMetrics ownerMetrics = ensureMetrics(sample.owner(), sample.ownerName());
                            ownerMetrics.recordTimedListenerNanos(delta);
                        }
                    }
                }
            }
            if ((generation & 7L) == 0L && !lastTimedListenerNanos.isEmpty()) {
                lastTimedListenerNanos.entrySet().removeIf(entry -> entry.getValue().lastSeenGeneration != generation);
            }
            completePass = true;
        } catch (RuntimeException | LinkageError exception) {
            warnOnce("handler-lists-enumeration",
                    "[PluginLagWatcher] Failed to inspect registered listeners.", exception);
        } finally {
            if (completePass) {
                presentPluginNameScratch.clear();
                for (PluginSnapshot candidate : plugins) {
                    if (candidate == null || candidate.plugin() == plugin) {
                        continue;
                    }
                    presentPluginNameScratch.add(candidate.name());
                    PluginMetrics metrics = ensureMetrics(candidate.plugin(), candidate.name());
                    if (candidate.enabled()) {
                        ListenerCounter counter = listenerCountScratch.get(candidate.plugin());
                        metrics.updateListenerCount(counter == null ? 0 : counter.value);
                    } else {
                        metrics.resetForDisabled();
                    }
                }
                metricsMap.keySet().removeIf(name -> !presentPluginNameScratch.contains(name));
                lastAlertTimestamps.keySet().removeIf(key -> !presentPluginNameScratch.contains(key.pluginName()));
                listenerCountScratch.keySet().removeIf(owner -> owner == null || !enabledPlugins.contains(owner));
                stayActive = updateTimingsAvailability(totalListeners, timedListeners);
            } else {
                Set<RegisteredListener> seenListeners = Collections.newSetFromMap(new IdentityHashMap<>());
                if (snapshot != null) {
                    for (ListenerTimingSample sample : snapshot) {
                        if (sample != null && enabledPlugins.contains(sample.owner())) {
                            seenListeners.add(sample.listener());
                        }
                    }
                }
                lastTimedListenerNanos.keySet().removeIf(listener -> !seenListeners.contains(listener));
            }
        }
        return stayActive;
    }

    private PluginMetrics ensureMetrics(Plugin owner, String name) {
        PluginMetrics metrics = metricsMap.get(name);
        if (metrics == null || metrics.plugin != owner) {
            metrics = new PluginMetrics(owner);
            metricsMap.put(name, metrics);
        }
        return metrics;
    }

    private long timedDelta(ListenerTimingSample sample, long generation) {
        if (sample.readFailed()) {
            return 0L;
        }
        long currentNanos = sample.totalTimeNanos();
        if (currentNanos < 0L) {
            warnOnce("timed-listener-negative",
                    "[PluginLagWatcher] TimedRegisteredListener returned negative timing value; ignoring negative sample.", null);
            return 0L;
        }
        TimedEntry entry = lastTimedListenerNanos.get(sample.listener());
        if (entry == null) {
            entry = new TimedEntry(currentNanos, generation);
            lastTimedListenerNanos.put(sample.listener(), entry);
            return 0L;
        }
        long previousNanos = entry.lastNanos;
        entry.lastNanos = currentNanos;
        entry.lastSeenGeneration = generation;
        return computeTimedDelta(previousNanos, currentNanos);
    }

    static long computeTimedDelta(long previousNanos, long currentNanos) {
        if (currentNanos < 0L) {
            return 0L;
        }
        long delta = currentNanos >= previousNanos ? currentNanos - previousNanos : currentNanos;
        return delta > 0L ? delta : 0L;
    }

    record PluginSnapshot(Plugin plugin, String name, String version, boolean enabled) {
    }

    record ListenerTimingSample(RegisteredListener listener, Plugin owner, String ownerName,
                                boolean timed, long totalTimeNanos, boolean readFailed) {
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
                plugin.getLogger().warning("[PluginLagWatcher] bukkit.yml settings.plugin-profiling is disabled "
                        + "(TimedRegisteredListener unavailable) and require-timings is enabled; stopping watcher.");
            }
            return false;
        }
        if (!timingsUnavailableWarned) {
            timingsUnavailableWarned = true;
            plugin.getLogger().warning("[PluginLagWatcher] Listener profiling (bukkit.yml -> settings.plugin-profiling: true) "
                    + "is disabled by default, so per-plugin listener time cannot be measured. "
                    + "Enabling plugin-profiling adds timing overhead to every Bukkit event and still excludes scheduler tasks/packets; "
                    + (sparkAvailable
                    ? "Spark is installed for full-server profiling, while listener-leak detection remains active."
                    : "install Spark for full-server profiling. Listener-leak detection remains active."));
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

    private List<PendingAlert> appendAlertIfAllowed(List<PendingAlert> list, PluginSnapshot targetPlugin,
                                                    String alertType, double msptImpact, double serverTps,
                                                    double serverMspt, String reason, long nowNanos) {
        if ((!notifyConsole && !notifyOps)
                || (list != null && list.size() >= MAX_ALERTS_PER_CYCLE)) {
            return list;
        }
        String name = targetPlugin.name();
        if (!shouldAllowAlert(lastAlertTimestamps, name, alertType, nowNanos, alertCooldownNanos)) {
            return list;
        }
        String version = targetPlugin.version();
        String consoleMessage = notifyConsole
                ? String.format(
                        Locale.ROOT,
                        "[PluginLagWatcher] PERFORMANCE WARNING: Plugin '%s' (v%s) | Issue: %s | Estimated listener time: %.2fms/tick (Server MSPT: %s, TPS: %.2f) | Details: %s",
                        name, version, alertType, msptImpact,
                        Double.isFinite(serverMspt) && serverMspt >= 0.0D
                                ? String.format(Locale.ROOT, "%.2fms", serverMspt) : "unavailable",
                        serverTps, reason)
                : null;
        Component playerComponent = notifyOps
                ? buildAlertComponent(name, version, alertType, msptImpact, serverTps, reason, inspectCommand)
                : null;
        if (list == null) {
            list = new ArrayList<>(MAX_ALERTS_PER_CYCLE);
        }
        list.add(new PendingAlert(consoleMessage, playerComponent));
        return list;
    }

    private void dispatchPendingAlerts(List<PendingAlert> alerts) {
        List<Component> playerMessages = null;
        for (PendingAlert alert : alerts) {
            if (alert.consoleMessage() != null) {
                plugin.getLogger().warning(alert.consoleMessage());
            }
            if (alert.playerComponent() != null) {
                if (playerMessages == null) {
                    playerMessages = new ArrayList<>(alerts.size());
                }
                playerMessages.add(alert.playerComponent());
            }
        }
        if (playerMessages == null || playerMessages.isEmpty() || !notifyOps) {
            return;
        }
        List<Component> messagesToSend = playerMessages;
        var scheduler = plugin.getSchedulerAdapter();
        if (scheduler == null) {
            return;
        }
        scheduler.runGlobal(() -> {
            if (!isEnabled() || !notifyOps) {
                return;
            }
            var online = Bukkit.getOnlinePlayers();
            if (online.isEmpty()) {
                return;
            }
            boolean folia = scheduler.isFolia();
            for (Player recipient : online) {
                Runnable deliver = () -> {
                    if (!isEnabled() || !notifyOps || !recipient.isOnline()
                            || (!recipient.hasPermission("nolag.admin")
                            && !recipient.hasPermission("nolag.plugins"))) {
                        return;
                    }
                    for (Component message : messagesToSend) {
                        sendPlayerMessage(recipient, message);
                    }
                };
                if (folia) {
                    scheduler.runEntity(recipient, deliver);
                } else {
                    deliver.run();
                }
            }
        });
    }

    static Component buildAlertComponent(String name, String version, String alertType,
                                         double msptImpact, double serverTps,
                                         String reason, String inspectCommand) {
        Component line2 = ALERT_PLUGIN_LABEL
                .append(Component.text(name, NamedTextColor.YELLOW, TextDecoration.BOLD))
                .append(Component.text(" (v" + version + ")", NamedTextColor.GRAY));
        Component line3 = ALERT_ISSUE_LABEL
                .append(Component.text(alertType, NamedTextColor.RED));
        Component line4 = ALERT_IMPACT_LABEL
                .append(Component.text(String.format(Locale.ROOT, "~%.2f ms/tick", msptImpact), NamedTextColor.YELLOW))
                .append(Component.text(" | Server TPS: ", NamedTextColor.GRAY))
                .append(Component.text(
                        String.format(Locale.ROOT, "%.2f", serverTps),
                        serverTps < 18.0 ? NamedTextColor.RED : NamedTextColor.GREEN));
        Component line5 = ALERT_DETAILS_LABEL
                .append(Component.text(reason, NamedTextColor.WHITE));
        Component line6 = ALERT_INSPECT_LABEL
                .append(Component.text(inspectCommand, NamedTextColor.AQUA));
        return ALERT_SEPARATOR.append(Component.newline())
                .append(ALERT_TITLE).append(Component.newline())
                .append(line2).append(Component.newline())
                .append(line3).append(Component.newline())
                .append(line4).append(Component.newline())
                .append(line5).append(Component.newline())
                .append(line6).append(Component.newline())
                .append(ALERT_SEPARATOR);
    }

    @SuppressWarnings("deprecation")
    private static void sendPlayerMessage(Player player, Component message) {
        if (HAS_ADVENTURE_PLAYER_SEND) {
            player.sendMessage(message);
        } else {
            player.sendMessage(AdventureText.legacySection(message));
        }
    }

    static boolean shouldResetSampleWindow(long previousSampleNanos, long nowNanos) {
        return previousSampleNanos == 0L || nowNanos - previousSampleNanos <= 0L;
    }

    @SuppressWarnings("deprecation")
    private static String safeVersion(Plugin target) {
        if (HAS_PLUGIN_META) {
            try {
                String version = target.getPluginMeta().getVersion();
                if (version != null && !version.isBlank()) {
                    return version;
                }
            } catch (RuntimeException | LinkageError ignored) {
            }
        }
        try {
            String version = target.getDescription().getVersion();
            return (version == null || version.isBlank()) ? "?" : version;
        } catch (RuntimeException | LinkageError ignored) {
            return "?";
        }
    }

    private static int readCurrentTick() {
        if (!HAS_GET_CURRENT_TICK) {
            return -1;
        }
        try {
            return Bukkit.getCurrentTick();
        } catch (RuntimeException | LinkageError ignored) {
            return -1;
        }
    }

    private static boolean hasMethod(Class<?> type, String name, Class<?>... params) {
        try {
            type.getMethod(name, params);
            return true;
        } catch (NoSuchMethodException | SecurityException ignored) {
            return false;
        }
    }

    private static boolean detectSpark() {
        try {
            Plugin sparkPlugin = Bukkit.getPluginManager().getPlugin("spark");
            if (sparkPlugin != null && sparkPlugin.isEnabled()) {
                return true;
            }
        } catch (RuntimeException | LinkageError ignored) {
        }
        try {
            Class.forName("me.lucko.spark.api.SparkProvider", false, PluginLagWatcherModule.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError ignored) {
            return false;
        }
    }

    private static double readSparkServerMspt() {
        try {
            Class<?> providerClass = Class.forName("me.lucko.spark.api.SparkProvider");
            Method getMethod = providerClass.getMethod("get");
            Object spark = getMethod.invoke(null);
            if (spark == null) {
                return Double.NaN;
            }
            Object msptStatistic = spark.getClass().getMethod("mspt").invoke(spark);
            if (msptStatistic == null) {
                return Double.NaN;
            }
            Class<?> windowEnum = Class.forName("me.lucko.spark.api.statistic.StatisticWindow$MillisPerTick");
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object window10s = Enum.valueOf((Class<? extends Enum>) windowEnum, "SECONDS_10");
            Object info = msptStatistic.getClass().getMethod("poll", windowEnum).invoke(msptStatistic, window10s);
            if (info == null) {
                return Double.NaN;
            }
            Object meanValue = info.getClass().getMethod("mean").invoke(info);
            return meanValue instanceof Number num ? num.doubleValue() : Double.NaN;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            return Double.NaN;
        }
    }

    public List<PluginProfile> getTopLaggingPlugins() {
        double alertThreshold = msptAlertThreshold;
        List<PluginProfile> profiles = new ArrayList<>(metricsMap.size());
        for (PluginMetrics metrics : metricsMap.values()) {
            Plugin target = metrics.plugin;
            if (target == plugin || !target.isEnabled()) {
                continue;
            }
            double msptImpact = metrics.getEstimatedMspt();
            int listenerCount = metrics.getListenerCount();
            if (msptImpact <= 0.0D && listenerCount <= 0) {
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

    static boolean shouldAllowAlert(ConcurrentMap<AlertKey, Long> timestamps,
                                    String pluginName,
                                    String alertType,
                                    long nowNanos,
                                    long cooldownNanos) {
        AlertKey key = new AlertKey(pluginName, alertType);
        Long lastAlert = timestamps.get(key);
        if (lastAlert != null && nowNanos - lastAlert < cooldownNanos) {
            return false;
        }
        timestamps.put(key, nowNanos);
        return true;
    }

    record AlertKey(String pluginName, String alertType) {
    }

    private record PendingAlert(String consoleMessage, Component playerComponent) {
    }

    private static final class ListenerCounter {
        private int value;
    }

    private static final class TimedEntry {
        private long lastNanos;
        private long lastSeenGeneration;

        private TimedEntry(long lastNanos, long lastSeenGeneration) {
            this.lastNanos = lastNanos;
            this.lastSeenGeneration = lastSeenGeneration;
        }
    }

    private record ListenerSample(long timestampNanos, int count) {
    }

    private record ListenerTrendResult(int netGrowth, int increasingSteps) {
    }

    private static final class PluginMetrics {
        private static final int MAX_TREND_SAMPLES = 32;

        private final Plugin plugin;
        private final AtomicLong timedNanos = new AtomicLong();
        private final Deque<ListenerSample> trendHistory = new ArrayDeque<>(MAX_TREND_SAMPLES);
        private volatile int listenerCount;
        private volatile double estimatedMspt;
        private volatile double activityPercent;
        private long lastTrendSampleNanos = Long.MIN_VALUE;

        private PluginMetrics(Plugin plugin) {
            this.plugin = plugin;
        }

        private void recordTimedListenerNanos(long nanos) {
            timedNanos.addAndGet(nanos);
        }

        private void updateListenerCount(int count) {
            listenerCount = count;
        }

        private void recordListenerTrendSample(long nowNanos, long windowNanos) {
            long minStepNanos = Math.max(5_000_000_000L, windowNanos / 12L);
            if (lastTrendSampleNanos != Long.MIN_VALUE && nowNanos - lastTrendSampleNanos < minStepNanos) {
                return;
            }
            lastTrendSampleNanos = nowNanos;
            while (!trendHistory.isEmpty() && nowNanos - trendHistory.peekFirst().timestampNanos() > windowNanos) {
                trendHistory.pollFirst();
            }
            if (trendHistory.size() >= MAX_TREND_SAMPLES) {
                trendHistory.pollFirst();
            }
            trendHistory.addLast(new ListenerSample(nowNanos, listenerCount));
        }

        private ListenerTrendResult evaluateListenerLeakTrend(long nowNanos,
                                                              long windowNanos,
                                                              int minGrowth,
                                                              int minCount,
                                                              int minIncreasingSteps) {
            if (listenerCount <= minCount || trendHistory.size() < Math.max(2, minIncreasingSteps)) {
                return null;
            }
            ListenerSample oldest = trendHistory.peekFirst();
            if (oldest == null || nowNanos - oldest.timestampNanos() < Math.min(windowNanos / 2L, 30_000_000_000L)) {
                return null;
            }
            int netGrowth = listenerCount - oldest.count();
            if (netGrowth < minGrowth) {
                return null;
            }
            int increasingSteps = 0;
            int prev = oldest.count();
            int index = 0;
            int lastIncreaseIndex = -1;
            for (ListenerSample sample : trendHistory) {
                if (sample.count() > prev) {
                    increasingSteps++;
                    lastIncreaseIndex = index;
                } else if (sample.count() < prev) {
                    increasingSteps = 0;
                }
                prev = sample.count();
                index++;
            }
            if (increasingSteps >= minIncreasingSteps && lastIncreaseIndex >= index - 2) {
                return new ListenerTrendResult(netGrowth, increasingSteps);
            }
            return null;
        }

        private void resetForDisabled() {
            timedNanos.set(0L);
            listenerCount = 0;
            estimatedMspt = 0.0D;
            activityPercent = 0.0D;
            trendHistory.clear();
            lastTrendSampleNanos = Long.MIN_VALUE;
        }

        private int getListenerCount() {
            return listenerCount;
        }

        private void resetTimedSample() {
            timedNanos.set(0L);
        }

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
