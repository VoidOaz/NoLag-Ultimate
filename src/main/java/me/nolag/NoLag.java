package me.nolag;

import me.nolag.commands.NoLagCommand;
import me.nolag.modules.anticheat.AntiCheatModule;
import me.nolag.modules.antidupe.DupeProtectionModule;
import me.nolag.gui.DashboardGUI;
import org.bstats.bukkit.Metrics;
import org.bstats.charts.SimplePie;
import me.nolag.modules.antiexploit.NetherChunkProtectionModule;
import me.nolag.modules.armorstand.ArmorStandModule;
import me.nolag.modules.chunk.ChunkOptimizationModule;
import me.nolag.modules.command.CommandSecurityModule;
import me.nolag.modules.culling.EntityCullingModule;
import me.nolag.modules.entity.EntityAIOptimizationModule;
import me.nolag.modules.flood.FluidFloodProtectionModule;
import me.nolag.modules.item.ItemExpiryModule;
import me.nolag.modules.item.ItemStackerModule;
import me.nolag.modules.mobstacker.MobStackerModule;
import me.nolag.modules.netty.NettyProtectionModule;
import me.nolag.modules.physics.PhysicsOptimizationModule;
import me.nolag.modules.redstone.RedstoneLagDetectorModule;
import me.nolag.modules.plugins.PluginLagWatcherModule;
import me.nolag.modules.ramfixer.RamFixerModule;
import me.nolag.modules.tnt.TNTProtectionModule;
import me.nolag.modules.world.WorldOptimizationModule;
import me.nolag.performance.PerformanceImpactAnalyzer;
import me.nolag.platform.PlatformDetector;
import me.nolag.platform.SchedulerAdapter;
import me.nolag.tps.TPSMonitor;
import me.nolag.version.VersionChecker;
import me.nolag.text.AdventureText;
import net.kyori.adventure.text.Component;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.logging.Level;
import me.nolag.commands.Chat;
import me.nolag.platform.SchedulerAdapter.TaskHandle;
import me.nolag.status.ModuleStatusRegistry;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

public final class NoLag extends JavaPlugin {

    private static final int ANTICHEAT_CONFIG_VERSION = 2;
    private static final long RELOAD_LOCK_STALE_NANOS = 30_000_000_000L;
    private static final long CACHE_TRIM_BUDGET_NANOS = 2_000_000L;

    public record MessageSettings(String prefix, String noPermission, String reloadSuccess) { }

    private record ReloadLock(long token, long startedAtNanos) { }

    private SchedulerAdapter schedulerAdapter;
    private VersionChecker versionChecker;
    private TPSMonitor tpsMonitor;
    private PerformanceImpactAnalyzer performanceAnalyzer;
    private RamFixerModule ramFixerModule;
    private EntityCullingModule entityCullingModule;
    private MobStackerModule mobStackerModule;
    private ItemStackerModule itemStackerModule;
    private ItemExpiryModule itemExpiryModule;
    private ChunkOptimizationModule chunkModule;
    private PhysicsOptimizationModule physicsModule;
    private TNTProtectionModule tntModule;
    private ArmorStandModule armorStandModule;
    private WorldOptimizationModule worldModule;
    private CommandSecurityModule commandSecurityModule;
    private EntityAIOptimizationModule entityAIModule;
    private DashboardGUI dashboardGUI;
    private NetherChunkProtectionModule netherChunkModule;
    private FluidFloodProtectionModule fluidFloodModule;
    private RedstoneLagDetectorModule redstoneLagDetectorModule;
    private PluginLagWatcherModule pluginWatcherModule;
    private NettyProtectionModule nettyProtectionModule;
    private Metrics metrics;
    private AntiCheatModule antiCheatModule;
    private DupeProtectionModule dupeProtectionModule;
    private final Object configMemoryLock = new Object();
    private final Object configDiskLock = new Object();
    private final AtomicReference<ReloadLock> reloadLock = new AtomicReference<>();
    private final AtomicLong reloadSequence = new AtomicLong();
    private final AtomicLong configSaveSequence = new AtomicLong();
    private final AtomicLong latestWrittenSaveSequence = new AtomicLong();
    private volatile MessageSettings messageSettings = new MessageSettings(
            Chat.DEFAULT_PREFIX,
            Chat.DEFAULT_NO_PERMISSION,
            "&aConfiguration successfully reloaded!"
    );
    private TaskHandle cacheTrimTask;
    private int cacheTrimCursor;

    @Override
    public void onEnable() {
        PlatformDetector.resetCache();
        if (!PlatformDetector.enforceSupportedPlatform(this)) {
            return;
        }

        var detectedPlatform = PlatformDetector.detect();
        if (!initializeCoreServices(detectedPlatform)) {
            return;
        }

        initializeModules();
        registerModuleListeners();
        startModuleTasks();
        setupMetricsAndCommands();

        getLogger().info("=========================================================");
        getLogger().info(" NoLag-Ultimate v" + getPluginMeta().getVersion() + " successfully activated!");
        getLogger().info(" Running on MC " + versionChecker.getServerVersionString() + " (" + PlatformDetector.getPlatformName(detectedPlatform) + " Optimized)");
        getLogger().info(" Core optimization layers are active; platform-specific features use safe fallbacks.");
        getLogger().info("=========================================================");
    }

    private boolean initializeCoreServices(PlatformDetector.Platform detectedPlatform) {
        getLogger().info("Detected server platform: " + PlatformDetector.getPlatformName(detectedPlatform));

        this.schedulerAdapter = new SchedulerAdapter(this);
        if (this.schedulerAdapter.isFolia() && !this.schedulerAdapter.isFoliaSchedulerReady()) {
            getLogger().severe("Folia scheduler bridge could not be initialized; disabling NoLag to avoid unsafe cross-region operations.");
            getServer().getPluginManager().disablePlugin(this);
            return false;
        }
        if (this.schedulerAdapter.isFolia()) {
            getLogger().info("Folia scheduler bridge is active. Mob stacking is disabled until chunk discovery can use a region-owned index.");
            getLogger().info("Folia item stacking is disabled because cross-region item access cannot be guaranteed safe.");
            getLogger().warning("Folia-safe profile: RamFixer cache trimming uses concurrent state and chunk checks run on owning region schedulers; unrelated full-world entity sweeps remain disabled where their state is not region-partitioned.");
        }

        this.versionChecker = new VersionChecker();
        if (!versionChecker.isSupportedFamily()) {
            getLogger().warning("=========================================================");
            getLogger().warning(" [NoLag-Ultimate] UNTESTED MINECRAFT VERSION DETECTED!");
            getLogger().warning(" Detected Version: " + versionChecker.getServerVersionString());
            getLogger().warning(" Server/API compatibility is not verified; test in staging before production.");
            getLogger().warning(" Netty packet guarding falls back to the reflective adapter; check /nolag netty after startup.");
            getLogger().warning("=========================================================");
        } else if (!versionChecker.isSupported()) {
            getLogger().info("Running on supported Minecraft version family ("
                    + versionChecker.getServerVersionString() + "); newer patch revision uses standard Paper/Folia APIs.");
        }

        saveDefaultConfig();
        boolean migratedInitial;
        synchronized (configMemoryLock) {
            migratedInitial = runConfigMigrations();
        }
        if (migratedInitial) {
            saveConfig();
        }
        refreshMessageSettings();
        final int cooldownCacheSize;
        synchronized (configMemoryLock) {
            cooldownCacheSize = getConfig().getInt("settings.command-cooldown-cache-size", 512);
        }
        me.nolag.commands.CommandCooldowns.configure(cooldownCacheSize);

        this.tpsMonitor = new TPSMonitor(this);
        this.tpsMonitor.start();
        this.performanceAnalyzer = new PerformanceImpactAnalyzer(this);
        return true;
    }

    private void initializeModules() {
        this.ramFixerModule = new RamFixerModule(this);
        this.entityCullingModule = new EntityCullingModule(this);
        this.mobStackerModule = new MobStackerModule(this);
        this.itemStackerModule = new ItemStackerModule(this);
        this.itemExpiryModule = new ItemExpiryModule(this);
        this.chunkModule = new ChunkOptimizationModule(this);
        this.physicsModule = new PhysicsOptimizationModule(this);
        this.tntModule = new TNTProtectionModule(this);
        this.armorStandModule = new ArmorStandModule(this);
        this.worldModule = new WorldOptimizationModule(this);
        this.commandSecurityModule = new CommandSecurityModule(this);
        this.entityAIModule = new EntityAIOptimizationModule(this);
        this.dashboardGUI = new DashboardGUI(this);
        this.netherChunkModule = new NetherChunkProtectionModule(this);
        this.fluidFloodModule = new FluidFloodProtectionModule(this);
        this.redstoneLagDetectorModule = new RedstoneLagDetectorModule(this, this.schedulerAdapter);
        this.pluginWatcherModule = new PluginLagWatcherModule(this);
        this.nettyProtectionModule = new NettyProtectionModule(this);
        this.antiCheatModule = new AntiCheatModule(this);
        this.dupeProtectionModule = new DupeProtectionModule(this);
    }

    private void registerModuleListeners() {
        var pm = getServer().getPluginManager();
        pm.registerEvents(ramFixerModule, this);
        ramFixerModule.start();
        pm.registerEvents(entityCullingModule, this);
        pm.registerEvents(mobStackerModule, this);
        pm.registerEvents(itemStackerModule, this);
        pm.registerEvents(itemExpiryModule, this);
        pm.registerEvents(chunkModule, this);
        pm.registerEvents(physicsModule, this);
        pm.registerEvents(tntModule, this);
        pm.registerEvents(armorStandModule, this);
        var paperArmorStandListener = armorStandModule.createPaperListenerIfSupported();
        if (paperArmorStandListener != null) {
            pm.registerEvents(paperArmorStandListener, this);
        }
        pm.registerEvents(worldModule, this);
        pm.registerEvents(commandSecurityModule, this);
        pm.registerEvents(entityAIModule, this);
        pm.registerEvents(dashboardGUI, this);
        pm.registerEvents(netherChunkModule, this);
        pm.registerEvents(fluidFloodModule, this);
        fluidFloodModule.start();
        pm.registerEvents(redstoneLagDetectorModule, this);
        redstoneLagDetectorModule.start();
        pm.registerEvents(nettyProtectionModule, this);
        antiCheatModule.registerListeners(pm);
        pm.registerEvents(dupeProtectionModule, this);
    }

    private void startModuleTasks() {
        chunkModule.startTasks();
        entityCullingModule.startTask();
        mobStackerModule.startTask();
        entityAIModule.startTask();
        pluginWatcherModule.start();
        this.itemExpiryModule.start();
        refreshFallbackCacheTrimTask();
    }

    private void setupMetricsAndCommands() {
        if (getConfig().getBoolean("bstats.enabled", true)) {
            try {
                int bStatsId = 34793;
                this.metrics = new Metrics(this, bStatsId);
                this.metrics.addCustomChart(new SimplePie("server_platform",
                        () -> PlatformDetector.getPlatformName(PlatformDetector.detect())));
                this.metrics.addCustomChart(new SimplePie("folia_enabled",
                        () -> schedulerAdapter.isFolia() ? "Folia" : "Non-Folia"));
                this.metrics.addCustomChart(new SimplePie("minecraft_version",
                        () -> versionChecker.getServerVersionString()));
                this.metrics.addCustomChart(new SimplePie("plugin_version",
                        () -> getPluginMeta().getVersion()));
                getLogger().info("bStats metrics enabled (Plugin ID: " + bStatsId + ").");
            } catch (RuntimeException | LinkageError t) {
                getLogger().warning("Could not initialize bStats metrics: " + t.getMessage());
            }
        }

        PluginCommand cmd = getCommand("nolag");
        if (cmd != null) {
            NoLagCommand executor = new NoLagCommand(this);
            cmd.setExecutor(executor);
            cmd.setTabCompleter(executor);
        } else {
            getLogger().warning("Could not register /nolag command because it is missing from plugin.yml.");
        }
    }

    private boolean runConfigMigrations() {
        boolean migrated = migrateLegacyChunkSettings();
        migrated |= migrateAntiCheatSettings();
        migrated |= migrateLegacyRamFixerSettings();
        migrated |= migrateLegacyFeatureFlags();
        migrated |= removeUnsupportedFeatureSettings();
        return migrated;
    }

    private void backupConfigBeforeMigration(String migrationTag) {
        File configFile = new File(getDataFolder(), "config.yml");
        if (!configFile.exists()) {
            return;
        }
        File backupFile = new File(getDataFolder(), "config.yml." + migrationTag + ".bak");
        if (backupFile.exists()) {
            return;
        }
        try {
            Files.copy(configFile.toPath(), backupFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            getLogger().info("Backed up existing config.yml to " + backupFile.getName() + " before migrating.");
        } catch (IOException exception) {
            getLogger().warning("Could not back up config.yml before migration: " + exception.getMessage());
        }
    }

    private boolean migrateLegacyChunkSettings() {
        var config = getConfig();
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
            if (config.contains(key)) {
                hasObsoleteKey = true;
                break;
            }
        }
        if (!hasObsoleteKey) {
            return false;
        }

        backupConfigBeforeMigration("chunk-migration");

        if (!config.isSet("chunk-optimizer.enabled")) {
            config.set("chunk-optimizer.enabled", true);
        }
        if (config.contains("chunk-optimizer.hysteresis-chunks")
                && !config.isSet("chunk-optimizer.healthy-checks-to-recover")) {
            int checks = Math.max(1, Math.min(8, config.getInt("chunk-optimizer.hysteresis-chunks", 2)));
            config.set("chunk-optimizer.healthy-checks-to-recover", checks);
        }
        if (config.contains("chunk-optimizer.min-step-cycles")
                && !config.isSet("chunk-optimizer.increase-cooldown-cycles")) {
            int cooldown = Math.max(0, Math.min(100, config.getInt("chunk-optimizer.min-step-cycles", 3)));
            config.set("chunk-optimizer.increase-cooldown-cycles", cooldown);
        }
        if (config.contains("chunk-optimizer.min-chunks")
                && config.contains("chunk-optimizer.max-chunks")
                && !config.isSet("chunk-optimizer.max-view-reduction")) {
            int minChunks = config.getInt("chunk-optimizer.min-chunks");
            int maxChunks = config.getInt("chunk-optimizer.max-chunks");
            int viewReduction = Math.max(0, Math.min(8, maxChunks - minChunks));
            config.set("chunk-optimizer.max-view-reduction", viewReduction);
        }
        if (config.contains("chunk-optimizer.manage-simulation-distance")
                && !config.getBoolean("chunk-optimizer.manage-simulation-distance", true)
                && !config.isSet("chunk-optimizer.max-simulation-reduction")) {
            config.set("chunk-optimizer.max-simulation-reduction", 0);
        }

        List<String> removedKeys = new ArrayList<>();
        for (String key : obsoleteChunkKeys) {
            if (config.contains(key)) {
                config.set(key, null);
                removedKeys.add(key);
            }
        }
        if (!removedKeys.isEmpty()) {
            getLogger().warning("Migrated legacy chunk settings to PressureSettings and backed up prior config; "
                    + "removed obsolete keys without a 1:1 equivalent: " + String.join(", ", removedKeys));
        }
        return !removedKeys.isEmpty();
    }

    private boolean migrateAntiCheatSettings() {
        var config = getConfig();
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
            if (config.contains(path)) {
                config.set(path, null);
                changed = true;
            }
        }
        boolean legacyAutoTotemConfig = changed;
        if (config.contains("anticheat.auto-totem.packet.minimum-offhand-packets")) {
            config.set("anticheat.auto-totem.packet.minimum-offhand-packets", null);
            changed = true;
            legacyAutoTotemConfig = true;
        }
        boolean legacyAnticheatValues = config.getInt("anticheat.config-version", 0) < ANTICHEAT_CONFIG_VERSION;
        if (legacyAutoTotemConfig && legacyAnticheatValues) {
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
        if (legacyAnticheatValues
                && "&8[&cNLAC&8] &e{player} &7| &cAutoTotem confirmed &7| &e{confirmations} rapid refills"
                .equals(config.getString("anticheat.auto-totem.messages.alert"))) {
            config.set("anticheat.auto-totem.messages.alert", "&8[&cNLAC&8] &e{player} &7| &c{type} suspicion detected &7| &e{confirmations}/{required}");
            changed = true;
        }
        if (legacyAnticheatValues) {
            config.set("anticheat.config-version", ANTICHEAT_CONFIG_VERSION);
            changed = true;
        }
        return changed;
    }

    private boolean migrateLegacyFeatureFlags() {
        var config = getConfig();
        if (config.isConfigurationSection("features.item-stacker")
                || !config.isSet("features.item-stacker")) {
            return false;
        }
        boolean enabled = config.getBoolean("features.item-stacker", true);
        config.set("features.item-stacker", null);
        config.set("features.item-stacker.enabled", enabled);
        getLogger().info("Migrated features.item-stacker to the features.item-stacker.enabled section format.");
        return true;
    }

    private boolean removeUnsupportedFeatureSettings() {
        var config = getConfig();
        boolean changed = false;
        String[] removedPaths = {
                "features.autosave-optimizer.enabled",
                "features.autosave-optimizer.disable-vanilla-autosave",
                "features.hopper-throttling"
        };
        for (String path : removedPaths) {
            if (config.contains(path)) {
                config.set(path, null);
                changed = true;
            }
        }
        if (changed) {
            getLogger().info("Removed settings for unavailable autosave and hopper optimization features.");
        }
        return changed;
    }

    private boolean migrateLegacyRamFixerSettings() {
        var config = getConfig();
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
            if (config.contains(key)) {
                config.set(key, null);
                changed = true;
            }
        }
        if (config.contains("features.memory-optimization")) {
            config.set("features.memory-optimization", null);
            changed = true;
        }
        if (changed) {
            getLogger().info("Migrated legacy RAM settings to the new RamFixer engine.");
        }
        return changed;
    }

    @Override
    public void onDisable() {
        reloadLock.set(null);
        if (metrics != null) {
            try {
                metrics.shutdown();
            } catch (RuntimeException | LinkageError ignored) {
            }
            metrics = null;
        }
        stopQuietly("ChunkOptimization", () -> {
            if (chunkModule != null) chunkModule.prepareShutdown();
        });
        stopQuietly("DashboardGUI", () -> {
            if (dashboardGUI != null) dashboardGUI.closeAll();
        });
        stopQuietly("AntiCheat", () -> {
            if (antiCheatModule != null) antiCheatModule.stop();
        });
        stopQuietly("WorldOptimization", () -> {
            if (worldModule != null) worldModule.stop();
        });
        stopQuietly("TPSMonitor", () -> {
            if (tpsMonitor != null) tpsMonitor.stop();
        });
        stopQuietly("PerformanceAnalyzer", () -> {
            if (performanceAnalyzer != null) performanceAnalyzer.stop();
        });
        stopQuietly("RamFixer", () -> {
            if (ramFixerModule != null) ramFixerModule.stop();
        });
        stopQuietly("EntityCulling", () -> {
            if (entityCullingModule != null) entityCullingModule.stop();
        });
        stopQuietly("ArmorStand", () -> {
            if (armorStandModule != null) armorStandModule.stop();
        });
        stopQuietly("MobStacker", () -> {
            if (mobStackerModule != null) mobStackerModule.stop();
        });
        stopQuietly("PhysicsOptimization", () -> {
            if (physicsModule != null) physicsModule.stop();
        });
        stopQuietly("TNTProtection", () -> {
            if (tntModule != null) tntModule.stop();
        });
        stopQuietly("EntityAIOptimization", () -> {
            if (entityAIModule != null) entityAIModule.stop();
        });
        stopQuietly("ItemStacker", () -> {
            if (itemStackerModule != null) itemStackerModule.stop();
        });
        stopQuietly("ItemExpiry", () -> {
            if (itemExpiryModule != null) itemExpiryModule.stop();
        });
        stopQuietly("NetherChunkProtection", () -> {
            if (netherChunkModule != null) netherChunkModule.stop();
        });
        stopQuietly("FluidFloodProtection", () -> {
            if (fluidFloodModule != null) fluidFloodModule.stop();
        });
        stopQuietly("RedstoneLagDetector", () -> {
            if (redstoneLagDetectorModule != null) redstoneLagDetectorModule.shutdown();
        });
        stopQuietly("PluginLagWatcher", () -> {
            if (pluginWatcherModule != null) pluginWatcherModule.stop();
        });
        stopQuietly("NettyProtection", () -> {
            if (nettyProtectionModule != null) nettyProtectionModule.stop();
        });
        stopQuietly("DupeProtection", () -> {
            if (dupeProtectionModule != null) dupeProtectionModule.stop();
        });

        if (cacheTrimTask != null) {
            cacheTrimTask.cancel();
            cacheTrimTask = null;
        }
        if (schedulerAdapter != null) {
            schedulerAdapter.cancelAll();
        }

        AdventureText.clearCache();
        me.nolag.commands.CommandCooldowns.clear();
        ModuleStatusRegistry.invalidateCache();
        PlatformDetector.resetCache();
        getLogger().info("NoLag-Ultimate disabled cleanly.");
    }

    @Override
    public void saveConfig() {
        final String yamlContent;
        final long sequence;
        synchronized (configMemoryLock) {
            yamlContent = getConfig().saveToString();
            sequence = configSaveSequence.incrementAndGet();
        }
        dispatchConfigWrite(yamlContent, sequence);
    }

    @Override
    public void reloadConfig() {
        File configFile = new File(getDataFolder(), "config.yml");
        String rawYaml = null;
        YamlConfiguration parsedConfig = null;
        try {
            rawYaml = readOrCreateConfigString(configFile);
            parsedConfig = new YamlConfiguration();
            parsedConfig.loadFromString(rawYaml);
        } catch (IOException | InvalidConfigurationException | RuntimeException exception) {
            getLogger().warning("Failed to load config.yml cleanly during reload: " + exception.getMessage());
        }
        YamlConfiguration defaultConfig = loadEmbeddedDefaults();
        synchronized (configMemoryLock) {
            if (rawYaml != null && parsedConfig != null) {
                var config = getConfig();
                applyParsedConfiguration(config, rawYaml, parsedConfig);
                if (defaultConfig != null) {
                    config.setDefaults(defaultConfig);
                }
            } else {
                super.reloadConfig();
            }
            refreshMessageSettingsUnsafe();
        }
    }

    public MessageSettings getMessageSettings() {
        return messageSettings;
    }

    private void refreshMessageSettings() {
        synchronized (configMemoryLock) {
            refreshMessageSettingsUnsafe();
        }
    }

    private void refreshMessageSettingsUnsafe() {
        var config = getConfig();
        String prefix = config.getString("messages.prefix", Chat.DEFAULT_PREFIX);
        if (prefix == null || prefix.isEmpty()) {
            prefix = Chat.DEFAULT_PREFIX;
        }
        String noPermission = config.getString("messages.no-permission", Chat.DEFAULT_NO_PERMISSION);
        if (noPermission == null || noPermission.isEmpty()) {
            noPermission = Chat.DEFAULT_NO_PERMISSION;
        }
        String reloadSuccess = config.getString("messages.reload-success", "&aConfiguration successfully reloaded!");
        if (reloadSuccess == null || reloadSuccess.isEmpty()) {
            reloadSuccess = "&aConfiguration successfully reloaded!";
        }
        this.messageSettings = new MessageSettings(prefix, noPermission, reloadSuccess);
    }

    public void saveConfigAsync() {
        if (schedulerAdapter != null && isEnabled() && !schedulerAdapter.isGlobalThread()) {
            TaskHandle marshalTask = schedulerAdapter.runGlobal(this::captureAndWriteConfigAsync);
            if (marshalTask != null && !marshalTask.isCancelled()) {
                return;
            }
        }
        captureAndWriteConfigAsync();
    }

    private void captureAndWriteConfigAsync() {
        final String yamlContent;
        final long sequence;
        synchronized (configMemoryLock) {
            yamlContent = getConfig().saveToString();
            sequence = configSaveSequence.incrementAndGet();
        }
        dispatchConfigWrite(yamlContent, sequence);
    }

    private void dispatchConfigWrite(String yamlContent, long sequence) {
        File configFile = new File(getDataFolder(), "config.yml");
        if (schedulerAdapter == null || !isEnabled()) {
            writeConfigString(configFile, yamlContent, sequence);
            return;
        }
        var task = schedulerAdapter.runAsync(() -> writeConfigString(configFile, yamlContent, sequence));
        if (task == null || task.isCancelled()) {
            writeConfigString(configFile, yamlContent, sequence);
        }
    }

    private void writeConfigString(File configFile, String yamlContent, long sequence) {
        synchronized (configDiskLock) {
            if (sequence < latestWrittenSaveSequence.get()) {
                return;
            }

            Path target = configFile.toPath();
            Path parent = target.getParent();
            Path temporary = null;
            try {
                if (parent != null) {
                    Files.createDirectories(parent);
                    temporary = Files.createTempFile(parent, "config.yml-", ".tmp");
                } else {
                    temporary = Files.createTempFile("nolag-config-", ".tmp");
                }

                Files.writeString(temporary, yamlContent, StandardCharsets.UTF_8);
                try {
                    Files.move(temporary, target,
                            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
                }
                latestWrittenSaveSequence.accumulateAndGet(sequence, Math::max);
            } catch (IOException | RuntimeException exception) {
                getLogger().log(Level.WARNING, "Failed to save config.yml asynchronously", exception);
            } finally {
                if (temporary != null) {
                    try {
                        Files.deleteIfExists(temporary);
                    } catch (IOException ignored) {
                    }
                }
            }
        }
    }

    private String readOrCreateConfigString(File configFile) throws IOException {
        synchronized (configDiskLock) {
            if (!configFile.exists()) {
                File parent = configFile.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                }
                try (InputStream defaults = getResource("config.yml")) {
                    String defaultYaml = defaults == null
                            ? ""
                            : new String(defaults.readAllBytes(), StandardCharsets.UTF_8);
                    Files.writeString(configFile.toPath(), defaultYaml, StandardCharsets.UTF_8);
                    return defaultYaml;
                }
            }
            return Files.readString(configFile.toPath(), StandardCharsets.UTF_8);
        }
    }

    private YamlConfiguration loadEmbeddedDefaults() {
        try (InputStream defaultsStream = getResource("config.yml")) {
            if (defaultsStream == null) {
                return null;
            }
            try (InputStreamReader reader = new InputStreamReader(defaultsStream, StandardCharsets.UTF_8)) {
                return YamlConfiguration.loadConfiguration(reader);
            }
        } catch (IOException | RuntimeException exception) {
            getLogger().warning("Failed to read embedded config.yml defaults: " + exception.getMessage());
            return null;
        }
    }

    public void reloadPluginConfigAsync(Consumer<Boolean> completionCallback) {
        if (!isEnabled() || schedulerAdapter == null) {
            marshalReloadCallback(completionCallback, false);
            return;
        }
        long now = System.nanoTime();
        ReloadLock current = reloadLock.get();
        if (current != null && now - current.startedAtNanos() < RELOAD_LOCK_STALE_NANOS) {
            marshalReloadCallback(completionCallback, false);
            return;
        }
        ReloadLock acquired = new ReloadLock(reloadSequence.incrementAndGet(), now);
        if (!reloadLock.compareAndSet(current, acquired)) {
            marshalReloadCallback(completionCallback, false);
            return;
        }
        File configFile = new File(getDataFolder(), "config.yml");
        var asyncTask = schedulerAdapter.runAsync(() -> {
            boolean dispatchedApply = false;
            try {
                String rawYaml;
                YamlConfiguration parsedConfig;
                YamlConfiguration defaultConfig;
                try {
                    rawYaml = readOrCreateConfigString(configFile);
                    parsedConfig = new YamlConfiguration();
                    parsedConfig.loadFromString(rawYaml);
                    defaultConfig = loadEmbeddedDefaults();
                } catch (IOException | InvalidConfigurationException | RuntimeException exception) {
                    getLogger().warning("Failed to load config.yml asynchronously: " + exception.getMessage());
                    reloadLock.compareAndSet(acquired, null);
                    marshalReloadCallback(completionCallback, false);
                    return;
                }

                var applyTask = schedulerAdapter.runGlobal(() -> {
                    boolean succeeded = false;
                    try {
                        if (isEnabled()) {
                            String migratedYaml = null;
                            long migratedSeq = 0L;
                            synchronized (configMemoryLock) {
                                var config = getConfig();
                                applyParsedConfiguration(config, rawYaml, parsedConfig);
                                if (defaultConfig != null) {
                                    config.setDefaults(defaultConfig);
                                }
                                if (runConfigMigrations()) {
                                    migratedYaml = config.saveToString();
                                    migratedSeq = configSaveSequence.incrementAndGet();
                                }
                                refreshMessageSettingsUnsafe();
                            }
                            if (migratedYaml != null) {
                                dispatchConfigWrite(migratedYaml, migratedSeq);
                            }
                            applyReloadedModules();
                            succeeded = true;
                        }
                    } catch (RuntimeException exception) {
                        getLogger().warning("Failed to apply reloaded config.yml: " + exception.getMessage());
                    } finally {
                        reloadLock.compareAndSet(acquired, null);
                    }
                    completeReloadCallback(completionCallback, succeeded);
                });
                if (applyTask != null && !applyTask.isCancelled()) {
                    dispatchedApply = true;
                } else {
                    reloadLock.compareAndSet(acquired, null);
                    marshalReloadCallback(completionCallback, false);
                }
            } finally {
                if (!dispatchedApply) {
                    reloadLock.compareAndSet(acquired, null);
                }
            }
        });
        if (asyncTask == null || asyncTask.isCancelled()) {
            reloadLock.compareAndSet(acquired, null);
            marshalReloadCallback(completionCallback, false);
        }
    }

    static void applyParsedConfiguration(FileConfiguration target, String rawYaml, YamlConfiguration fallbackSnapshot) {
        if (target == null) {
            return;
        }
        if (rawYaml != null) {
            try {
                target.loadFromString(rawYaml);
                return;
            } catch (InvalidConfigurationException ignored) {
            }
        }
        if (fallbackSnapshot == null) {
            return;
        }
        for (String staleKey : new ArrayList<>(target.getKeys(false))) {
            target.set(staleKey, null);
        }
        for (String path : fallbackSnapshot.getKeys(true)) {
            if (fallbackSnapshot.isConfigurationSection(path)) {
                continue;
            }
            Object value = fallbackSnapshot.get(path);
            if (value != null) {
                target.set(path, value);
            }
        }
    }

    private void marshalReloadCallback(Consumer<Boolean> completionCallback, boolean success) {
        if (completionCallback == null) {
            return;
        }
        if (schedulerAdapter != null && isEnabled()) {
            TaskHandle handle = schedulerAdapter.runGlobal(() -> completionCallback.accept(success));
            if (handle != null && !handle.isCancelled()) {
                return;
            }
        }
        getLogger().fine("Reload callback was not dispatched because no safe server scheduler is available.");
    }

    private void completeReloadCallback(Consumer<Boolean> completionCallback, boolean success) {
        if (completionCallback != null) {
            completionCallback.accept(success);
        }
    }

    public void reloadPluginConfig() {
        reloadConfig();
        String migratedYaml = null;
        long migratedSeq = 0L;
        synchronized (configMemoryLock) {
            if (runConfigMigrations()) {
                migratedYaml = getConfig().saveToString();
                migratedSeq = configSaveSequence.incrementAndGet();
            }
        }
        if (migratedYaml != null) {
            dispatchConfigWrite(migratedYaml, migratedSeq);
        }
        applyReloadedModules();
    }

    private void applyReloadedModules() {
        AdventureText.clearCache();
        refreshMessageSettings();
        ModuleStatusRegistry.invalidateCache();
        final int cooldownCacheSize;
        synchronized (configMemoryLock) {
            cooldownCacheSize = getConfig().getInt("settings.command-cooldown-cache-size", 512);
        }
        me.nolag.commands.CommandCooldowns.configure(cooldownCacheSize);
        if (tpsMonitor != null) {
            tpsMonitor.reload();
        }
        if (performanceAnalyzer != null) {
            performanceAnalyzer.reload();
        }
        if (ramFixerModule != null) {
            ramFixerModule.reload();
        }
        if (entityCullingModule != null) {
            entityCullingModule.reload();
        }
        if (mobStackerModule != null) {
            mobStackerModule.reload();
        }
        if (chunkModule != null) {
            chunkModule.reload();
        }
        if (entityAIModule != null) {
            entityAIModule.reload();
        }
        if (itemExpiryModule != null) {
            itemExpiryModule.reload();
        }
        if (itemStackerModule != null) {
            itemStackerModule.reload();
        }
        if (physicsModule != null) {
            physicsModule.reload();
        }
        if (tntModule != null) {
            tntModule.reload();
        }
        if (armorStandModule != null) {
            armorStandModule.reload();
        }
        if (worldModule != null) {
            worldModule.reload();
        }
        if (commandSecurityModule != null) {
            commandSecurityModule.reload();
        }
        if (netherChunkModule != null) {
            netherChunkModule.reload();
        }
        if (fluidFloodModule != null) {
            fluidFloodModule.reload();
        }
        if (redstoneLagDetectorModule != null) {
            redstoneLagDetectorModule.reload();
        }
        if (pluginWatcherModule != null) {
            pluginWatcherModule.reload();
        }
        if (nettyProtectionModule != null) {
            nettyProtectionModule.reload();
        }
        if (antiCheatModule != null) antiCheatModule.reload();
        if (dupeProtectionModule != null) dupeProtectionModule.reload();
        refreshFallbackCacheTrimTask();
    }

    private void refreshFallbackCacheTrimTask() {
        if (!isEnabled() || schedulerAdapter == null) {
            if (cacheTrimTask != null) {
                cacheTrimTask.cancel();
                cacheTrimTask = null;
            }
            return;
        }
        if (ramFixerModule != null && ramFixerModule.isEnabled()) {
            if (cacheTrimTask != null) {
                cacheTrimTask.cancel();
                cacheTrimTask = null;
            }
            return;
        }
        if (cacheTrimTask == null || cacheTrimTask.isCancelled()) {
            cacheTrimTask = schedulerAdapter.runGlobalTimer(this::trimModuleCaches, 600L, 600L);
        }
    }

    public int trimModuleCaches() {
        List<IntSupplier> trimSteps = buildTrimSteps();
        int stepCount = trimSteps.size();
        if (stepCount == 0) {
            return 0;
        }
        int startIndex = Math.floorMod(cacheTrimCursor, stepCount);
        long startNanos = System.nanoTime();
        int removed = 0;
        int executed = 0;
        while (executed < stepCount) {
            int index = (startIndex + executed) % stepCount;
            removed += Math.max(0, trimSteps.get(index).getAsInt());
            executed++;
            if (executed < stepCount && (System.nanoTime() - startNanos) >= CACHE_TRIM_BUDGET_NANOS) {
                break;
            }
        }
        cacheTrimCursor = (startIndex + executed) % stepCount;
        return Math.max(0, removed);
    }

    private List<IntSupplier> buildTrimSteps() {
        List<IntSupplier> steps = new ArrayList<>(11);
        if (itemExpiryModule != null) {
            steps.add(itemExpiryModule::trimCaches);
        }
        if (worldModule != null) {
            steps.add(worldModule::trimCaches);
        }
        if (dupeProtectionModule != null) {
            steps.add(dupeProtectionModule::trimCaches);
        }
        if (tntModule != null) {
            steps.add(tntModule::trimCaches);
        }
        if (redstoneLagDetectorModule != null) {
            steps.add(redstoneLagDetectorModule::trimCaches);
        }
        if (physicsModule != null) {
            steps.add(physicsModule::trimCaches);
        }
        if (armorStandModule != null) {
            steps.add(armorStandModule::trimCaches);
        }
        if (schedulerAdapter == null || !schedulerAdapter.isFolia()) {
            if (fluidFloodModule != null) {
                steps.add(fluidFloodModule::trimCaches);
            }
            if (netherChunkModule != null) {
                steps.add(netherChunkModule::trimCaches);
            }
            if (entityCullingModule != null) {
                steps.add(entityCullingModule::trimCaches);
            }
            if (chunkModule != null) {
                steps.add(chunkModule::trimCaches);
            }
        }
        return steps;
    }

    private void stopQuietly(String moduleName, Runnable stopAction) {
        try {
            stopAction.run();
        } catch (RuntimeException | LinkageError exception) {
            getLogger().warning("Failed to stop " + moduleName + " cleanly: " + exception.getMessage());
        }
    }

    public Component color(String text) {
        return AdventureText.deserialize(text);
    }

    public SchedulerAdapter getSchedulerAdapter() {
        return schedulerAdapter;
    }

    public VersionChecker getVersionChecker() {
        return versionChecker;
    }

    public TPSMonitor getTPSMonitor() {
        return tpsMonitor;
    }

    public PerformanceImpactAnalyzer getPerformanceAnalyzer() {
        return performanceAnalyzer;
    }

    public RamFixerModule getRamFixerModule() {
        return ramFixerModule;
    }

    public EntityCullingModule getEntityCullingModule() {
        return entityCullingModule;
    }

    public MobStackerModule getMobStackerModule() {
        return mobStackerModule;
    }

    public ItemStackerModule getItemStackerModule() {
        return itemStackerModule;
    }

    public ItemExpiryModule getItemExpiryModule() {
        return itemExpiryModule;
    }

    public ChunkOptimizationModule getChunkModule() {
        return chunkModule;
    }

    public PhysicsOptimizationModule getPhysicsModule() {
        return physicsModule;
    }

    public TNTProtectionModule getTntModule() {
        return tntModule;
    }

    public ArmorStandModule getArmorStandModule() {
        return armorStandModule;
    }

    public WorldOptimizationModule getWorldModule() {
        return worldModule;
    }

    public CommandSecurityModule getCommandSecurityModule() {
        return commandSecurityModule;
    }

    public EntityAIOptimizationModule getEntityAIModule() {
        return entityAIModule;
    }

    public DashboardGUI getDashboardGUI() {
        return dashboardGUI;
    }

    public NetherChunkProtectionModule getNetherChunkModule() {
        return netherChunkModule;
    }

    public FluidFloodProtectionModule getFluidFloodModule() {
        return fluidFloodModule;
    }

    public RedstoneLagDetectorModule getRedstoneLagDetectorModule() {
        return redstoneLagDetectorModule;
    }

    public PluginLagWatcherModule getPluginWatcherModule() {
        return pluginWatcherModule;
    }

    public NettyProtectionModule getNettyProtectionModule() {
        return nettyProtectionModule;
    }

    public AntiCheatModule getAntiCheatModule() {
        return antiCheatModule;
    }

    public DupeProtectionModule getDupeProtectionModule() {
        return dupeProtectionModule;
    }

    public Metrics getMetrics() {
        return metrics;
    }

}
