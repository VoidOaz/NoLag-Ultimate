package me.nolag.modules.plugins;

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
}
