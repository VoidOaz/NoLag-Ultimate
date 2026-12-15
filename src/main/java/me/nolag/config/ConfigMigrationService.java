package me.nolag.config;

import org.bukkit.configuration.file.FileConfiguration;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.logging.Logger;

public final class ConfigMigrationService {

    public static final int ANTICHEAT_CONFIG_VERSION = 2;

    private ConfigMigrationService() {
    }

    public static boolean runAll(FileConfiguration config, Logger logger, Consumer<String> backupHook) {
        if (config == null) {
            return false;
        }
        boolean chunkMigrated = migrateLegacyChunkSettings(config, logger, backupHook);
        boolean antiCheatMigrated = migrateAntiCheatSettings(config);
        boolean ramFixerMigrated = migrateLegacyRamFixerSettings(config, logger);
        boolean featureFlagsMigrated = migrateLegacyFeatureFlags(config, logger);
        boolean unsupportedRemoved = removeUnsupportedFeatureSettings(config, logger);

        boolean otherChanged = antiCheatMigrated || ramFixerMigrated || featureFlagsMigrated || unsupportedRemoved;
        if (otherChanged && !chunkMigrated && backupHook != null) {
            backupHook.accept("migration");
        }
        return chunkMigrated || otherChanged;
    }

    public static boolean migrateLegacyChunkSettings(
            FileConfiguration config,
            Logger logger,
            Consumer<String> backupHook) {
        if (config == null) {
            return false;
        }
        String[] obsoleteChunkKeys = {
                "chunk-optimizer.min-chunks",
                "chunk-optimizer.max-chunks",
                "chunk-optimizer.direction-bias-enabled",
                "chunk-optimizer.speed-reduction",
                "chunk-optimizer.fast-travel-threshold",
                "chunk-optimizer.max-step-per-cycle",
                "chunk-optimizer.hysteresis-chunks",
                "chunk-optimizer.rate-limit-enabled",
                "chunk-optimizer.min-step-cycles",
                "chunk-optimizer.async-chunk-prioritization",
                "chunk-optimizer.bias-interval-ticks",
                "chunk-optimizer.manage-simulation-distance",
                "settings.view-distance",
                "optimization.chunk-cleaner",
                "features.dynamic-view-distance"
        };

        boolean hasObsoleteKey = false;
        for (String key : obsoleteChunkKeys) {
            if (config.contains(key, true)) {
                hasObsoleteKey = true;
                break;
            }
        }
        if (!hasObsoleteKey) {
            return false;
        }

        if (backupHook != null) {
            backupHook.accept("chunk-migration");
        }

        if (!config.contains("chunk-optimizer.enabled", true)) {
            config.set("chunk-optimizer.enabled", true);
        }
        if (config.contains("chunk-optimizer.min-step-cycles", true)
                && !config.contains("chunk-optimizer.increase-cooldown-cycles", true)) {
            int cooldown = Math.max(0, Math.min(100, config.getInt("chunk-optimizer.min-step-cycles", 3)));
            config.set("chunk-optimizer.increase-cooldown-cycles", cooldown);
        }
        if (config.contains("chunk-optimizer.min-chunks", true)
                && config.contains("chunk-optimizer.max-chunks", true)
                && !config.contains("chunk-optimizer.max-view-reduction", true)) {
            int minChunks = config.getInt("chunk-optimizer.min-chunks");
            int maxChunks = config.getInt("chunk-optimizer.max-chunks");
            if (maxChunks >= minChunks) {
                int viewReduction = Math.max(0, Math.min(8, maxChunks - minChunks));
                config.set("chunk-optimizer.max-view-reduction", viewReduction);
            }
        }
        if (config.contains("chunk-optimizer.manage-simulation-distance", true)
                && !config.getBoolean("chunk-optimizer.manage-simulation-distance", true)
                && !config.contains("chunk-optimizer.max-simulation-reduction", true)) {
            config.set("chunk-optimizer.max-simulation-reduction", 0);
        }

        List<String> removedKeys = new ArrayList<>();
        for (String key : obsoleteChunkKeys) {
            if (config.contains(key, true)) {
                config.set(key, null);
                removedKeys.add(key);
            }
        }
        if (!removedKeys.isEmpty() && logger != null) {
            logger.warning("Migrated legacy chunk settings to PressureSettings and backed up prior config; "
                    + "removed obsolete keys without a 1:1 equivalent: " + String.join(", ", removedKeys));
        }
        return !removedKeys.isEmpty();
    }

    public static boolean migrateAntiCheatSettings(FileConfiguration config) {
        if (config == null) {
            return false;
        }
        String[] obsoletePaths = {
                "anticheat.log-detections",
                "anticheat.detection",
                "anticheat.enforcement",
                "anticheat.exemptions",
                "anticheat.checks",
                "anticheat.messages"
        };
        boolean changed = false;
        for (String path : obsoletePaths) {
            if (config.contains(path, true)) {
                config.set(path, null);
                changed = true;
            }
        }
        boolean legacyAutoTotemConfig = changed;
        if (config.contains("anticheat.auto-totem.packet.minimum-offhand-packets", true)) {
            config.set("anticheat.auto-totem.packet.minimum-offhand-packets", null);
            changed = true;
            legacyAutoTotemConfig = true;
        }
        boolean hasAnticheatSection = config.contains("anticheat", true);
        boolean hasExplicitVersion = config.contains("anticheat.config-version", true);
        boolean legacyAlertPresent = "&8[&cNLAC&8] &e{player} &7| &cAutoTotem confirmed &7| &e{confirmations} rapid refills"
                .equals(config.getString("anticheat.auto-totem.messages.alert"));
        boolean legacyAnticheatValues = hasAnticheatSection && (
                (hasExplicitVersion && config.getInt("anticheat.config-version", 0) < ANTICHEAT_CONFIG_VERSION)
                        || legacyAutoTotemConfig
                        || legacyAlertPresent);
        if (legacyAnticheatValues) {
            if (config.getInt("anticheat.auto-totem.packet.minimum-click-packets", 2) == 3) {
                config.set("anticheat.auto-totem.packet.minimum-click-packets", 2);
                changed = true;
            }
            if (config.getInt("anticheat.auto-totem.packet.window-ms", 750) == 120) {
                config.set("anticheat.auto-totem.packet.window-ms", 750);
                changed = true;
            }
            if (config.getInt("anticheat.auto-totem.detection.maximum-refill-delay-ms", 1000) == 120) {
                config.set("anticheat.auto-totem.detection.maximum-refill-delay-ms", 1000);
                changed = true;
            }
            if (config.getInt("anticheat.auto-totem.detection.instant-refill-delay-ms", 350) == 60) {
                config.set("anticheat.auto-totem.detection.instant-refill-delay-ms", 350);
                changed = true;
            }
            if (config.getInt("anticheat.auto-totem.detection.required-confirmations", 3) == 2) {
                config.set("anticheat.auto-totem.detection.required-confirmations", 3);
                changed = true;
            }
            if (config.getInt("anticheat.auto-totem.detection.confirmation-window-ms", 30000) == 90000) {
                config.set("anticheat.auto-totem.detection.confirmation-window-ms", 30000);
                changed = true;
            }
        }
        if (legacyAnticheatValues && legacyAlertPresent) {
            config.set("anticheat.auto-totem.messages.alert",
                    "&8[&cNLAC&8] &e{player} &7| &c{type} suspicion detected &7| &e{confirmations}/{required}");
            changed = true;
        }
        if (legacyAnticheatValues) {
            config.set("anticheat.config-version", ANTICHEAT_CONFIG_VERSION);
            changed = true;
        }
        return changed;
    }

    public static boolean migrateLegacyFeatureFlags(FileConfiguration config, Logger logger) {
        if (config == null
                || config.isConfigurationSection("features.item-stacker")
                || !config.contains("features.item-stacker", true)) {
            return false;
        }
        boolean enabled = config.getBoolean("features.item-stacker", true);
        config.set("features.item-stacker", null);
        config.set("features.item-stacker.enabled", enabled);
        if (logger != null) {
            logger.info("Migrated features.item-stacker to the features.item-stacker.enabled section format.");
        }
        return true;
    }

    public static boolean removeUnsupportedFeatureSettings(FileConfiguration config, Logger logger) {
        if (config == null) {
            return false;
        }
        boolean changed = false;
        String[] removedPaths = {
                "features.autosave-optimizer.enabled",
                "features.autosave-optimizer.disable-vanilla-autosave",
                "features.hopper-throttling"
        };
        for (String path : removedPaths) {
            if (config.contains(path, true)) {
                config.set(path, null);
                changed = true;
            }
        }
        if (changed && logger != null) {
            logger.info("Removed settings for unavailable autosave and hopper optimization features.");
        }
        return changed;
    }

    public static boolean migrateLegacyRamFixerSettings(FileConfiguration config, Logger logger) {
        if (config == null) {
            return false;
        }
        String[] obsoleteKeys = {
                "features.ram-fixer.interval-minutes",
                "features.ram-fixer.medium-threshold-percent-old",
                "features.ram-fixer.auto-trim-threshold-percent",
                "features.ram-fixer.ghost-chunk-eviction",
                "features.ram-fixer.dead-entity-sweep",
                "features.ram-fixer.promotion-watchdog",
                "features.ram-fixer.allow-explicit-gc",
                "features.ram-fixer.allow-emergency-gc",
                "features.ram-fixer.manual-gc-after-sweep",
                "features.ram-fixer.manual-gc-threshold-percent",
                "features.ram-fixer.manual-gc-delay-ticks",
                "features.ram-fixer.max-manual-chunk-unloads",
                "features.ram-fixer.gc-cooldown-seconds",
                "features.ram-fixer.slice-budget-ms",
                "features.ram-fixer.ghost-chunk-safety-padding",
                "features.ram-fixer.manual-gc.enabled",
                "features.ram-fixer.manual-gc.minimum-heap-percent",
                "features.ram-fixer.manual-gc.cooldown-seconds"
        };
        boolean changed = false;
        for (String key : obsoleteKeys) {
            if (config.contains(key, true)) {
                config.set(key, null);
                changed = true;
            }
        }
        if (config.contains("features.memory-optimization", true)) {
            config.set("features.memory-optimization", null);
            changed = true;
        }
        if (changed && logger != null) {
            logger.info("Migrated legacy RAM settings to the new RamFixer engine.");
        }
        return changed;
    }
}
