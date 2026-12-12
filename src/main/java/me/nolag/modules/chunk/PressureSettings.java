package me.nolag.modules.chunk;

import org.bukkit.configuration.file.FileConfiguration;

record PressureSettings(
        boolean enabled,
        boolean enablePrefetch,
        long controlIntervalTicks,
        int reclaimAfterCycles,
        int increaseCooldownCycles,
        int healthyChecksToRecover,
        int maxViewReduction,
        int maxSimulationReduction,
        double msptCritical,
        double msptHigh,
        double msptRecover,
        double msptStable,
        double tpsCritical,
        double tpsHigh,
        double tpsRecover,
        double tpsStable,
        double prefetchMinTps,
        long prefetchCooldownMillis
) {
    static final int MAX_PRESSURE_LEVEL = 8;
    static final long MIN_CONTROL_INTERVAL_TICKS = 5L;

    static final boolean DEFAULT_ENABLED = true;
    static final boolean DEFAULT_ENABLE_PREFETCH = false;
    static final long DEFAULT_CONTROL_INTERVAL_TICKS = 100L;
    static final int DEFAULT_RECLAIM_AFTER_CYCLES = 12;
    static final int DEFAULT_INCREASE_COOLDOWN_CYCLES = 3;
    static final int DEFAULT_HEALTHY_CHECKS_TO_RECOVER = 2;
    static final int DEFAULT_MAX_VIEW_REDUCTION = 6;
    static final int DEFAULT_MAX_SIMULATION_REDUCTION = 8;
    static final double DEFAULT_MSPT_CRITICAL = 65.0D;
    static final double DEFAULT_MSPT_HIGH = 40.0D;
    static final double DEFAULT_MSPT_RECOVER = 25.0D;
    static final double DEFAULT_MSPT_STABLE = 32.0D;
    static final double DEFAULT_TPS_CRITICAL = 12.0D;
    static final double DEFAULT_TPS_HIGH = 18.0D;
    static final double DEFAULT_TPS_RECOVER = 19.5D;
    static final double DEFAULT_TPS_STABLE = 19.0D;
    static final double DEFAULT_PREFETCH_MIN_TPS = 17.0D;
    static final long DEFAULT_PREFETCH_COOLDOWN_MILLIS = 300L;

    static PressureSettings defaults() {
        return new PressureSettings(
                DEFAULT_ENABLED,
                DEFAULT_ENABLE_PREFETCH,
                DEFAULT_CONTROL_INTERVAL_TICKS,
                DEFAULT_RECLAIM_AFTER_CYCLES,
                DEFAULT_INCREASE_COOLDOWN_CYCLES,
                DEFAULT_HEALTHY_CHECKS_TO_RECOVER,
                DEFAULT_MAX_VIEW_REDUCTION,
                DEFAULT_MAX_SIMULATION_REDUCTION,
                DEFAULT_MSPT_CRITICAL,
                DEFAULT_MSPT_HIGH,
                DEFAULT_MSPT_RECOVER,
                DEFAULT_MSPT_STABLE,
                DEFAULT_TPS_CRITICAL,
                DEFAULT_TPS_HIGH,
                DEFAULT_TPS_RECOVER,
                DEFAULT_TPS_STABLE,
                DEFAULT_PREFETCH_MIN_TPS,
                DEFAULT_PREFETCH_COOLDOWN_MILLIS
        );
    }

    static PressureSettings load(FileConfiguration config) {
        if (config == null) {
            return defaults();
        }
        return new PressureSettings(
                config.getBoolean("chunk-optimizer.enabled", DEFAULT_ENABLED),
                config.getBoolean("chunk-optimizer.enable-prefetch", DEFAULT_ENABLE_PREFETCH),
                Math.max(MIN_CONTROL_INTERVAL_TICKS,
                        positiveLong(config, "chunk-optimizer.control-interval-ticks", DEFAULT_CONTROL_INTERVAL_TICKS)),
                Math.max(0, config.getInt("chunk-optimizer.reclaim-after-cycles", DEFAULT_RECLAIM_AFTER_CYCLES)),
                Math.max(0, config.getInt("chunk-optimizer.increase-cooldown-cycles", DEFAULT_INCREASE_COOLDOWN_CYCLES)),
                Math.max(1, Math.min(MAX_PRESSURE_LEVEL,
                        config.getInt("chunk-optimizer.healthy-checks-to-recover", DEFAULT_HEALTHY_CHECKS_TO_RECOVER))),
                Math.max(0, Math.min(MAX_PRESSURE_LEVEL,
                        config.getInt("chunk-optimizer.max-view-reduction", DEFAULT_MAX_VIEW_REDUCTION))),
                Math.max(0, Math.min(MAX_PRESSURE_LEVEL,
                        config.getInt("chunk-optimizer.max-simulation-reduction", DEFAULT_MAX_SIMULATION_REDUCTION))),
                config.getDouble("chunk-optimizer.thresholds.mspt-critical", DEFAULT_MSPT_CRITICAL),
                config.getDouble("chunk-optimizer.thresholds.mspt-high", DEFAULT_MSPT_HIGH),
                config.getDouble("chunk-optimizer.thresholds.mspt-recover", DEFAULT_MSPT_RECOVER),
                config.getDouble("chunk-optimizer.thresholds.mspt-stable", DEFAULT_MSPT_STABLE),
                config.getDouble("chunk-optimizer.thresholds.tps-critical", DEFAULT_TPS_CRITICAL),
                config.getDouble("chunk-optimizer.thresholds.tps-high", DEFAULT_TPS_HIGH),
                config.getDouble("chunk-optimizer.thresholds.tps-recover", DEFAULT_TPS_RECOVER),
                config.getDouble("chunk-optimizer.thresholds.tps-stable", DEFAULT_TPS_STABLE),
                config.getDouble("chunk-optimizer.prefetch-min-tps", DEFAULT_PREFETCH_MIN_TPS),
                positiveLong(config, "chunk-optimizer.prefetch-cooldown-milliseconds", DEFAULT_PREFETCH_COOLDOWN_MILLIS)
        );
    }

    private static long positiveLong(FileConfiguration config, String key, long fallback) {
        return Math.max(1L, config.getLong(key, fallback));
    }
}
