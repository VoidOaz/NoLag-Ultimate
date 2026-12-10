package me.nolag.modules.item;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ItemExpiryModuleTest {

    @Test
    void expiryIsShiftedByTheDelta() {
        assertEquals(1_000L, ItemExpiryModule.computeAdjustedExpiry(1_000L, 0L, 500L, 5_000L));
        assertEquals(1_500L, ItemExpiryModule.computeAdjustedExpiry(1_000L, 500L, 500L, 5_000L));
        assertEquals(900L, ItemExpiryModule.computeAdjustedExpiry(1_000L, -100L, 500L, 5_000L));
    }

    @Test
    void expiryIsClampedToNowAndToTheMaximum() {
        assertEquals(500L, ItemExpiryModule.computeAdjustedExpiry(400L, 0L, 500L, 5_000L));
        assertEquals(5_000L, ItemExpiryModule.computeAdjustedExpiry(4_900L, 1_000L, 500L, 5_000L));
    }

    @Test
    void hugeDeltasDoNotOverflow() {
        assertEquals(5_000L, ItemExpiryModule.computeAdjustedExpiry(Long.MAX_VALUE - 1L, 1_000L, 500L, 5_000L));
        assertEquals(500L, ItemExpiryModule.computeAdjustedExpiry(Long.MIN_VALUE + 1L, -1_000L, 500L, 5_000L));
    }

    @Test
    void defaultLifetimeMatchesVanilla() {
        assertEquals(300, ItemExpiryModule.DEFAULT_LIFETIME_SECONDS);
        assertEquals(ItemExpiryModule.VANILLA_LIFETIME_SECONDS, ItemExpiryModule.getVanillaLifetimeSeconds());
    }
}
