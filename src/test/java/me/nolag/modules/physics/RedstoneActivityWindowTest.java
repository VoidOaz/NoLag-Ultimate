package me.nolag.modules.physics;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedstoneActivityWindowTest {

    private static final long WINDOW = 1_000L;

    @Test
    void countsAcrossTheOldFixedWindowBoundary() {
        RedstoneActivityWindow window = new RedstoneActivityWindow();

        int last = 0;
        for (int i = 0; i < 5; i++) {
            last = window.record(900L, WINDOW, 8);
        }
        assertEquals(5, last);

        assertEquals(6, window.record(1_010L, WINDOW, 8));

        int saturated = 0;
        for (int i = 0; i < 20; i++) {
            saturated = window.record(1_020L, WINDOW, 8);
        }
        assertEquals(9, saturated);
    }

    @Test
    void dropsUpdatesOlderThanTheWindow() {
        RedstoneActivityWindow window = new RedstoneActivityWindow();
        window.record(0L, WINDOW, 8);
        assertEquals(1, window.record(1_000L, WINDOW, 8));
    }

    @Test
    void sumIsSaturatedInsteadOfOverflowing() {
        RedstoneActivityWindow window = new RedstoneActivityWindow();
        int last = 0;
        for (int i = 0; i < 5; i++) {
            last = window.record(10L, WINDOW, Integer.MAX_VALUE);
        }
        assertEquals(5, last);
        assertTrue(last >= 0);
    }

    @Test
    void retiresAfterExpirationIncludingEmptyWindow() {
        RedstoneActivityWindow window = new RedstoneActivityWindow();
        window.record(10L, WINDOW, 8);
        assertTrue(window.retireIfExpired(1_000L, 100L));
        assertEquals(-1, window.record(1_100L, WINDOW, 8));

        RedstoneActivityWindow emptyWindow = new RedstoneActivityWindow(WINDOW);
        assertFalse(emptyWindow.retireIfExpired(50L, 100L));
        assertTrue(emptyWindow.retireIfExpired(200L, 100L));
    }

    @Test
    void reportsRecentUpdateCountWithoutMutatingHistory() {
        RedstoneActivityWindow window = new RedstoneActivityWindow();
        window.record(10L, WINDOW, 8);
        window.record(260L, WINDOW, 8);
        assertEquals(2, window.getUpdates(300L, WINDOW));
        assertEquals(2, window.activeBuckets(300L, WINDOW));
        assertEquals(0, window.getUpdates(2_000L, WINDOW));
        assertEquals(2, window.getUpdates(300L, WINDOW));
    }
}
