package me.nolag.modules.anticheat;

import org.bukkit.configuration.file.FileConfiguration;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

public final class NlacLagGuard {

    private static final double BASELINE_WEIGHT = 0.10D;
    private static final int WARMUP_SAMPLES = 3;
    private static final double SANE_MAX_MSPT = 1_000_000.0D;

    private final AtomicLong unstableUntilNanos = new AtomicLong(Long.MIN_VALUE);
    private final AtomicLong lastSampleNanos = new AtomicLong(Long.MIN_VALUE);
    private final LongAdder suppressedViolations = new LongAdder();

    private volatile Config config = Config.defaults();
    private volatile double baselineTps;
    private volatile double baselineMspt;

    private boolean tpsBaselineKnown;
    private boolean msptBaselineKnown;
    private double tpsWarmupSum;
    private double msptWarmupSum;
    private int tpsWarmupCount;
    private int msptWarmupCount;
    private long episodeStartNanos = Long.MIN_VALUE;

    public synchronized void reload(boolean pluginEnabled, FileConfiguration config) {
        if (config == null) {
            Config defaults = Config.defaults();
            this.config = new Config(pluginEnabled, defaults.tpsDrop(), defaults.msptRatio(),
                    defaults.minMspt(), defaults.stallNanos(), defaults.holdNanos(), defaults.maxSuppressNanos());
            if (!pluginEnabled) {
                clear();
            }
            return;
        }
        String root = "anticheat.stability.";
        this.config = new Config(
                pluginEnabled && config.getBoolean(root + "enabled", true),
                clamp(config.getDouble(root + "tps-drop", 3.0D), 0.5D, 15.0D),
                clamp(config.getDouble(root + "mspt-ratio", 1.6D), 1.1D, 10.0D),
                clamp(config.getDouble(root + "min-mspt", 40.0D), 5.0D, 5_000.0D),
                millis(config.getInt(root + "stall-ms", 2_500), 250, 60_000),
                millis(config.getInt(root + "hold-ms", 3_000), 250, 60_000),
                millis(config.getInt(root + "max-suppress-ms", 15_000), 1_000, 300_000));
        if (!this.config.enabled()) {
            clear();
        }
    }

    void configure(Config config) {
        this.config = config == null ? Config.defaults() : config;
        if (!this.config.enabled()) {
            clear();
        }
    }

    public void sampleServer(long nowNanos, double tps, double mspt) {
        Config current = config;
        if (!current.enabled()) {
            return;
        }

        boolean hasTps = Double.isFinite(tps) && tps >= 0.0D;
        boolean hasMspt = Double.isFinite(mspt) && mspt >= 0.0D && mspt <= SANE_MAX_MSPT;
        double safeTps = hasTps ? Math.min(20.0D, tps) : 0.0D;
        double safeMspt = hasMspt ? mspt : 0.0D;

        long previous = lastSampleNanos.getAndSet(nowNanos);
        boolean firstSample = previous == Long.MIN_VALUE;
        boolean stalled = !firstSample && nowNanos - previous > current.stallNanos();

        boolean degraded = !stalled && (
                (hasTps && tpsBaselineKnown && baselineTps - safeTps >= current.tpsDrop())
                        || (hasMspt && msptBaselineKnown && safeMspt >= current.minMspt()
                        && safeMspt >= baselineMspt * current.msptRatio()));

        if (stalled || degraded) {
            if (episodeStartNanos == Long.MIN_VALUE) {
                episodeStartNanos = nowNanos;
            }
            if (nowNanos - episodeStartNanos >= current.maxSuppressNanos()) {
                endEpisode(nowNanos);
                reanchor(hasTps, safeTps, hasMspt, safeMspt);
                return;
            }
            long until = Math.min(nowNanos + current.holdNanos(), episodeStartNanos + current.maxSuppressNanos());
            extendUnstableWindow(until);
            return;
        }

        episodeStartNanos = Long.MIN_VALUE;
        if (hasTps) {
            updateBaseline(true, safeTps);
        }
        if (hasMspt) {
            updateBaseline(false, safeMspt);
        }
    }

    /**
     * Marks the stability window unstable when a recent single tick ran far beyond the budget.
     * This bypasses the 1-minute TPS average and the 100-tick MSPT average, so short freezes
     * are visible. Baselines are not touched.
     */
    public void sampleStall(long nowNanos, double worstTickMillis) {
        Config current = config;
        if (!current.enabled()) {
            return;
        }
        if (!Double.isFinite(worstTickMillis) || worstTickMillis < current.minMspt()) {
            return;
        }
        if (msptBaselineKnown && worstTickMillis < baselineMspt * current.msptRatio()) {
            return;
        }

        if (episodeStartNanos == Long.MIN_VALUE) {
            episodeStartNanos = nowNanos;
        }
        if (nowNanos - episodeStartNanos >= current.maxSuppressNanos()) {
            endEpisode(nowNanos);
            return;
        }
        long until = Math.min(nowNanos + current.holdNanos(), episodeStartNanos + current.maxSuppressNanos());
        extendUnstableWindow(until);
    }

    public boolean shouldSuppress(long nowNanos) {
        Config current = config;
        if (!current.enabled() || !isUnstable(nowNanos, current)) {
            return false;
        }
        suppressedViolations.increment();
        return true;
    }

    public boolean isUnstable(long nowNanos) {
        Config current = config;
        return current.enabled() && isUnstable(nowNanos, current);
    }

    public double getBaselineTps() {
        return baselineTps;
    }

    public double getBaselineMspt() {
        return baselineMspt;
    }

    public long getSuppressedViolationCount() {
        return suppressedViolations.sum();
    }

    public synchronized void clear() {
        unstableUntilNanos.set(Long.MIN_VALUE);
        lastSampleNanos.set(Long.MIN_VALUE);
        tpsBaselineKnown = false;
        msptBaselineKnown = false;
        tpsWarmupSum = 0.0D;
        msptWarmupSum = 0.0D;
        tpsWarmupCount = 0;
        msptWarmupCount = 0;
        episodeStartNanos = Long.MIN_VALUE;
        baselineTps = 0.0D;
        baselineMspt = 0.0D;
    }

    private boolean isUnstable(long nowNanos, Config current) {
        long until = unstableUntilNanos.get();
        if (until != Long.MIN_VALUE && nowNanos - until < 0L) {
            return true;
        }
        long last = lastSampleNanos.get();
        if (last == Long.MIN_VALUE) {
            return false;
        }
        long sinceLastSample = nowNanos - last;
        if (sinceLastSample <= current.overdueNanos()) {
            return false;
        }
        return sinceLastSample <= current.maxSuppressNanos();
    }

    private void endEpisode(long nowNanos) {
        episodeStartNanos = Long.MIN_VALUE;
        unstableUntilNanos.set(nowNanos);
    }

    private void reanchor(boolean hasTps, double tps, boolean hasMspt, double mspt) {
        if (hasTps) {
            baselineTps = tps;
            tpsBaselineKnown = true;
        }
        if (hasMspt) {
            baselineMspt = mspt;
            msptBaselineKnown = true;
        }
    }

    private void updateBaseline(boolean tpsDimension, double value) {
        if (tpsDimension) {
            if (!tpsBaselineKnown) {
                tpsWarmupSum += value;
                if (++tpsWarmupCount >= WARMUP_SAMPLES) {
                    baselineTps = tpsWarmupSum / tpsWarmupCount;
                    tpsBaselineKnown = true;
                }
                return;
            }
            baselineTps = baselineTps + (value - baselineTps) * BASELINE_WEIGHT;
            return;
        }
        if (!msptBaselineKnown) {
            msptWarmupSum += value;
            if (++msptWarmupCount >= WARMUP_SAMPLES) {
                baselineMspt = msptWarmupSum / msptWarmupCount;
                msptBaselineKnown = true;
            }
            return;
        }
        baselineMspt = baselineMspt + (value - baselineMspt) * BASELINE_WEIGHT;
    }

    private void extendUnstableWindow(long untilNanos) {
        unstableUntilNanos.updateAndGet(current -> {
            if (current == Long.MIN_VALUE) {
                return untilNanos;
            }
            return current - untilNanos >= 0L ? current : untilNanos;
        });
    }

    private static long millis(int value, int minimum, int maximum) {
        int clamped = Math.max(minimum, Math.min(maximum, value));
        return TimeUnit.MILLISECONDS.toNanos(clamped);
    }

    private static double clamp(double value, double minimum, double maximum) {
        return Double.isFinite(value) ? Math.max(minimum, Math.min(maximum, value)) : minimum;
    }

    record Config(boolean enabled, double tpsDrop, double msptRatio, double minMspt,
                  long stallNanos, long holdNanos, long maxSuppressNanos) {

        static Config defaults() {
            return new Config(true, 3.0D, 1.6D, 40.0D,
                    TimeUnit.MILLISECONDS.toNanos(2_500L),
                    TimeUnit.MILLISECONDS.toNanos(3_000L),
                    TimeUnit.MILLISECONDS.toNanos(15_000L));
        }

        long overdueNanos() {
            return Math.max(TimeUnit.MILLISECONDS.toNanos(250L), stallNanos / 2L);
        }
    }
}
