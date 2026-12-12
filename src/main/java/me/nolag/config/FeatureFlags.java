package me.nolag.config;

import org.bukkit.configuration.file.FileConfiguration;

public final class FeatureFlags {

    public static final String ITEM_STACKER = "features.item-stacker";
    public static final String ANTI_LAG_MACHINE = "features.anti-lag-machine";
    public static final String MOB_STACKER = "features.mob-stacker";
    public static final String ARMOR_STAND_LIMITER = "features.armor-stand-limiter";
    public static final String TNT_PROTECTION = "features.tnt-protection";
    public static final String REDSTONE_LAG_DETECTOR = "features.redstone-lag-detector";
    public static final String NETHER_CHUNK_PROTECTION = "features.nether-chunk-protection";
    public static final String FLUID_FLOOD_PROTECTION = "features.fluid-flood-protection";
    public static final String PLUGIN_LAG_WATCHER = "features.plugin-lag-watcher";
    public static final String ITEM_EXPIRY = "features.item-expiry";
    public static final String ENTITY_CULLING = "features.entity-culling";
    public static final String RAM_FIXER = "features.ram-fixer";
    public static final String WORLD_OPTIMIZATION = "features.world-optimization";
    public static final String NETTY_PROTECTION = "features.netty-protection";
    public static final String DUPE_PROTECTION = "features.dupe-protection";
    public static final String PERFORMANCE_ANALYZER = "features.performance-analyzer";

    private FeatureFlags() {
    }

    public static boolean itemStackerEnabled(FileConfiguration config) {
        return flagEnabled(config, ITEM_STACKER);
    }

    public static boolean mobStackerEnabled(FileConfiguration config) {
        return flagEnabled(config, MOB_STACKER);
    }

    public static boolean antiLagMachineEnabled(FileConfiguration config) {
        return flagEnabled(config, ANTI_LAG_MACHINE, false);
    }

    public static boolean flagEnabled(FileConfiguration config, String key) {
        return flagEnabled(config, key, false);
    }

    public static boolean flagEnabled(FileConfiguration config, String key, boolean defaultValue) {
        if (config == null || key == null || key.isBlank()) {
            return false;
        }
        if (config.isConfigurationSection(key)) {
            return config.getBoolean(key + ".enabled", defaultValue);
        }
        return config.getBoolean(key, defaultValue);
    }
}
