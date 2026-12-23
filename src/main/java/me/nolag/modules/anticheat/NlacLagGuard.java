package me.nolag.modules.anticheat;

import org.bukkit.configuration.file.FileConfiguration;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

public final class NlacLagGuard {

    private static final double BASELINE_WEIGHT = 0.10D;
    private static final int WARMUP_SAMPLES = 3;
    private static final int STALL_CONFIRM_SAMPLES = 3;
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
    private int consecutiveStallSamples;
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
                clamp(config.getDouble(root + "tps-drop", 3.0D), 0.5D, 20.0D),
                clamp(config.getDouble(root + "mspt-ratio", 1.6D), 1.05D, 10.0D),
                clamp(config.getDouble(root + "minimum-mspt", 40.0D), 1.0D, 1000.0D),
                millis(config.getLong(root + "stall-duration-ms", 2500L), 250L, 60000L),
                millis(config.getLong(root + "hold-duration-ms", 3000L), 250L, 60000L),
                millis(config.getLong(root + "max-suppression-ms", 15000L), 1000L, 120000L));
        if (!this.config.enabled()) {
            clear();
        }
    }

    private static double clamp(double value, double minimum, double maximum) {
        if (!Double.isFinite(value)) return minimum;
        return Math.max(minimum, Math.min(maximum, value));
    }

    private static long millis(long value, long minimum, long maximum) {
        return TimeUnit.MILLISECONDS.toNanos(Math.max(minimum, Math.min(maximum, value)));
    }

    synchronized void configure(Config config) {
        this.config = config == null ? Config.defaults() : config;
        if (!this.config.enabled()) {
            clear();
        }
    }

    public synchronized void sampleServer(long nowNanos, double tps, double mspt) {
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
            long until = NlacUtils.minNanos(nowNanos + current.holdNanos(),
                    episodeStartNanos + current.maxSuppressNanos());
            extendUnstableWindow(until);
            return;
        }

        episodeStartNanos = Long.MIN_VALUE;
        consecutiveStallSamples = 0;
        if (hasTps) {
            updateBaseline(true, safeTps);
        }
        if (hasMspt) {
            updateBaseline(false, safeMspt);
        }
    }

    public synchronized void sampleStall(long nowNanos, double worstTickMillis) {
        Config current = config;
        if (!current.enabled()) {
            return;
        }
        if (!Double.isFinite(worstTickMillis) || worstTickMillis < current.minMspt()
                || worstTickMillis > SANE_MAX_MSPT) {
            consecutiveStallSamples = 0;
            return;
        }
        if (msptBaselineKnown && worstTickMillis < baselineMspt * current.msptRatio()) {
            consecutiveStallSamples = 0;
            return;
        }
        if (++consecutiveStallSamples < STALL_CONFIRM_SAMPLES) {
            return;
        }

        if (episodeStartNanos == Long.MIN_VALUE) {
            episodeStartNanos = nowNanos;
        }
        if (nowNanos - episodeStartNanos >= current.maxSuppressNanos()) {
            endEpisode(nowNanos);
            consecutiveStallSamples = 0;
            reanchor(false, 0.0D, true, worstTickMillis);
            return;
        }
        long until = NlacUtils.minNanos(nowNanos + current.holdNanos(),
                episodeStartNanos + current.maxSuppressNanos());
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
        suppressedViolations.reset();
        tpsBaselineKnown = false;
        msptBaselineKnown = false;
        tpsWarmupSum = 0.0D;
        msptWarmupSum = 0.0D;
        tpsWarmupCount = 0;
        msptWarmupCount = 0;
        consecutiveStallSamples = 0;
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
        if (sinceLastSample < 0L || sinceLastSample <= current.overdueNanos()) {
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

    record Config(boolean enabled, double tpsDrop, double msptRatio, double minMspt,
                  long stallNanos, long holdNanos, long maxSuppressNanos) {

        static Config defaults() {
            return new Config(true, 3.0D, 1.6D, 40.0D,
                    TimeUnit.MILLISECONDS.toNanos(2_500L),
                    TimeUnit.MILLISECONDS.toNanos(3_000L),
                    TimeUnit.MILLISECONDS.toNanos(15_000L));
        }

        long overdueNanos() {
            return Math.max(TimeUnit.MILLISECONDS.toNanos(1_500L), stallNanos);
        }
    }
}
