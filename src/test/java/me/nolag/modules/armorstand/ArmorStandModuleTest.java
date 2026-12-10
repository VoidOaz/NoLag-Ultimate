package me.nolag.modules.armorstand;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArmorStandModuleTest {

    @Test
    void cancelsOnlyWhenTheLimitIsReached() {
        assertFalse(ArmorStandModule.shouldCancelPlacement(0, 10));
        assertFalse(ArmorStandModule.shouldCancelPlacement(9, 10));
        assertTrue(ArmorStandModule.shouldCancelPlacement(10, 10));
        assertTrue(ArmorStandModule.shouldCancelPlacement(11, 10));
    }

    @Test
    void disabledLimitNeverCancels() {
        assertFalse(ArmorStandModule.shouldCancelPlacement(1000, 0));
        assertFalse(ArmorStandModule.shouldCancelPlacement(1000, -1));
    }
}
