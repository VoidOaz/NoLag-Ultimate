package me.nolag.tps;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import me.nolag.NoLag;
import me.nolag.platform.SchedulerAdapter;
import me.nolag.platform.SchedulerAdapter.TaskHandle;
import org.bukkit.Bukkit;
import me.nolag.text.AdventureText;
import net.kyori.adventure.text.Component;
import org.bukkit.World;
import org.bukkit.entity.Player;

public final class TPSMonitor {

    private static final String LOW_TPS_DEFAULT_MESSAGE =
            "&4&lWARNING! &cLow TPS detected (&e%tps%&c).";

    private static final long SPIKE_LOG_COOLDOWN_NANOS = 10_000_000_000L;
    private static final long LOW_TPS_WARNING_COOLDOWN_NANOS = 60_000_000_000L;
    private static final int LOW_TPS_WARNING_REQUIRED_SAMPLES = 2;
    private static final int WORST_TICK_SAMPLES = 20;
    private static final double EXPECTED_TICK_MILLIS = 50.0D;
    private static final double FALLBACK_TPS_ALPHA = 0.45D;
    private static final double NOMINAL_TPS = 20.0D;

    private final NoLag plugin;
    private final AtomicLong lastTickTimestampNanos = new AtomicLong(System.nanoTime());
    private final AtomicLong lastSampleNanos = new AtomicLong(Long.MIN_VALUE);
    private final AtomicLong lastLagSpikeLogNanos = new AtomicLong(Long.MIN_VALUE);
    private final AtomicLong lastLowTpsWarningNanos = new AtomicLong(Long.MIN_VALUE);
    private final AtomicInteger consecutiveLowTpsSamples = new AtomicInteger();
    private final AtomicBoolean nativeTpsWarningLogged = new AtomicBoolean();

    private volatile double currentTPS = Double.NaN;
    private volatile double currentMSPT = Double.NaN;
    private volatile double worstRecentTickMs = Double.NaN;
    private volatile double lagSpikeOverrunMs = 150.0;
    private volatile double tpsThreshold = 16.0;
    private volatile String lowTpsWarningTemplate = LOW_TPS_DEFAULT_MESSAGE;
    private volatile boolean running;
    private boolean fallbackTpsInitialized;

    private TaskHandle trackerTask;

    public TPSMonitor(NoLag plugin) {
        this.plugin = plugin;
    }

    public synchronized void start() {
        stop();
        this.lastTickTimestampNanos.set(System.nanoTime());
        reload();
    }

    public synchronized void reload() {
        loadConfiguration();

        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        if (scheduler == null) {
            plugin.getLogger().warning("[NoLag] TPS monitor is inactive because the scheduler adapter is unavailable.");
            running = false;
            return;
        }
        if (this.trackerTask == null || this.trackerTask.isCancelled()) {
            this.trackerTask = scheduler.runGlobalTimer(this::updateMetrics, 20L, 20L);
        }
        if (this.trackerTask == null || this.trackerTask.isCancelled()) {
            this.trackerTask = null;
            running = false;
            plugin.getLogger().warning("[NoLag] TPS monitor could not schedule its sampling task; "
                    + "TPS/MSPT values stay unavailable instead of reporting a running monitor.");
            return;
        }
        // Lag spikes are detected from the tick-time samples in updateMetrics; a separate 1-tick
        // task doubled the scheduler load for the same data.
        running = true;
    }

    private void loadConfiguration() {
        var cfg = plugin.getConfig();
        double rawSpikeThreshold = cfg.getDouble("settings.lag-spike-overrun-ms",
                cfg.getDouble("settings.lag-spike-threshold-ms", 150.0));
        this.lagSpikeOverrunMs = Double.isFinite(rawSpikeThreshold) && rawSpikeThreshold > 0.0
                ? Math.max(50.0, Math.min(60_000.0, rawSpikeThreshold)) : 0.0;

        double rawTpsThreshold = cfg.getDouble("settings.tps-threshold", 16.0D);
        this.tpsThreshold = Double.isFinite(rawTpsThreshold)
                ? Math.max(1.0D, Math.min(NOMINAL_TPS, rawTpsThreshold)) : 16.0D;

        String template = cfg.getString(
                "messages.low-tps-warning",
                LOW_TPS_DEFAULT_MESSAGE
        );
        this.lowTpsWarningTemplate = (template == null || template.isBlank())
                ? LOW_TPS_DEFAULT_MESSAGE
                : template;
    }

    public synchronized void stop() {
        running = false;
        if (trackerTask != null) {
            trackerTask.cancel();
            trackerTask = null;
        }
        consecutiveLowTpsSamples.set(0);
        lastLagSpikeLogNanos.set(Long.MIN_VALUE);
        lastLowTpsWarningNanos.set(Long.MIN_VALUE);
        lastSampleNanos.set(Long.MIN_VALUE);
        currentTPS = Double.NaN;
        currentMSPT = Double.NaN;
        worstRecentTickMs = Double.NaN;
        fallbackTpsInitialized = false;
    }

    private void updateMetrics() {
        if (!running) {
            return;
        }
        try {
            updateMetricsUnsafe();
        } catch (RuntimeException | LinkageError failure) {
            // A repeating task must never die on a metric or message failure.
            plugin.getLogger().warning("[NoLag] TPS monitor update failed: " + failure);
        }
    }

    private void updateMetricsUnsafe() {
        long now = System.nanoTime();
        long diffNanos = Math.max(0L, now - lastTickTimestampNanos.getAndSet(now));
        double diffMillis = diffNanos / 1_000_000.0;

        boolean updatedTPS = false;
        boolean updatedMSPT = false;

        try {
            double[] tpsArray = Bukkit.getTPS();
            if (tpsArray != null && tpsArray.length > 0 && Double.isFinite(tpsArray[0]) && tpsArray[0] > 0.0) {
                currentTPS = Math.min(NOMINAL_TPS, Math.max(0.0, tpsArray[0]));
                fallbackTpsInitialized = true;
                updatedTPS = true;
            }
        } catch (RuntimeException | LinkageError failure) {
            warnNativeTpsUnavailable(failure);
        }

        try {
            double nativeMspt = Bukkit.getAverageTickTime();
            if (Double.isFinite(nativeMspt) && nativeMspt > 0.0) {
                currentMSPT = Math.max(0.0, nativeMspt);
                updatedMSPT = true;
            }
        } catch (RuntimeException | LinkageError failure) {
            warnNativeTpsUnavailable(failure);
        }

        if (!updatedTPS && diffMillis > 0.0) {
            double calculatedTPS = Math.min(NOMINAL_TPS, Math.max(0.0, 20_000.0 / diffMillis));
            if (!fallbackTpsInitialized) {
                currentTPS = calculatedTPS;
                fallbackTpsInitialized = true;
            } else {
                currentTPS = currentTPS * (1.0D - FALLBACK_TPS_ALPHA) + calculatedTPS * FALLBACK_TPS_ALPHA;
            }
        }

        if (!updatedMSPT) {
            currentMSPT = Double.NaN;
        }

        updateWorstRecentTick();
        checkLagSpike(now);
        lastSampleNanos.set(now);
        checkLowTpsWarning(now);
    }

    private void warnNativeTpsUnavailable(Throwable failure) {
        if (nativeTpsWarningLogged.compareAndSet(false, true)) {
            plugin.getLogger().warning("[NoLag] Native TPS/MSPT API is unavailable; "
                    + "TPS is estimated from the monitor interval. Cause: " + failure);
        }
    }

    private void updateWorstRecentTick() {
        try {
            long[] tickTimes = Bukkit.getTickTimes();
            if (tickTimes == null || tickTimes.length == 0) {
                worstRecentTickMs = Double.NaN;
                return;
            }
            int from = Math.max(0, tickTimes.length - WORST_TICK_SAMPLES);
            long worst = 0L;
            for (int i = from; i < tickTimes.length; i++) {
                if (tickTimes[i] > worst) {
                    worst = tickTimes[i];
                }
            }
            worstRecentTickMs = worst / 1_000_000.0;
        } catch (RuntimeException | LinkageError failure) {
            worstRecentTickMs = Double.NaN;
        }
    }

    /**
     * Logs a spike when the worst tick since the last sample overran its 50 ms budget. The monitor
     * already reads {@code Bukkit.getTickTimes()}, so this needs no extra task.
     */
    private void checkLagSpike(long now) {
        double threshold = lagSpikeOverrunMs;
        double worstTick = worstRecentTickMs;
        if (threshold <= 0.0D || !Double.isFinite(worstTick)) {
            return;
        }
        long overrunMs = computeTickOverrunMillis(worstTick);
        if (overrunMs >= threshold) {
            handleLagSpike(overrunMs, Math.round(worstTick), now);
        }
    }

    private void checkLowTpsWarning(long now) {
        if (plugin.getWorldModule() != null
                && plugin.getWorldModule().shouldSuppressTransientTpsActions()) {
            consecutiveLowTpsSamples.set(0);
            return;
        }

        if (!Double.isFinite(currentTPS) || currentTPS >= tpsThreshold) {
            consecutiveLowTpsSamples.set(0);
            return;
        }

        int samples = consecutiveLowTpsSamples.incrementAndGet();
        long prevWarning = lastLowTpsWarningNanos.get();
        if (samples < LOW_TPS_WARNING_REQUIRED_SAMPLES
                || (prevWarning != Long.MIN_VALUE && now - prevWarning < LOW_TPS_WARNING_COOLDOWN_NANOS)) {
            return;
        }

        try {
            String tpsText = String.format(Locale.ROOT, "%.2f", currentTPS);
            Component message = AdventureText.deserialize(lowTpsWarningTemplate.replace("%tps%", tpsText));
            plugin.getLogger().warning(AdventureText.plain(message));

            SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
            boolean folia = scheduler != null && scheduler.isFolia();
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (player == null) {
                    continue;
                }
                Runnable notifyPlayer = () -> {
                    if (player.isOnline() && (player.isOp() || player.hasPermission("nolag.admin"))) {
                        player.sendMessage(message);
                    }
                };
                if (folia && scheduler != null) {
                    scheduler.runEntity(player, notifyPlayer);
                } else {
                    notifyPlayer.run();
                }
            }
            // The cooldown is consumed only after the warning was built and sent.
            lastLowTpsWarningNanos.compareAndSet(prevWarning, now);
        } catch (RuntimeException | LinkageError failure) {
            plugin.getLogger().warning("[NoLag] Low TPS warning could not be sent: " + failure);
        }
    }

    static long computeTickOverrunMillis(double intervalMillis) {
        if (!Double.isFinite(intervalMillis)) {
            return 0L;
        }
        return Math.max(0L, Math.round(intervalMillis - EXPECTED_TICK_MILLIS));
    }

    private void handleLagSpike(long overrunMs, long intervalMs, long now) {
        long prevSpike = lastLagSpikeLogNanos.get();
        if (prevSpike != Long.MIN_VALUE && now - prevSpike < SPIKE_LOG_COOLDOWN_NANOS) {
            return;
        }
        if (!lastLagSpikeLogNanos.compareAndSet(prevSpike, now)) {
            return;
        }

        plugin.getLogger().warning(String.format(Locale.ROOT,
                "[NoLag] Lag spike: tick overran its 50ms budget by %dms (scheduler interval %dms). Use spark/JFR to inspect the cause off the hot path.",
                overrunMs, intervalMs));
    }

    /**
     * Reads a world entity count. Main or region thread only; the Bukkit API is not thread-safe.
     */
    public static int getEntityCountSafe(World world) {
        if (world == null) return 0;
        try {
            return world.getEntityCount();
        } catch (RuntimeException | LinkageError ignored) {
            try {
                return world.getEntities().size();
            } catch (RuntimeException | LinkageError ignoredAgain) {
                return 0;
            }
        }
    }

    /**
     * Reads a world chunk count. Main or region thread only; the Bukkit API is not thread-safe.
     */
    public static int getLoadedChunkCount(World world) {
        if (world == null) return 0;
        try {
            return world.getChunkCount();
        } catch (RuntimeException | LinkageError ignored) {
            try {
                return world.getLoadedChunks().length;
            } catch (RuntimeException | LinkageError ignoredAgain) {
                return 0;
            }
        }
    }

    public double getTPS() {
        return this.currentTPS;
    }

    public double getMSPT() {
        return this.currentMSPT;
    }

    /**
     * Highest single-tick duration in the last {@value #WORST_TICK_SAMPLES} ticks, in ms.
     * Returns {@code NaN} when the server API is unavailable.
     */
    public double getMaxRecentTickMs() {
        return this.worstRecentTickMs;
    }

    public long getLastTickNanos() {
        return this.lastTickTimestampNanos.get();
    }

    public long getLastSampleNanos() {
        return this.lastSampleNanos.get();
    }

    public boolean isSampleFresh(long nowNanos, long maxAgeNanos) {
        long last = this.lastSampleNanos.get();
        return last != Long.MIN_VALUE && nowNanos - last >= 0L && nowNanos - last < maxAgeNanos;
    }

    public boolean isRunning() {
        return this.running;
    }

    public static MemoryStats getMemoryStats() {
        MemoryMXBean memoryBean = ManagementFactory.getMemoryMXBean();
        MemoryUsage heapUsage = memoryBean.getHeapMemoryUsage();

        long maxBytes = heapUsage.getMax();
        if (maxBytes <= 0) {
            maxBytes = Runtime.getRuntime().maxMemory();
        }
        if (maxBytes <= 0) {
            maxBytes = heapUsage.getCommitted();
        }

        long usedBytes = Math.max(0L, heapUsage.getUsed());
        long maxMb = Math.max(1L, maxBytes / (1024L * 1024L));
        long usedMb = usedBytes / (1024L * 1024L);
        long freeMb = Math.max(0L, (maxBytes - usedBytes) / (1024L * 1024L));
        double usagePercent = maxBytes > 0L
                ? Math.min(100.0D, Math.max(0.0D, ((double) usedBytes / (double) maxBytes) * 100.0D))
                : 0.0D;

        return new MemoryStats(maxMb, usedMb, freeMb, usagePercent);
    }

    public record MemoryStats(long maxMb, long usedMb, long freeMb, double usagePercent) {}
}
