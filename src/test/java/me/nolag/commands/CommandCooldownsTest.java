package me.nolag.commands;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommandCooldownsTest {

    @AfterEach
    void cleanup() {
        CommandCooldowns.clearForTest();
        CommandCooldowns.configure(512);
    }

    @Test
    void enforcesCooldownAndEvictsOldestEntriesBeyondLimit() {
        CommandCooldowns.configure(64);
        long now = 1_000_000_000L;

        for (int i = 0; i < 80; i++) {
            assertTrue(CommandCooldowns.allowKey("p" + i + ":stats", 1500L, now + i * 1_000_000L));
        }

        assertEquals(64, CommandCooldowns.trackedSizeForTest());
        assertFalse(CommandCooldowns.allowKey("p79:stats", 1500L, now + 80_000_000L));
        assertTrue(CommandCooldowns.allowKey("p79:stats", 1500L,
                now + 79_000_000L + TimeUnit.MILLISECONDS.toNanos(1500L)));

        CommandCooldowns.clear();
        assertEquals(0, CommandCooldowns.trackedSizeForTest());
    }
}
