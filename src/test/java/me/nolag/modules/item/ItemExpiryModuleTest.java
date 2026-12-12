package me.nolag.modules.item;

import org.bukkit.enchantments.Enchantment;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    @Test
    void mergedExpiryUsesEarlierTimestampSoFarmsCannotExtendLifetimes() {
        assertEquals(1_000L, ItemExpiryModule.computeMergedExpiry(5_000L, 1_000L));
        assertEquals(1_000L, ItemExpiryModule.computeMergedExpiry(1_000L, 5_000L));
    }

    @Test
    void initialExpirySubtractsTicksLivedAndRespectsVanillaDespawnGrace() {
        long now = 100_000L;
        assertEquals(now + 300_000L - 10_000L + 5_000L,
                ItemExpiryModule.computeInitialExpiryMillis(now, 300, 200));
        assertEquals(now + 60_000L - 5_000L,
                ItemExpiryModule.computeInitialExpiryMillis(now, 60, 100));
    }

    @Test
    void curseOnlyEnchantmentsDoNotProtectItemsWhileBeneficialEnchantsDo() {
        assertFalse(ItemExpiryModule.hasNonCurseEnchantments(List.of()));
        assertFalse(ItemExpiryModule.hasNonCurseEnchantments(
                List.of(Enchantment.BINDING_CURSE, Enchantment.VANISHING_CURSE)));
        assertTrue(ItemExpiryModule.hasNonCurseEnchantments(
                List.of(Enchantment.VANISHING_CURSE, Enchantment.UNBREAKING)));
    }
}
