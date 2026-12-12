package me.nolag.modules.anticheat;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NlacLagGuardTest {

    private static final long SECOND = TimeUnit.SECONDS.toNanos(1L);
    private static final long T0 = 1_000_000_000L;

    private static NlacLagGuard guard() {
        NlacLagGuard guard = new NlacLagGuard();
        guard.configure(new NlacLagGuard.Config(true, 3.0D, 1.6D, 40.0D,
                TimeUnit.MILLISECONDS.toNanos(2_500L),
                TimeUnit.MILLISECONDS.toNanos(3_000L),
                TimeUnit.SECONDS.toNanos(15L)));
        return guard;
    }

    private static long warm(NlacLagGuard guard) {
        long now = T0;
        for (int i = 0; i < 3; i++) {
            now += SECOND;
            guard.sampleServer(now, 20.0D, 10.0D);
        }
        return now;
    }

    @Test
    void aFrozenMainThreadIsDetectedFromThePacketSide() {
        NlacLagGuard guard = guard();
        long lastSample = warm(guard);

        assertFalse(guard.shouldSuppress(lastSample + 200_000_000L),
                "sampler on schedule: nothing to suppress");
        assertTrue(guard.shouldSuppress(lastSample + 4 * SECOND),
                "sampler overdue means the main thread is frozen right now");
        assertFalse(guard.shouldSuppress(lastSample + 40 * SECOND),
                "a permanently dead sampler must not suppress checks forever");
    }

    @Test
    void unreadableTpsNeverBecomesHealthyNorPoisonsTheBaseline() {
        NlacLagGuard guard = guard();
        long now = T0;
        for (int i = 0; i < 3; i++) {
            now += SECOND;
            guard.sampleServer(now, Double.NaN, 10.0D);
        }
        assertFalse(guard.isUnstable(now + SECOND), "no TPS reading cannot trigger suppression");

        for (int i = 0; i < 5; i++) {
            now += SECOND;
            guard.sampleServer(now, 20.0D, 10.0D);
        }
        now += SECOND;
        guard.sampleServer(now, 5.0D, 10.0D);
        assertTrue(guard.isUnstable(now), "real TPS is compared against real TPS");
    }

    @Test
    void aLongLagEpisodeReEnablesChecksAtTheCap() {
        NlacLagGuard guard = guard();
        long now = warm(guard);

        boolean suppressedForTheWholeEpisode = true;
        for (int i = 1; i <= 40; i++) {
            now += SECOND;
            guard.sampleServer(now, 6.0D, 90.0D);
            if (i == 10) {
                assertTrue(guard.isUnstable(now), "inside the cap the lag is still suppressed");
            }
            if (i >= 20) {
                suppressedForTheWholeEpisode &= guard.isUnstable(now);
            }
        }
        assertFalse(suppressedForTheWholeEpisode, "a 40s lag must not suppress checks for 40s");

        now += SECOND;
        guard.sampleServer(now, 2.0D, 150.0D);
        assertTrue(guard.isUnstable(now), "a further drop is a new episode after the re-anchor");
    }

    @Test
    void aColdStartOnAnAlreadySlowServerDoesNotMuteChecks() {
        NlacLagGuard guard = guard();
        long now = T0;
        for (int i = 0; i < 30; i++) {
            now += SECOND;
            guard.sampleServer(now, 15.0D, 45.0D);
        }
        assertFalse(guard.isUnstable(now), "a steady 15 TPS server is checked, not silenced");
    }

    @Test
    void minorSamplerJitterDoesNotSuppressChecks() {
        NlacLagGuard guard = new NlacLagGuard();
        guard.configure(new NlacLagGuard.Config(true, 3.0D, 1.6D, 40.0D,
                TimeUnit.MILLISECONDS.toNanos(500L),
                TimeUnit.MILLISECONDS.toNanos(3_000L),
                TimeUnit.SECONDS.toNanos(15L)));
        long lastSample = warm(guard);

        assertFalse(guard.shouldSuppress(lastSample + TimeUnit.MILLISECONDS.toNanos(1_300L)),
                "1300ms sampler jitter must stay below the overdue grace threshold");
        assertTrue(guard.shouldSuppress(lastSample + TimeUnit.MILLISECONDS.toNanos(2_000L)),
                "sustained overdue sampler freezes still trigger suppression");
    }
}
