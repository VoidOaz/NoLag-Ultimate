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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import me.nolag.platform.SchedulerAdapter.TaskHandle;
import org.bukkit.Bukkit;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

public final class NoLag extends JavaPlugin {

    private static final int ANTICHEAT_CONFIG_VERSION = 2;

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
    private final Object configFileLock = new Object();
    private final AtomicBoolean reloadInProgress = new AtomicBoolean();
    private final AtomicLong configSaveSequence = new AtomicLong();
    private final AtomicLong latestWrittenSaveSequence = new AtomicLong();
    private TaskHandle cacheTrimTask;

    @Override
    public void onEnable() {
        if (!PlatformDetector.enforceSupportedPlatform(this)) {
            return;
        }

        var detectedPlatform = PlatformDetector.detect();
        getLogger().info("Detected server platform: " + PlatformDetector.getPlatformName(detectedPlatform));

        this.schedulerAdapter = new SchedulerAdapter(this);
        if (this.schedulerAdapter.isFolia() && !this.schedulerAdapter.isFoliaSchedulerReady()) {
            getLogger().severe("Folia scheduler bridge could not be initialized; disabling NoLag to avoid unsafe cross-region operations.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        if (this.schedulerAdapter.isFolia()) {
            getLogger().info("Folia scheduler bridge is active. Mob stacking is disabled until chunk discovery can use a region-owned index.");
            getLogger().info("Folia item stacking is disabled because cross-region item access cannot be guaranteed safe.");
            getLogger().warning("Folia-safe profile: RamFixer cache trimming uses concurrent state and chunk checks run on owning region schedulers; unrelated full-world entity sweeps remain disabled where their state is not region-partitioned.");
        }

        this.versionChecker = new VersionChecker();
        if (!versionChecker.isSupported()) {
            getLogger().warning("=========================================================");
            getLogger().warning(" [NoLag-Ultimate] UNTESTED MINECRAFT VERSION DETECTED!");
            getLogger().warning(" Detected Version: " + versionChecker.getServerVersionString());
            getLogger().warning(" Server/API compatibility is not verified; test in staging before production.");
            getLogger().warning(" Netty packet guarding falls back to the reflective adapter; check /nolag netty after startup.");
            getLogger().warning("=========================================================");
        }

        saveDefaultConfig();
        boolean configMigrated = migrateLegacyChunkSettings();
        configMigrated |= migrateAntiCheatSettings();
        configMigrated |= migrateLegacyRamFixerSettings();
        configMigrated |= migrateLegacyFeatureFlags();
        configMigrated |= removeUnsupportedFeatureSettings();
        if (configMigrated) {
            saveConfig();
        }

        this.tpsMonitor = new TPSMonitor(this);
        this.tpsMonitor.start();
        this.performanceAnalyzer = new PerformanceImpactAnalyzer(this);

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
        pm.registerEvents(worldModule, this);
        pm.registerEvents(commandSecurityModule, this);
        pm.registerEvents(entityAIModule, this);
        pm.registerEvents(dashboardGUI, this);
        pm.registerEvents(netherChunkModule, this);
        pm.registerEvents(fluidFloodModule, this);
        fluidFloodModule.start();
        pm.registerEvents(redstoneLagDetectorModule, this);
        pm.registerEvents(nettyProtectionModule, this);
        pm.registerEvents(antiCheatModule.getAutoTotemCheck(), this);
        pm.registerEvents(antiCheatModule.getBoatFlyCheck(), this);
        pm.registerEvents(antiCheatModule.getSpeedCheck(), this);
        pm.registerEvents(antiCheatModule.getReachCheck(), this);
        pm.registerEvents(dupeProtectionModule, this);

        chunkModule.startTasks();
        entityCullingModule.startTask();
        mobStackerModule.startTask();
        entityAIModule.startTask();
        pluginWatcherModule.start();
        this.itemExpiryModule.start();
        refreshFallbackCacheTrimTask();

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

        try {
            getServer().getMessenger().registerOutgoingPluginChannel(this, "BungeeCord");
        } catch (RuntimeException ignored) {}

        getLogger().info("=========================================================");
        getLogger().info(" NoLag-Ultimate v" + getPluginMeta().getVersion() + " successfully activated!");
        getLogger().info(" Running on MC " + versionChecker.getServerVersionString() + " (" + PlatformDetector.getPlatformName(detectedPlatform) + " Optimized)");
        getLogger().info(" Core optimization layers are active; platform-specific features use safe fallbacks.");
        getLogger().info("=========================================================");
    }

    private boolean migrateLegacyChunkSettings() {
        var config = getConfig();
        boolean legacyChunkConfig = config.contains("chunk-optimizer.min-chunks")
                || config.contains("chunk-optimizer.max-chunks")
                || config.contains("chunk-optimizer.async-chunk-prioritization")
                || config.contains("optimization.chunk-cleaner")
                || config.contains("settings.view-distance");
        if (!legacyChunkConfig) {
            return false;
        }

        if (!config.isSet("chunk-optimizer.enabled")) {
            config.set("chunk-optimizer.enabled", true);
        }
        config.set("chunk-optimizer.min-chunks", null);
        config.set("chunk-optimizer.max-chunks", null);
        config.set("chunk-optimizer.direction-bias-enabled", null);
        config.set("chunk-optimizer.speed-reduction", null);
        config.set("chunk-optimizer.fast-travel-threshold", null);
        config.set("chunk-optimizer.max-step-per-cycle", null);
        config.set("chunk-optimizer.hysteresis-chunks", null);
        config.set("chunk-optimizer.rate-limit-enabled", null);
        config.set("chunk-optimizer.min-step-cycles", null);
        config.set("chunk-optimizer.async-chunk-prioritization", null);
        config.set("chunk-optimizer.bias-interval-ticks", null);
        config.set("chunk-optimizer.manage-simulation-distance", null);
        config.set("settings.view-distance", null);
        config.set("optimization.chunk-cleaner", null);
        config.set("features.dynamic-view-distance", null);
        getLogger().info("Migrated legacy chunk settings; preserved the configured chunk-optimizer.enabled value.");
        return true;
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
        if (chunkModule != null) {
            chunkModule.awaitPendingShutdownRestore(250L);
        }
        if (schedulerAdapter != null) {
            schedulerAdapter.cancelAll();
        }

        try {
            getServer().getMessenger().unregisterOutgoingPluginChannel(this);
        } catch (RuntimeException ignored) {}

        getLogger().info("NoLag-Ultimate disabled cleanly.");
    }

    @Override
    public void saveConfig() {
        synchronized (this) {
            synchronized (configFileLock) {
                long sequence = configSaveSequence.incrementAndGet();
                super.saveConfig();
                latestWrittenSaveSequence.accumulateAndGet(sequence, Math::max);
            }
        }
    }

    @Override
    public void reloadConfig() {
        synchronized (this) {
            synchronized (configFileLock) {
                super.reloadConfig();
            }
        }
    }

    public void saveConfigAsync() {
        String yamlContent;
        long sequence;
        synchronized (this) {
            synchronized (configFileLock) {
                yamlContent = getConfig().saveToString();
                sequence = configSaveSequence.incrementAndGet();
            }
        }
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
        synchronized (configFileLock) {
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
                latestWrittenSaveSequence.set(sequence);
            } catch (IOException | RuntimeException exception) {
                getLogger().warning("Failed to save config.yml asynchronously: " + exception.getMessage());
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
        synchronized (configFileLock) {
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
        if (!reloadInProgress.compareAndSet(false, true)) {
            marshalReloadCallback(completionCallback, false);
            return;
        }
        File configFile = new File(getDataFolder(), "config.yml");
        var asyncTask = schedulerAdapter.runAsync(() -> {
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
                reloadInProgress.set(false);
                marshalReloadCallback(completionCallback, false);
                return;
            }

            var applyTask = schedulerAdapter.runGlobal(() -> {
                boolean succeeded = false;
                try {
                    if (isEnabled()) {
                        synchronized (this) {
                            synchronized (configFileLock) {
                                var config = getConfig();
                                applyParsedConfiguration(config, parsedConfig);
                                if (defaultConfig != null) {
                                    config.setDefaults(defaultConfig);
                                }
                                if (migrateAntiCheatSettings() | migrateLegacyFeatureFlags()
                                        | removeUnsupportedFeatureSettings()) {
                                    saveConfigAsync();
                                }
                            }
                            applyReloadedModules();
                        }
                        succeeded = true;
                    }
                } catch (RuntimeException exception) {
                    getLogger().warning("Failed to apply reloaded config.yml: " + exception.getMessage());
                } finally {
                    reloadInProgress.set(false);
                }
                completeReloadCallback(completionCallback, succeeded);
            });
            if (applyTask == null || applyTask.isCancelled()) {
                reloadInProgress.set(false);
                marshalReloadCallback(completionCallback, false);
            }
        });
        if (asyncTask == null || asyncTask.isCancelled()) {
            reloadInProgress.set(false);
            marshalReloadCallback(completionCallback, false);
        }
    }

    private static void applyParsedConfiguration(FileConfiguration target, YamlConfiguration snapshot) {
        if (target == null || snapshot == null) {
            return;
        }
        for (String staleKey : new ArrayList<>(target.getKeys(false))) {
            target.set(staleKey, null);
        }
        for (String path : snapshot.getKeys(true)) {
            if (snapshot.isConfigurationSection(path)) {
                continue;
            }
            Object value = snapshot.get(path);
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

    public synchronized void reloadPluginConfig() {
        reloadConfig();
        if (migrateAntiCheatSettings() | migrateLegacyFeatureFlags() | removeUnsupportedFeatureSettings()) {
            saveConfigAsync();
        }
        applyReloadedModules();
    }

    private void applyReloadedModules() {
        me.nolag.commands.CommandCooldowns.configure(
                getConfig().getInt("settings.command-cooldown-cache-size", 512));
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
        int removed = 0;
        if (itemExpiryModule != null) {
            removed += itemExpiryModule.trimCaches();
        }
        if (worldModule != null) {
            removed += worldModule.trimCaches();
        }
        if (dupeProtectionModule != null) {
            removed += dupeProtectionModule.trimCaches();
        }
        if (tntModule != null) {
            removed += tntModule.trimCaches();
        }
        if (redstoneLagDetectorModule != null) {
            removed += redstoneLagDetectorModule.trimCaches();
        }
        if (armorStandModule != null) {
            removed += armorStandModule.trimCaches();
        }
        if (schedulerAdapter == null || !schedulerAdapter.isFolia()) {
            if (fluidFloodModule != null) {
                removed += fluidFloodModule.trimCaches();
            }
            if (netherChunkModule != null) {
                removed += netherChunkModule.trimCaches();
            }
            if (entityCullingModule != null) {
                removed += entityCullingModule.trimCaches();
            }
            if (chunkModule != null) {
                removed += chunkModule.trimCaches();
            }
        }
        return Math.max(0, removed);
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
