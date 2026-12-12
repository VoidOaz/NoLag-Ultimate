package me.nolag.performance;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

import me.nolag.NoLag;
import me.nolag.platform.SchedulerAdapter.TaskHandle;

public final class PerformanceImpactAnalyzer {

    public static final String CHUNK = "Chunk";
    public static final String CHUNK_GENERATION = "Chunk Generation";
    public static final String ENTITIES = "Entities";
    public static final String REDSTONE = "Redstone";
    public static final String PHYSICS = "Physics";
    public static final String FLUID = "Fluid";
    public static final String TNT = "TNT";
    public static final String NETWORK = "Network";
    public static final String CLEANUP = "Cleanup";
    public static final String CULLING = "Culling";
    public static final String MEMORY = "Memory";
    public static final String OTHER = "Other";

    private static final List<String> ORDER = List.of(
            CHUNK,
            CHUNK_GENERATION,
            ENTITIES,
            REDSTONE,
            PHYSICS,
            FLUID,
            TNT,
            NETWORK,
            CULLING,
            CLEANUP,
            MEMORY,
            OTHER
    );

    private static final Set<String> KNOWN_CATEGORIES = Set.copyOf(ORDER);
    private static final Map<String, String> ALIASES = buildAliases();
    private static final int MAX_CATEGORIES = 32;
    private static final long FLUSH_PERIOD_TICKS = 20L;
    private static final double EXPECTED_TICK_MILLIS = 50.0D;
    private static final long SANE_MAX_RECORD_NANOS = 5_000_000_000L;
    private static final Timing DISABLED_TIMING = new Timing(null, 0L, null);

    private record CachedSnapshot(long version, boolean enabled, Map<String, SystemSample> samples) { }

    private final NoLag plugin;
    private final Map<String, CategoryStats> categoryStats = new ConcurrentHashMap<>();
    private final List<String> orderedCategories = new CopyOnWriteArrayList<>(ORDER);
    private final AtomicLong lastFlushNano = new AtomicLong(System.nanoTime());
    private final LongAdder mutationVersion = new LongAdder();
    private final AtomicBoolean schedulerWarningLogged = new AtomicBoolean();

    private volatile CachedSnapshot cachedSnapshot;
    private TaskHandle sampleTask;
    private volatile boolean enabled = true;

    public PerformanceImpactAnalyzer(NoLag plugin) {
        this.plugin = plugin;

        for (String category : ORDER) {
            categoryStats.put(category, new CategoryStats(category));
        }

        reload();
    }

    PerformanceImpactAnalyzer() {
        this.plugin = null;

        for (String category : ORDER) {
            categoryStats.put(category, new CategoryStats(category));
        }
    }

    public synchronized void start() {
        stop();
        reload();
    }

    public synchronized void reload() {
        if (plugin == null) {
            return;
        }

        boolean configuredEnabled = plugin.getConfig()
                .getBoolean("features.performance-analyzer.enabled", true);
        applyConfiguredEnabled(configuredEnabled);
    }

    synchronized void applyConfiguredEnabled(boolean configuredEnabled) {
        enabled = configuredEnabled;
        invalidateSnapshot();

        if (!enabled) {
            stopTask();
            return;
        }
        if (plugin == null) {
            return;
        }

        var scheduler = plugin.getSchedulerAdapter();
        if (scheduler == null) {
            failClosed("no scheduler adapter is available");
            return;
        }
        if (sampleTask != null && !sampleTask.isCancelled()) {
            return;
        }

        lastFlushNano.set(System.nanoTime());
        sampleTask = scheduler.runGlobalTimer(this::flushWindow, FLUSH_PERIOD_TICKS, FLUSH_PERIOD_TICKS);
        if (sampleTask == null || sampleTask.isCancelled()) {
            failClosed("the scheduler refused the sampling task");
        }
    }

    private void failClosed(String reason) {
        enabled = false;
        sampleTask = null;
        if (schedulerWarningLogged.compareAndSet(false, true) && plugin != null) {
            plugin.getLogger().warning("[NoLag] Performance analyzer disabled: " + reason
                    + ". Impact statistics stay frozen until the next successful reload.");
        }
    }

    public synchronized void stop() {
        enabled = false;
        stopTask();
    }

    private void stopTask() {
        if (sampleTask != null) {
            sampleTask.cancel();
            sampleTask = null;
        }
        for (CategoryStats stats : categoryStats.values()) {
            stats.resetWindow();
        }
        lastFlushNano.set(System.nanoTime());
        invalidateSnapshot();
    }

    private void invalidateSnapshot() {
        mutationVersion.increment();
        cachedSnapshot = null;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isRunning() {
        return enabled && sampleTask != null && !sampleTask.isCancelled();
    }

    public void resetTotals() {
        lastFlushNano.set(System.nanoTime());
        for (CategoryStats stats : categoryStats.values()) {
            stats.resetTotals();
        }
        invalidateSnapshot();
    }

    public void record(String categoryKey, long elapsedNanos) {
        record(categoryKey, elapsedNanos, 1);
    }

    public void record(String categoryKey, long elapsedNanos, int callCount) {
        if (!enabled || elapsedNanos < 0L || callCount <= 0) {
            return;
        }

        String key = normalize(categoryKey);
        CategoryStats stats = categoryStats.get(key);
        if (stats == null) {
            stats = resolveStats(key);
        }

        stats.record(Math.min(elapsedNanos, SANE_MAX_RECORD_NANOS), callCount);
        mutationVersion.increment();
    }

    private CategoryStats resolveStats(String key) {
        synchronized (categoryStats) {
            CategoryStats existing = categoryStats.get(key);
            if (existing != null) {
                return existing;
            }
            if (!KNOWN_CATEGORIES.contains(key) && categoryStats.size() >= MAX_CATEGORIES) {
                CategoryStats other = categoryStats.get(OTHER);
                if (other != null) {
                    return other;
                }
                key = OTHER;
            }
            CategoryStats created = new CategoryStats(key);
            categoryStats.put(key, created);
            if (!orderedCategories.contains(key)) {
                orderedCategories.add(key);
            }
            return created;
        }
    }

    public Timing startTiming(String category) {
        if (!enabled) {
            return DISABLED_TIMING;
        }
        return new Timing(category, System.nanoTime(), this);
    }

    public Map<String, SystemSample> snapshot() {
        boolean currentEnabled = enabled;
        long versionBefore = mutationVersion.sum();
        CachedSnapshot cached = cachedSnapshot;
        if (cached != null && cached.version() == versionBefore && cached.enabled() == currentEnabled) {
            return cached.samples();
        }

        Map<String, SystemSample> result = new LinkedHashMap<>(orderedCategories.size());
        for (String key : orderedCategories) {
            CategoryStats stats = categoryStats.get(key);
            if (stats == null) {
                continue;
            }
            SystemSample sample = stats.snapshot();
            if (!currentEnabled) {
                sample = new SystemSample(sample.category(), sample.calls(),
                        sample.averageMs(), sample.totalMs(), 0.0D, 0.0D);
            }
            result.put(key, sample);
        }

        Map<String, SystemSample> unmodifiable = Collections.unmodifiableMap(result);
        if (mutationVersion.sum() == versionBefore && enabled == currentEnabled) {
            cachedSnapshot = new CachedSnapshot(versionBefore, currentEnabled, unmodifiable);
        }
        return unmodifiable;
    }

    public void flushWindow() {
        long now = System.nanoTime();
        long last = lastFlushNano.getAndSet(now);
        long elapsedNanos = Math.max(0L, now - last);
        double elapsedMs = elapsedNanos / 1_000_000.0D;

        double actualTicks = Math.max(1.0D, elapsedMs / EXPECTED_TICK_MILLIS);
        for (CategoryStats stats : categoryStats.values()) {
            stats.rollWindow(actualTicks, EXPECTED_TICK_MILLIS);
        }
        invalidateSnapshot();
    }

    private static Map<String, String> buildAliases() {
        Map<String, String> map = new HashMap<>();
        for (String category : ORDER) {
            map.put(category.toLowerCase(Locale.ROOT), category);
        }
        map.put("chunknative", CHUNK);
        map.put("chunk-generation", CHUNK_GENERATION);
        map.put("entity", ENTITIES);
        map.put("entityai", ENTITIES);
        map.put("mobai", ENTITIES);
        map.put("netty", NETWORK);
        map.put("packet", NETWORK);
        map.put("entityculling", CULLING);
        map.put("entity-culling", CULLING);
        map.put("ram", MEMORY);
        map.put("ramfixer", MEMORY);
        return Map.copyOf(map);
    }

    private static String normalize(String categoryKey) {
        if (categoryKey == null || categoryKey.isBlank()) {
            return OTHER;
        }
        if (KNOWN_CATEGORIES.contains(categoryKey)) {
            return categoryKey;
        }
        String key = categoryKey.trim().toLowerCase(Locale.ROOT);
        String canonical = ALIASES.get(key);
        return canonical != null ? canonical : key;
    }

    public record Timing(
            String category,
            long startNanos,
            PerformanceImpactAnalyzer analyzer
    ) implements AutoCloseable {

        public Timing(String category, PerformanceImpactAnalyzer analyzer) {
            this(category, System.nanoTime(), analyzer);
        }

        @Override
        public void close() {
            if (analyzer != null && analyzer.isEnabled()) {
                analyzer.record(category, System.nanoTime() - startNanos);
            }
        }
    }

    public record SystemSample(
            String category,
            long calls,
            double averageMs,
            double totalMs,
            double estimatedMspt,
            double activityIndex
    ) {}

    private static final class CategoryStats {

        private final String categoryName;

        private final LongAdder totalNanos = new LongAdder();
        private final LongAdder totalCalls = new LongAdder();

        private final LongAdder windowNanos = new LongAdder();

        private volatile double smoothedMspt;
        private volatile double lastTickDurationMs = 50.0D;

        CategoryStats(String categoryName) {
            this.categoryName = categoryName;
        }

        void record(long elapsedNanos, int calls) {
            totalNanos.add(elapsedNanos);
            totalCalls.add(calls);

            windowNanos.add(elapsedNanos);
        }

        void rollWindow(double ticks, double tickDurationMs) {
            long nanos = windowNanos.sumThenReset();

            lastTickDurationMs = tickDurationMs;

            double currentMspt = (nanos / 1_000_000.0D) / ticks;

            if (smoothedMspt == 0.0D) {
                smoothedMspt = currentMspt;
            } else {
                double next = (smoothedMspt * 0.65D) + (currentMspt * 0.35D);
                smoothedMspt = (currentMspt == 0.0D && next < 0.0005D) ? 0.0D : next;
            }
        }

        void resetWindow() {
            windowNanos.reset();
            lastTickDurationMs = 50.0D;
            smoothedMspt = 0.0D;
        }

        void resetTotals() {
            totalNanos.reset();
            totalCalls.reset();
            resetWindow();
        }

        SystemSample snapshot() {
            long calls = totalCalls.sum();

            double totalMs = totalNanos.sum() / 1_000_000.0D;
            double averageMs = calls > 0 ? totalMs / calls : 0.0D;

            double tickBudgetMs = Double.isFinite(lastTickDurationMs) && lastTickDurationMs > 0.0D
                    ? Math.max(1.0D, lastTickDurationMs)
                    : 50.0D;
            double mspt = Double.isFinite(smoothedMspt) && smoothedMspt > 0.0D ? smoothedMspt : 0.0D;
            double activity = Math.min(
                    100.0D,
                    Math.max(
                            0.0D,
                            100.0D * mspt / tickBudgetMs
                    )
            );

            return new SystemSample(
                    categoryName,
                    calls,
                    averageMs,
                    totalMs,
                    mspt,
                    activity
            );
        }
    }
}
