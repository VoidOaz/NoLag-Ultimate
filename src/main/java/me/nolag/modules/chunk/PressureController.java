package me.nolag.modules.chunk;

final class PressureController {

    private static final long UNKNOWN_CYCLE = Long.MIN_VALUE / 2;

    private final PressureSettings settings;
    private int pressureLevel;
    private int healthyStreak;
    private long lastReductionCycle = UNKNOWN_CYCLE;

    PressureController(PressureSettings settings) {
        if (settings == null) {
            throw new IllegalArgumentException("settings cannot be null");
        }
        this.settings = settings;
    }

    PressureSettings settings() {
        return settings;
    }

    int pressureLevel() {
        return pressureLevel;
    }

    int currentViewReduction() {
        if (pressureLevel <= 0) {
            return 0;
        }
        return Math.min(settings.maxViewReduction(),
                (pressureLevel * settings.maxViewReduction() + PressureSettings.MAX_PRESSURE_LEVEL - 1)
                        / PressureSettings.MAX_PRESSURE_LEVEL);
    }

    int currentSimulationReduction() {
        return Math.min(settings.maxSimulationReduction(), pressureLevel);
    }

    int update(double tps, double mspt, long cycle, int onlinePlayers) {
        if (!Double.isFinite(tps)) {
            tps = 20.0D;
        }
        if (!Double.isFinite(mspt) || mspt < 0.0D) {
            mspt = 0.0D;
        }
        if (onlinePlayers <= 0) {
            reset();
            return 0;
        }

        if (mspt >= settings.msptCritical() || tps <= settings.tpsCritical()) {
            raise(2, cycle);
        } else if (mspt >= settings.msptHigh() || tps < settings.tpsHigh()) {
            raise(1, cycle);
        } else if (mspt <= settings.msptRecover() && tps >= settings.tpsRecover()) {
            int nextStreak = healthyStreak + 1;
            if (canRecover(nextStreak, cycle)) {
                int step = nextStreak >= settings.healthyChecksToRecover() * 2 ? 2 : 1;
                pressureLevel = Math.max(0, pressureLevel - step);
                healthyStreak = pressureLevel == 0 ? 0 : nextStreak;
            } else {
                healthyStreak = nextStreak >= settings.healthyChecksToRecover() ? 0 : nextStreak;
            }
        } else if (mspt <= settings.msptStable() && tps >= settings.tpsStable()) {
            int nextStreak = healthyStreak + 1;
            if (canRecover(nextStreak, cycle)) {
                pressureLevel = Math.max(0, pressureLevel - 1);
                healthyStreak = 0;
            } else {
                healthyStreak = nextStreak >= settings.healthyChecksToRecover() ? 0 : nextStreak;
            }
        } else {
            healthyStreak = 0;
        }
        return pressureLevel;
    }

    void reset() {
        pressureLevel = 0;
        healthyStreak = 0;
        lastReductionCycle = UNKNOWN_CYCLE;
    }

    private void raise(int steps, long cycle) {
        int next = Math.min(PressureSettings.MAX_PRESSURE_LEVEL, pressureLevel + Math.max(1, steps));
        if (next != pressureLevel) {
            pressureLevel = next;
            lastReductionCycle = cycle;
        }
        healthyStreak = 0;
    }

    private boolean canRecover(int nextStreak, long cycle) {
        if (nextStreak < settings.healthyChecksToRecover()) {
            return false;
        }
        return cycle - lastReductionCycle >= settings.increaseCooldownCycles();
    }
}
