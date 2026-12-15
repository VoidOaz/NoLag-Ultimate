package me.nolag.gui;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DashboardGUICooldownTest {

    @Test
    void blockedClicksDoNotResetRefreshCooldown() {
        Map<UUID, Long> timestamps = new HashMap<>();
        UUID playerId = UUID.randomUUID();

        long start = 1_000_000_000L;
        assertTrue(DashboardGUI.allowRefresh(timestamps, playerId, start));
        assertFalse(DashboardGUI.allowRefresh(timestamps, playerId, start + 200_000_000L));
        assertFalse(DashboardGUI.allowRefresh(timestamps, playerId, start + 450_000_000L));
        assertTrue(DashboardGUI.allowRefresh(timestamps, playerId, start + 500_000_000L));
    }

    @Test
    void blockedOpensDoNotResetOpenCooldown() {
        Map<UUID, Long> timestamps = new HashMap<>();
        UUID playerId = UUID.randomUUID();

        long start = 2_000_000_000L;
        assertTrue(DashboardGUI.allowOpen(timestamps, playerId, start));
        assertFalse(DashboardGUI.allowOpen(timestamps, playerId, start + 100_000_000L));
        assertFalse(DashboardGUI.allowOpen(timestamps, playerId, start + 450_000_000L));
        assertTrue(DashboardGUI.allowOpen(timestamps, playerId, start + 500_000_000L));
    }

    @Test
    void slotCacheValidityRespectsTtlAndStaleClocks() {
        long ttl = 500_000_000L;
        long builtAt = 1_000_000_000L;
        assertTrue(DashboardGUI.isSlotCacheValid(builtAt, builtAt, ttl));
        assertTrue(DashboardGUI.isSlotCacheValid(builtAt, builtAt + 499_999_999L, ttl));
        assertFalse(DashboardGUI.isSlotCacheValid(builtAt, builtAt + ttl, ttl));
        assertFalse(DashboardGUI.isSlotCacheValid(builtAt, builtAt - 1L, ttl));
    }
}
