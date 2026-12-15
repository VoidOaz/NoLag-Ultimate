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
import java.util.concurrent.atomic.AtomicInteger;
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

    private static final int SNAPSHOT_EMPTY = 0;
    private static final int SNAPSHOT_BUILDING = 1;
    private static final int SNAPSHOT_CACHED = 2;

    private record CachedSnapshot(boolean enabled, Map<String, SystemSample> samples) { }

    private final NoLag plugin;
    private final Map<String, CategoryStats> categoryStats = new ConcurrentHashMap<>();
    private final List<String> orderedCategories = new CopyOnWriteArrayList<>(ORDER);
    private final AtomicInteger snapshotState = new AtomicInteger(SNAPSHOT_EMPTY);
    private final Object snapshotLock = new Object();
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
        invalidateSnapshot();
    }

    private void invalidateSnapshot() {
        cachedSnapshot = null;
        if (snapshotState.get() != SNAPSHOT_EMPTY) {
            snapshotState.set(SNAPSHOT_EMPTY);
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isRunning() {
        return enabled && sampleTask != null && !sampleTask.isCancelled();
    }

    public void resetTotals() {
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
        if (snapshotState.get() != SNAPSHOT_EMPTY) {
            snapshotState.set(SNAPSHOT_EMPTY);
            cachedSnapshot = null;
        }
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
        CachedSnapshot cached = cachedSnapshot;
        if (cached != null && snapshotState.get() == SNAPSHOT_CACHED && cached.enabled() == currentEnabled) {
            return cached.samples();
        }

        synchronized (snapshotLock) {
            currentEnabled = enabled;
            cached = cachedSnapshot;
            if (cached != null && snapshotState.get() == SNAPSHOT_CACHED && cached.enabled() == currentEnabled) {
                return cached.samples();
            }

            snapshotState.set(SNAPSHOT_BUILDING);
            Map<String, SystemSample> result = new LinkedHashMap<>(orderedCategories.size());
            for (String key : orderedCategories) {
                CategoryStats stats = categoryStats.get(key);
                if (stats == null) {
                    continue;
                }
                result.put(key, stats.snapshot(currentEnabled));
            }

            Map<String, SystemSample> unmodifiable = Collections.unmodifiableMap(result);
            if (enabled == currentEnabled && snapshotState.compareAndSet(SNAPSHOT_BUILDING, SNAPSHOT_CACHED)) {
                cachedSnapshot = new CachedSnapshot(currentEnabled, unmodifiable);
            }
            return unmodifiable;
        }
    }

    public void flushWindow() {
        boolean changed = false;
        double periodTicks = (double) FLUSH_PERIOD_TICKS;
        for (CategoryStats stats : categoryStats.values()) {
            if (stats.rollWindow(periodTicks, EXPECTED_TICK_MILLIS)) {
                changed = true;
            }
        }
        if (changed) {
            invalidateSnapshot();
        }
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
        private volatile boolean sampleDirty = true;
        private volatile SystemSample cachedSample;
        private volatile boolean cachedSampleEnabled = true;

        CategoryStats(String categoryName) {
            this.categoryName = categoryName;
        }

        void record(long elapsedNanos, int calls) {
            totalNanos.add(elapsedNanos);
            totalCalls.add(calls);
            windowNanos.add(elapsedNanos);
            if (!sampleDirty) {
                sampleDirty = true;
            }
        }

        boolean rollWindow(double ticks, double tickDurationMs) {
            long nanos = windowNanos.sumThenReset();
            double previousMspt = smoothedMspt;
            double previousDuration = lastTickDurationMs;
            if (nanos == 0L && previousMspt == 0.0D && previousDuration == tickDurationMs) {
                return false;
            }

            lastTickDurationMs = tickDurationMs;
            double currentMspt = (nanos / 1_000_000.0D) / ticks;

            if (previousMspt == 0.0D) {
                smoothedMspt = currentMspt;
            } else {
                double next = (previousMspt * 0.65D) + (currentMspt * 0.35D);
                smoothedMspt = (currentMspt == 0.0D && next < 0.0005D) ? 0.0D : next;
            }
            sampleDirty = true;
            return true;
        }

        void resetWindow() {
            windowNanos.reset();
            lastTickDurationMs = 50.0D;
            smoothedMspt = 0.0D;
            sampleDirty = true;
        }

        void resetTotals() {
            totalNanos.reset();
            totalCalls.reset();
            resetWindow();
        }

        SystemSample snapshot(boolean active) {
            SystemSample currentCached = cachedSample;
            if (currentCached != null && !sampleDirty && cachedSampleEnabled == active) {
                return currentCached;
            }
            sampleDirty = false;
            long calls = totalCalls.sum();

            double totalMs = totalNanos.sum() / 1_000_000.0D;
            double averageMs = calls > 0 ? totalMs / calls : 0.0D;

            double mspt = 0.0D;
            double activity = 0.0D;
            if (active) {
                double tickBudgetMs = Double.isFinite(lastTickDurationMs) && lastTickDurationMs > 0.0D
                        ? Math.max(1.0D, lastTickDurationMs)
                        : 50.0D;
                mspt = Double.isFinite(smoothedMspt) && smoothedMspt > 0.0D ? smoothedMspt : 0.0D;
                activity = Math.min(
                        100.0D,
                        Math.max(
                                0.0D,
                                100.0D * mspt / tickBudgetMs
                        )
                );
            }

            SystemSample rebuilt = new SystemSample(
                    categoryName,
                    calls,
                    averageMs,
                    totalMs,
                    mspt,
                    activity
            );
            cachedSampleEnabled = active;
            cachedSample = rebuilt;
            return rebuilt;
        }
    }
}
