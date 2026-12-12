package me.nolag.config;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FeatureFlagsTest {

    @Test
    void flagEnabledFailsClosedWhenConfigOrKeyMissing() {
        assertFalse(FeatureFlags.flagEnabled(null, FeatureFlags.RAM_FIXER));
        assertFalse(FeatureFlags.flagEnabled(new YamlConfiguration(), null));
        assertFalse(FeatureFlags.flagEnabled(new YamlConfiguration(), " "));
        assertFalse(FeatureFlags.flagEnabled(new YamlConfiguration(), FeatureFlags.RAM_FIXER));
        assertFalse(FeatureFlags.antiLagMachineEnabled(null));
        assertFalse(FeatureFlags.antiLagMachineEnabled(new YamlConfiguration()));
    }

    @Test
    void flagEnabledReadsBooleanAndSectionValues() {
        YamlConfiguration config = new YamlConfiguration();
        config.set(FeatureFlags.ARMOR_STAND_LIMITER, true);
        config.set(FeatureFlags.ITEM_STACKER + ".enabled", true);
        config.set(FeatureFlags.ANTI_LAG_MACHINE, true);

        assertTrue(FeatureFlags.flagEnabled(config, FeatureFlags.ARMOR_STAND_LIMITER));
        assertTrue(FeatureFlags.itemStackerEnabled(config));
        assertTrue(FeatureFlags.antiLagMachineEnabled(config));
    }
}
