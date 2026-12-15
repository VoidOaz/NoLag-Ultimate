package me.nolag.modules.plugins;

import me.nolag.platform.SchedulerAdapter.TaskHandle;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginLagWatcherModuleTest {

    @Test
    void alertCooldownIsTrackedIndependentlyPerPluginAndAlertType() {
        ConcurrentMap<PluginLagWatcherModule.AlertKey, Long> timestamps = new ConcurrentHashMap<>();
        long cooldown = 60_000_000_000L;
        long start = 100_000_000_000L;

        assertTrue(PluginLagWatcherModule.shouldAllowAlert(
                timestamps, "SamplePlugin", "High Listener CPU/MSPT", start, cooldown));
        assertFalse(PluginLagWatcherModule.shouldAllowAlert(
                timestamps, "SamplePlugin", "High Listener CPU/MSPT", start + 5_000_000_000L, cooldown));
        assertTrue(PluginLagWatcherModule.shouldAllowAlert(
                timestamps, "SamplePlugin", "Suspected Listener Leak", start + 5_000_000_000L, cooldown));
        assertTrue(PluginLagWatcherModule.shouldAllowAlert(
                timestamps, "SamplePlugin", "High Listener CPU/MSPT", start + cooldown, cooldown));
    }

    @Test
    void alertComponentIncludesPluginMetadataAndInspectCommand() {
        var component = PluginLagWatcherModule.buildAlertComponent(
                "SamplePlugin", "1.2.3", "High Listener CPU/MSPT",
                12.5D, 18.4D, "Exceeds budget", "/nolag plugins SamplePlugin");
        String plain = PlainTextComponentSerializer.plainText().serialize(component);

        assertTrue(plain.contains("SamplePlugin"));
        assertTrue(plain.contains("v1.2.3"));
        assertTrue(plain.contains("High Listener CPU/MSPT"));
        assertTrue(plain.contains("/nolag plugins SamplePlugin"));
    }

    @Test
    void samplingAttemptBecomesRecoverableWhenCancelledOrStale() {
        long start = 10_000_000_000L;
        PluginLagWatcherModule.SamplingAttempt attempt =
                new PluginLagWatcherModule.SamplingAttempt(1L, start);
        assertFalse(PluginLagWatcherModule.isSamplingAttemptStale(attempt, start + 1_000_000_000L));
        assertTrue(PluginLagWatcherModule.isSamplingAttemptStale(attempt, start + 31_000_000_000L));

        attempt.task = new TaskHandle() {
            @Override
            public void cancel() {
            }

            @Override
            public boolean isCancelled() {
                return true;
            }
        };
        assertTrue(PluginLagWatcherModule.isSamplingAttemptStale(attempt, start + 1_000_000L));
    }
}
