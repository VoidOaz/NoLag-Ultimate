package me.nolag;

import me.nolag.commands.Chat;
import me.nolag.commands.NoLagCommand;
import me.nolag.commands.WorldStatsCache;
import me.nolag.config.ConfigIOStore;
import me.nolag.config.ConfigMigrationService;
import me.nolag.gui.DashboardGUI;
import me.nolag.modules.anticheat.AntiCheatModule;
import me.nolag.modules.antidupe.DupeProtectionModule;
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
import me.nolag.modules.plugins.PluginLagWatcherModule;
import me.nolag.modules.ramfixer.RamFixerModule;
import me.nolag.modules.redstone.RedstoneLagDetectorModule;
import me.nolag.modules.tnt.TNTProtectionModule;
import me.nolag.modules.world.WorldOptimizationModule;
import me.nolag.performance.PerformanceImpactAnalyzer;
import me.nolag.platform.PlatformDetector;
import me.nolag.platform.SchedulerAdapter;
import me.nolag.platform.SchedulerAdapter.TaskHandle;
import me.nolag.status.ModuleStatusRegistry;
import me.nolag.text.AdventureText;
import me.nolag.tps.TPSMonitor;
import me.nolag.version.VersionChecker;
import net.kyori.adventure.text.Component;
import org.bstats.bukkit.Metrics;
import org.bstats.charts.SimplePie;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;

public final class NoLag extends JavaPlugin {

    private static final long RELOAD_LOCK_STALE_NANOS = 30_000_000_000L;
    private static final long CACHE_TRIM_BUDGET_NANOS = 2_000_000L;
    private static final String DEFAULT_RELOAD_SUCCESS = "&aConfiguration successfully reloaded!";

    public record MessageSettings(String prefix, String noPermission, String reloadSuccess) { }

    record ReloadLock(long token, long startedAtNanos) { }

    record TrimStep(String name, IntSupplier action) { }

    static final class TrimExecutionState {
        int cursor;
    }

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
    private final WorldStatsCache worldStatsCache = new WorldStatsCache();
    private final ConfigIOStore configStore = new ConfigIOStore();
    private final Object configMemoryLock = new Object();
    private final Object reloadApplyMonitor = new Object();
    private final AtomicReference<ReloadLock> reloadLock = new AtomicReference<>();
    private final AtomicLong reloadSequence = new AtomicLong();
    private final Set<String> failedStartupModules = Collections.synchronizedSet(new LinkedHashSet<>());
    private final ReentrantLock cacheTrimLock = new ReentrantLock();
    private final AtomicInteger cacheTrimCursor = new AtomicInteger();
    private volatile FileConfiguration activeConfig;
    private volatile boolean lastConfigLoadHealthy;
    private volatile boolean startupCompleted;
    private volatile boolean shuttingDown;
    private volatile MessageSettings messageSettings = new MessageSettings(
            Chat.DEFAULT_PREFIX,
            Chat.DEFAULT_NO_PERMISSION,
            DEFAULT_RELOAD_SUCCESS
    );
    private TaskHandle cacheTrimTask;

    @Override
    public void onEnable() {
        this.startupCompleted = false;
        this.shuttingDown = false;
        this.failedStartupModules.clear();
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
        this.startupCompleted = true;

        String version = getPluginVersion();
        getLogger().info("=========================================================");
        if (failedStartupModules.isEmpty()) {
            getLogger().info(" NoLag-Ultimate v" + version + " successfully activated!");
        } else {
            getLogger().warning(" NoLag-Ultimate v" + version + " activated with degraded modules ("
                    + String.join(", ", failedStartupModules) + "); check earlier errors.");
        }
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
        reloadConfigInternal();
        boolean migratedInitial = false;
        if (lastConfigLoadHealthy) {
            synchronized (configMemoryLock) {
                FileConfiguration current = getConfig();
                YamlConfiguration workingCopy = ConfigIOStore.cloneWithDefaults(current);
                migratedInitial = runConfigMigrations(workingCopy);
                if (migratedInitial) {
                    this.activeConfig = workingCopy;
                }
            }
            if (migratedInitial) {
                saveConfig();
            }
        } else {
            getLogger().warning("Skipping config migrations and saving on startup because config.yml could not be parsed cleanly.");
        }
        refreshMessageSettings();
        final int cooldownCacheSize;
        synchronized (configMemoryLock) {
            cooldownCacheSize = getConfig().getInt("settings.command-cooldown-cache-size", 512);
        }
        me.nolag.commands.CommandCooldowns.configure(cooldownCacheSize);

        this.tpsMonitor = initModuleSafely("TPSMonitor", () -> {
            TPSMonitor monitor = new TPSMonitor(this);
            monitor.start();
            return monitor;
        });
        this.performanceAnalyzer = initModuleSafely("PerformanceImpactAnalyzer", () -> new PerformanceImpactAnalyzer(this));
        return true;
    }

    private <T> T initModuleSafely(String moduleName, Supplier<T> factory) {
        try {
            return factory.get();
        } catch (RuntimeException | LinkageError exception) {
            failedStartupModules.add(moduleName);
            getLogger().log(Level.SEVERE, "Failed to initialize module " + moduleName + "; continuing without it.", exception);
            return null;
        }
    }

    private void runModuleActionSafely(String moduleName, String phase, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException | LinkageError exception) {
            failedStartupModules.add(moduleName);
            getLogger().log(Level.SEVERE, "Failed during " + phase + " for module " + moduleName + "; continuing.", exception);
        }
    }

    private void initializeModules() {
        this.ramFixerModule = initModuleSafely("RamFixer", () -> new RamFixerModule(this));
        this.entityCullingModule = initModuleSafely("EntityCulling", () -> new EntityCullingModule(this));
        this.mobStackerModule = initModuleSafely("MobStacker", () -> new MobStackerModule(this));
        this.itemStackerModule = initModuleSafely("ItemStacker", () -> new ItemStackerModule(this));
        this.itemExpiryModule = initModuleSafely("ItemExpiry", () -> new ItemExpiryModule(this));
        this.chunkModule = initModuleSafely("ChunkOptimization", () -> new ChunkOptimizationModule(this));
        this.physicsModule = initModuleSafely("PhysicsOptimization", () -> new PhysicsOptimizationModule(this));
        this.tntModule = initModuleSafely("TNTProtection", () -> new TNTProtectionModule(this));
        this.armorStandModule = initModuleSafely("ArmorStand", () -> new ArmorStandModule(this));
        this.worldModule = initModuleSafely("WorldOptimization", () -> new WorldOptimizationModule(this));
        this.commandSecurityModule = initModuleSafely("CommandSecurity", () -> new CommandSecurityModule(this));
        this.entityAIModule = initModuleSafely("EntityAIOptimization", () -> new EntityAIOptimizationModule(this));
        this.dashboardGUI = initModuleSafely("DashboardGUI", () -> new DashboardGUI(this));
        this.netherChunkModule = initModuleSafely("NetherChunkProtection", () -> new NetherChunkProtectionModule(this));
        this.fluidFloodModule = initModuleSafely("FluidFloodProtection", () -> new FluidFloodProtectionModule(this));
        this.redstoneLagDetectorModule = initModuleSafely("RedstoneLagDetector", () -> new RedstoneLagDetectorModule(this, this.schedulerAdapter));
        this.pluginWatcherModule = initModuleSafely("PluginLagWatcher", () -> new PluginLagWatcherModule(this));
        this.nettyProtectionModule = initModuleSafely("NettyProtection", () -> new NettyProtectionModule(this));
        this.antiCheatModule = initModuleSafely("AntiCheat", () -> new AntiCheatModule(this));
        this.dupeProtectionModule = initModuleSafely("DupeProtection", () -> new DupeProtectionModule(this));
    }

    private void registerModuleListeners() {
        var pm = getServer().getPluginManager();
        if (ramFixerModule != null) {
            runModuleActionSafely("RamFixer", "listener registration", () -> {
                pm.registerEvents(ramFixerModule, this);
                ramFixerModule.start();
            });
        }
        if (entityCullingModule != null) {
            runModuleActionSafely("EntityCulling", "listener registration", () -> {
                pm.registerEvents(entityCullingModule, this);
                var paperListener = entityCullingModule.createPaperListenerIfSupported();
                if (paperListener != null) {
                    pm.registerEvents(paperListener, this);
                }
            });
        }
        if (mobStackerModule != null) {
            runModuleActionSafely("MobStacker", "listener registration", () -> pm.registerEvents(mobStackerModule, this));
        }
        if (itemStackerModule != null) {
            runModuleActionSafely("ItemStacker", "listener registration", () -> {
                pm.registerEvents(itemStackerModule, this);
                var paperListener = itemStackerModule.createPaperListenerIfSupported();
                if (paperListener != null) {
                    pm.registerEvents(paperListener, this);
                }
            });
        }
        if (itemExpiryModule != null) {
            runModuleActionSafely("ItemExpiry", "listener registration", () -> {
                pm.registerEvents(itemExpiryModule, this);
                var paperListener = itemExpiryModule.createPaperListenerIfSupported();
                if (paperListener != null) {
                    pm.registerEvents(paperListener, this);
                }
            });
        }
        if (chunkModule != null) {
            runModuleActionSafely("ChunkOptimization", "listener registration", () -> pm.registerEvents(chunkModule, this));
        }
        if (physicsModule != null) {
            runModuleActionSafely("PhysicsOptimization", "listener registration", () -> pm.registerEvents(physicsModule, this));
        }
        if (tntModule != null) {
            runModuleActionSafely("TNTProtection", "listener registration", () -> {
                pm.registerEvents(tntModule, this);
                var paperListener = tntModule.createPaperListenerIfSupported();
                if (paperListener != null) {
                    pm.registerEvents(paperListener, this);
                }
            });
        }
        if (armorStandModule != null) {
            runModuleActionSafely("ArmorStand", "listener registration", () -> {
                pm.registerEvents(armorStandModule, this);
                var paperArmorStandListener = armorStandModule.createPaperListenerIfSupported();
                if (paperArmorStandListener != null) {
                    pm.registerEvents(paperArmorStandListener, this);
                }
            });
        }
        if (worldModule != null) {
            runModuleActionSafely("WorldOptimization", "listener registration", () -> pm.registerEvents(worldModule, this));
        }
        if (commandSecurityModule != null) {
            runModuleActionSafely("CommandSecurity", "listener registration", () -> pm.registerEvents(commandSecurityModule, this));
        }
        if (entityAIModule != null) {
            runModuleActionSafely("EntityAIOptimization", "listener registration", () -> pm.registerEvents(entityAIModule, this));
        }
        if (dashboardGUI != null) {
            runModuleActionSafely("DashboardGUI", "listener registration", () -> pm.registerEvents(dashboardGUI, this));
        }
        if (netherChunkModule != null) {
            runModuleActionSafely("NetherChunkProtection", "listener registration", () -> pm.registerEvents(netherChunkModule, this));
        }
        if (fluidFloodModule != null) {
            runModuleActionSafely("FluidFloodProtection", "listener registration", () -> {
                pm.registerEvents(fluidFloodModule, this);
                fluidFloodModule.start();
            });
        }
        if (redstoneLagDetectorModule != null) {
            runModuleActionSafely("RedstoneLagDetector", "listener registration", () -> {
                pm.registerEvents(redstoneLagDetectorModule, this);
                redstoneLagDetectorModule.start();
            });
        }
        if (nettyProtectionModule != null) {
            runModuleActionSafely("NettyProtection", "listener registration", () -> pm.registerEvents(nettyProtectionModule, this));
        }
        if (antiCheatModule != null) {
            runModuleActionSafely("AntiCheat", "listener registration", () -> antiCheatModule.registerListeners(pm));
        }
        if (dupeProtectionModule != null) {
            runModuleActionSafely("DupeProtection", "listener registration", () -> pm.registerEvents(dupeProtectionModule, this));
        }
    }

    private void startModuleTasks() {
        if (chunkModule != null) {
            runModuleActionSafely("ChunkOptimization", "task startup", chunkModule::startTasks);
        }
        if (entityCullingModule != null) {
            runModuleActionSafely("EntityCulling", "task startup", entityCullingModule::startTask);
        }
        if (mobStackerModule != null) {
            runModuleActionSafely("MobStacker", "task startup", mobStackerModule::startTask);
        }
        if (entityAIModule != null) {
            runModuleActionSafely("EntityAIOptimization", "task startup", entityAIModule::startTask);
        }
        if (pluginWatcherModule != null) {
            runModuleActionSafely("PluginLagWatcher", "task startup", pluginWatcherModule::start);
        }
        if (itemExpiryModule != null) {
            runModuleActionSafely("ItemExpiry", "task startup", itemExpiryModule::start);
        }
        runModuleActionSafely("FallbackCacheTrim", "task startup", this::refreshFallbackCacheTrimTask);
    }

    private void setupMetricsAndCommands() {
        syncMetricsWithConfig();

        PluginCommand cmd = getCommand("nolag");
        if (cmd != null) {
            NoLagCommand executor = new NoLagCommand(this);
            cmd.setExecutor(executor);
            cmd.setTabCompleter(executor);
        } else {
            getLogger().warning("Could not register /nolag command because it is missing from plugin.yml.");
        }
    }

    private void syncMetricsWithConfig() {
        boolean bstatsEnabled;
        synchronized (configMemoryLock) {
            bstatsEnabled = getConfig().getBoolean("bstats.enabled", true);
        }
        if (!bstatsEnabled) {
            if (metrics != null) {
                try {
                    metrics.shutdown();
                } catch (RuntimeException | LinkageError ignored) {
                }
                metrics = null;
                getLogger().info("bStats metrics disabled via configuration.");
            }
            return;
        }
        if (metrics != null) {
            return;
        }
        try {
            int bStatsId = 34793;
            this.metrics = new Metrics(this, bStatsId);
            this.metrics.addCustomChart(new SimplePie("server_platform",
                    () -> PlatformDetector.getPlatformName(PlatformDetector.detect())));
            this.metrics.addCustomChart(new SimplePie("folia_enabled",
                    () -> schedulerAdapter != null && schedulerAdapter.isFolia() ? "Folia" : "Non-Folia"));
            this.metrics.addCustomChart(new SimplePie("minecraft_version",
                    () -> versionChecker != null ? versionChecker.getServerVersionString() : "unknown"));
            this.metrics.addCustomChart(new SimplePie("plugin_version", this::getPluginVersion));
            getLogger().info("bStats metrics enabled (Plugin ID: " + bStatsId + ").");
        } catch (RuntimeException | LinkageError t) {
            getLogger().warning("Could not initialize bStats metrics: " + t.getMessage());
        }
    }

    private String getPluginVersion() {
        try {
            return getPluginMeta().getVersion();
        } catch (LinkageError ignored) {
            return getDescription().getVersion();
        }
    }

    private boolean runConfigMigrations(FileConfiguration config) {
        return ConfigMigrationService.runAll(config, getLogger(),
                tag -> configStore.backupConfigBeforeMigration(getDataFolder(), tag, getLogger()));
    }

    static boolean migrateAntiCheatSettings(FileConfiguration config) {
        return ConfigMigrationService.migrateAntiCheatSettings(config);
    }

    @Override
    public void onDisable() {
        boolean wasStarted = this.startupCompleted;
        this.startupCompleted = false;
        this.shuttingDown = true;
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
        File configFile = new File(getDataFolder(), "config.yml");
        configStore.flushPendingWrites(configFile, getLogger());
        if (schedulerAdapter != null) {
            schedulerAdapter.cancelAll();
        }
        configStore.writePendingIfUnwritten(configFile, getLogger());

        AdventureText.clearCache();
        me.nolag.commands.CommandCooldowns.clear();
        ModuleStatusRegistry.invalidateCache();
        PlatformDetector.resetCache();
        if (wasStarted) {
            getLogger().info("NoLag-Ultimate disabled cleanly.");
        } else {
            getLogger().info("NoLag-Ultimate disabled after incomplete startup.");
        }
    }

    @Override
    public FileConfiguration getConfig() {
        FileConfiguration current = activeConfig;
        if (current != null) {
            return current;
        }
        synchronized (configMemoryLock) {
            current = activeConfig;
            if (current == null) {
                reloadConfigInternal();
                current = activeConfig;
                if (current == null) {
                    return new YamlConfiguration();
                }
            }
            return current;
        }
    }

    @Override
    public void saveConfig() {
        final String yamlContent;
        final long sequence;
        synchronized (configMemoryLock) {
            yamlContent = getConfig().saveToString();
            sequence = configStore.nextSaveSequence();
        }
        configStore.saveSync(new File(getDataFolder(), "config.yml"), yamlContent, sequence, getLogger());
    }

    @Override
    public void reloadConfig() {
        reloadConfigInternal();
    }

    private boolean reloadConfigInternal() {
        File configFile = new File(getDataFolder(), "config.yml");
        YamlConfiguration parsedConfig = configStore.parseConfigSnapshotFromDisk(
                configFile, () -> getResource("config.yml"), "reload", getLogger());
        YamlConfiguration defaultConfig = configStore.loadEmbeddedDefaults(() -> getResource("config.yml"), getLogger());
        synchronized (configMemoryLock) {
            if (parsedConfig != null) {
                if (defaultConfig != null) {
                    parsedConfig.setDefaults(defaultConfig);
                }
                this.activeConfig = parsedConfig;
                this.lastConfigLoadHealthy = true;
                refreshMessageSettingsUnsafe(parsedConfig);
                return true;
            }
            this.lastConfigLoadHealthy = false;
            if (this.activeConfig == null) {
                YamlConfiguration fallback = new YamlConfiguration();
                if (defaultConfig != null) {
                    fallback.setDefaults(defaultConfig);
                }
                this.activeConfig = fallback;
            }
            if (this.activeConfig != null) {
                refreshMessageSettingsUnsafe(this.activeConfig);
            }
            return false;
        }
    }

    public MessageSettings getMessageSettings() {
        return messageSettings;
    }

    private void refreshMessageSettings() {
        synchronized (configMemoryLock) {
            refreshMessageSettingsUnsafe(getConfig());
        }
    }

    private void refreshMessageSettingsUnsafe(FileConfiguration config) {
        if (config == null) {
            return;
        }
        String prefix = config.getString("messages.prefix", Chat.DEFAULT_PREFIX);
        if (prefix.isEmpty()) {
            prefix = Chat.DEFAULT_PREFIX;
        }
        String noPermission = config.getString("messages.no-permission", Chat.DEFAULT_NO_PERMISSION);
        if (noPermission.isEmpty()) {
            noPermission = Chat.DEFAULT_NO_PERMISSION;
        }
        String reloadSuccess = config.getString("messages.reload-success", DEFAULT_RELOAD_SUCCESS);
        if (reloadSuccess.isEmpty()) {
            reloadSuccess = DEFAULT_RELOAD_SUCCESS;
        }
        this.messageSettings = new MessageSettings(prefix, noPermission, reloadSuccess);
    }

    public void saveConfigAsync() {
        final String yamlContent;
        final long sequence;
        synchronized (configMemoryLock) {
            yamlContent = getConfig().saveToString();
            sequence = configStore.nextSaveSequence();
        }
        configStore.dispatchWrite(
                new File(getDataFolder(), "config.yml"),
                yamlContent,
                sequence,
                schedulerAdapter,
                !shuttingDown && isEnabled(),
                getLogger());
    }

    static void writeConfigAtomically(Path target, String yamlContent) throws IOException {
        ConfigIOStore.writeConfigAtomically(target, yamlContent);
    }

    static ReloadLock tryAcquireReloadLock(
            AtomicReference<ReloadLock> lockRef,
            AtomicLong sequence,
            long nowNanos,
            long staleNanos) {
        ReloadLock current = lockRef.get();
        if (current != null && nowNanos - current.startedAtNanos() < staleNanos) {
            return null;
        }
        ReloadLock acquired = new ReloadLock(sequence.incrementAndGet(), nowNanos);
        return lockRef.compareAndSet(current, acquired) ? acquired : null;
    }

    public void reloadPluginConfigAsync(Consumer<Boolean> completionCallback) {
        if (!isEnabled() || schedulerAdapter == null) {
            marshalReloadCallback(completionCallback, false);
            return;
        }
        ReloadLock acquired = tryAcquireReloadLock(reloadLock, reloadSequence, System.nanoTime(), RELOAD_LOCK_STALE_NANOS);
        if (acquired == null) {
            marshalReloadCallback(completionCallback, false);
            return;
        }
        File configFile = new File(getDataFolder(), "config.yml");
        AtomicBoolean callbackDispatched = new AtomicBoolean(false);
        var asyncTask = schedulerAdapter.runAsync(() -> {
            boolean dispatchedApply = false;
            try {
                YamlConfiguration parsedConfig;
                YamlConfiguration defaultConfig;
                try {
                    String rawYaml = configStore.readOrCreateConfigString(
                            configFile, () -> getResource("config.yml"), getLogger());
                    YamlConfiguration candidate = new YamlConfiguration();
                    candidate.loadFromString(rawYaml);
                    parsedConfig = candidate;
                    defaultConfig = configStore.loadEmbeddedDefaults(() -> getResource("config.yml"), getLogger());
                } catch (IOException | InvalidConfigurationException | RuntimeException | LinkageError exception) {
                    getLogger().warning("Failed to load config.yml asynchronously: " + exception.getMessage());
                    return;
                }

                var applyTask = schedulerAdapter.runGlobal(() -> {
                    boolean succeeded = false;
                    try {
                        synchronized (reloadApplyMonitor) {
                            if (isEnabled() && !shuttingDown && acquired.equals(reloadLock.get())) {
                                String migratedYaml = null;
                                long migratedSeq = 0L;
                                synchronized (configMemoryLock) {
                                    if (defaultConfig != null) {
                                        parsedConfig.setDefaults(defaultConfig);
                                    }
                                    if (runConfigMigrations(parsedConfig)) {
                                        migratedYaml = parsedConfig.saveToString();
                                        migratedSeq = configStore.nextSaveSequence();
                                    }
                                    this.activeConfig = parsedConfig;
                                    this.lastConfigLoadHealthy = true;
                                    refreshMessageSettingsUnsafe(parsedConfig);
                                }
                                if (migratedYaml != null) {
                                    configStore.dispatchWrite(
                                            configFile,
                                            migratedYaml,
                                            migratedSeq,
                                            schedulerAdapter,
                                            !shuttingDown && isEnabled(),
                                            getLogger());
                                }
                                applyReloadedModules();
                                succeeded = true;
                            }
                        }
                    } catch (RuntimeException | LinkageError exception) {
                        getLogger().warning("Failed to apply reloaded config.yml: " + exception.getMessage());
                    } finally {
                        reloadLock.compareAndSet(acquired, null);
                        if (callbackDispatched.compareAndSet(false, true)) {
                            completeReloadCallback(completionCallback, succeeded);
                        }
                    }
                });
                if (applyTask != null && !applyTask.isCancelled()) {
                    dispatchedApply = true;
                }
            } catch (RuntimeException | LinkageError exception) {
                getLogger().warning("Failed to schedule config.yml reload: " + exception.getMessage());
            } finally {
                if (!dispatchedApply) {
                    reloadLock.compareAndSet(acquired, null);
                    if (callbackDispatched.compareAndSet(false, true)) {
                        marshalReloadCallback(completionCallback, false);
                    }
                }
            }
        });
        if (asyncTask == null || asyncTask.isCancelled()) {
            reloadLock.compareAndSet(acquired, null);
            if (callbackDispatched.compareAndSet(false, true)) {
                marshalReloadCallback(completionCallback, false);
            }
        }
    }

    static boolean applyParsedConfiguration(FileConfiguration target, String rawYaml, YamlConfiguration fallbackSnapshot) {
        if (target == null) {
            return false;
        }
        if (rawYaml != null) {
            try {
                target.loadFromString(rawYaml);
                return true;
            } catch (InvalidConfigurationException exception) {
                return false;
            }
        }
        if (fallbackSnapshot == null) {
            return false;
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
        return true;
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
        if (schedulerAdapter != null && isEnabled() && !schedulerAdapter.isGlobalThread()) {
            getLogger().warning("reloadPluginConfig() was called off the global server thread; use reloadPluginConfigAsync() for thread-safe reloads.");
        }
        ReloadLock acquired = tryAcquireReloadLock(reloadLock, reloadSequence, System.nanoTime(), RELOAD_LOCK_STALE_NANOS);
        if (acquired == null) {
            getLogger().warning("Skipped synchronous config reload because another reload is already in progress.");
            return;
        }
        try {
            synchronized (reloadApplyMonitor) {
                File configFile = new File(getDataFolder(), "config.yml");
                YamlConfiguration parsedConfig = configStore.parseConfigSnapshotFromDisk(
                        configFile, () -> getResource("config.yml"), "synchronous reload", getLogger());
                if (parsedConfig == null) {
                    synchronized (configMemoryLock) {
                        this.lastConfigLoadHealthy = false;
                        if (this.activeConfig == null) {
                            YamlConfiguration defaultConfig = configStore.loadEmbeddedDefaults(
                                    () -> getResource("config.yml"), getLogger());
                            YamlConfiguration fallback = new YamlConfiguration();
                            if (defaultConfig != null) {
                                fallback.setDefaults(defaultConfig);
                            }
                            this.activeConfig = fallback;
                            refreshMessageSettingsUnsafe(fallback);
                        }
                    }
                    getLogger().warning("Aborted synchronous config reload to preserve existing in-memory settings.");
                    return;
                }
                YamlConfiguration defaultConfig = configStore.loadEmbeddedDefaults(() -> getResource("config.yml"), getLogger());
                String migratedYaml = null;
                long migratedSeq = 0L;
                synchronized (configMemoryLock) {
                    if (defaultConfig != null) {
                        parsedConfig.setDefaults(defaultConfig);
                    }
                    if (runConfigMigrations(parsedConfig)) {
                        migratedYaml = parsedConfig.saveToString();
                        migratedSeq = configStore.nextSaveSequence();
                    }
                    this.activeConfig = parsedConfig;
                    this.lastConfigLoadHealthy = true;
                    refreshMessageSettingsUnsafe(parsedConfig);
                }
                if (migratedYaml != null) {
                    configStore.dispatchWrite(
                            configFile,
                            migratedYaml,
                            migratedSeq,
                            schedulerAdapter,
                            !shuttingDown && isEnabled(),
                            getLogger());
                }
                applyReloadedModules();
            }
        } finally {
            reloadLock.compareAndSet(acquired, null);
        }
    }

    private void reloadModuleSafely(String moduleName, Runnable reloadAction) {
        try {
            reloadAction.run();
        } catch (RuntimeException | LinkageError exception) {
            getLogger().log(Level.WARNING, "Failed to reload module " + moduleName + ": " + exception.getMessage(), exception);
        }
    }

    private void applyReloadedModules() {
        AdventureText.clearCache();
        refreshMessageSettings();
        ModuleStatusRegistry.invalidateCache();
        syncMetricsWithConfig();
        final int cooldownCacheSize;
        synchronized (configMemoryLock) {
            cooldownCacheSize = getConfig().getInt("settings.command-cooldown-cache-size", 512);
        }
        me.nolag.commands.CommandCooldowns.configure(cooldownCacheSize);
        if (tpsMonitor != null) {
            reloadModuleSafely("TPSMonitor", tpsMonitor::reload);
        }
        if (performanceAnalyzer != null) {
            reloadModuleSafely("PerformanceImpactAnalyzer", performanceAnalyzer::reload);
        }
        if (ramFixerModule != null) {
            reloadModuleSafely("RamFixer", ramFixerModule::reload);
        }
        if (entityCullingModule != null) {
            reloadModuleSafely("EntityCulling", entityCullingModule::reload);
        }
        if (mobStackerModule != null) {
            reloadModuleSafely("MobStacker", mobStackerModule::reload);
        }
        if (chunkModule != null) {
            reloadModuleSafely("ChunkOptimization", chunkModule::reload);
        }
        if (entityAIModule != null) {
            reloadModuleSafely("EntityAIOptimization", entityAIModule::reload);
        }
        if (itemExpiryModule != null) {
            reloadModuleSafely("ItemExpiry", itemExpiryModule::reload);
        }
        if (itemStackerModule != null) {
            reloadModuleSafely("ItemStacker", itemStackerModule::reload);
        }
        if (physicsModule != null) {
            reloadModuleSafely("PhysicsOptimization", physicsModule::reload);
        }
        if (tntModule != null) {
            reloadModuleSafely("TNTProtection", tntModule::reload);
        }
        if (armorStandModule != null) {
            reloadModuleSafely("ArmorStand", armorStandModule::reload);
        }
        if (worldModule != null) {
            reloadModuleSafely("WorldOptimization", worldModule::reload);
        }
        if (commandSecurityModule != null) {
            reloadModuleSafely("CommandSecurity", commandSecurityModule::reload);
        }
        if (netherChunkModule != null) {
            reloadModuleSafely("NetherChunkProtection", netherChunkModule::reload);
        }
        if (fluidFloodModule != null) {
            reloadModuleSafely("FluidFloodProtection", fluidFloodModule::reload);
        }
        if (redstoneLagDetectorModule != null) {
            reloadModuleSafely("RedstoneLagDetector", redstoneLagDetectorModule::reload);
        }
        if (pluginWatcherModule != null) {
            reloadModuleSafely("PluginLagWatcher", pluginWatcherModule::reload);
        }
        if (nettyProtectionModule != null) {
            reloadModuleSafely("NettyProtection", nettyProtectionModule::reload);
        }
        if (antiCheatModule != null) {
            reloadModuleSafely("AntiCheat", antiCheatModule::reload);
        }
        if (dupeProtectionModule != null) {
            reloadModuleSafely("DupeProtection", dupeProtectionModule::reload);
        }
        reloadModuleSafely("FallbackCacheTrim", this::refreshFallbackCacheTrimTask);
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
        if (!cacheTrimLock.tryLock()) {
            return 0;
        }
        try {
            List<TrimStep> trimSteps = buildTrimSteps();
            if (trimSteps.isEmpty()) {
                return 0;
            }
            TrimExecutionState state = new TrimExecutionState();
            state.cursor = cacheTrimCursor.get();
            int removed = runTrimSteps(trimSteps, state, CACHE_TRIM_BUDGET_NANOS,
                    (name, exception) -> getLogger().log(Level.WARNING,
                            "Cache trim failed for module " + name + ": " + exception.getMessage(), exception));
            cacheTrimCursor.set(state.cursor);
            return removed;
        } finally {
            cacheTrimLock.unlock();
        }
    }

    static int runTrimSteps(
            List<TrimStep> trimSteps,
            TrimExecutionState state,
            long budgetNanos,
            BiConsumer<String, Throwable> errorReporter) {
        int stepCount = trimSteps.size();
        if (stepCount == 0) {
            return 0;
        }
        int startIndex = Math.floorMod(state.cursor, stepCount);
        long startNanos = System.nanoTime();
        int removed = 0;
        int executed = 0;
        while (executed < stepCount) {
            int index = (startIndex + executed) % stepCount;
            TrimStep step = trimSteps.get(index);
            try {
                removed += Math.max(0, step.action().getAsInt());
            } catch (RuntimeException | LinkageError exception) {
                if (errorReporter != null) {
                    errorReporter.accept(step.name(), exception);
                }
            } finally {
                executed++;
                state.cursor = (startIndex + executed) % stepCount;
            }
            if (executed < stepCount && (System.nanoTime() - startNanos) >= budgetNanos) {
                break;
            }
        }
        return Math.max(0, removed);
    }

    private List<TrimStep> buildTrimSteps() {
        List<TrimStep> steps = new ArrayList<>(11);
        if (itemExpiryModule != null) {
            steps.add(new TrimStep("ItemExpiry", itemExpiryModule::trimCaches));
        }
        if (worldModule != null) {
            steps.add(new TrimStep("WorldOptimization", worldModule::trimCaches));
        }
        if (dupeProtectionModule != null) {
            steps.add(new TrimStep("DupeProtection", dupeProtectionModule::trimCaches));
        }
        if (tntModule != null) {
            steps.add(new TrimStep("TNTProtection", tntModule::trimCaches));
        }
        if (redstoneLagDetectorModule != null) {
            steps.add(new TrimStep("RedstoneLagDetector", redstoneLagDetectorModule::trimCaches));
        }
        if (physicsModule != null) {
            steps.add(new TrimStep("PhysicsOptimization", physicsModule::trimCaches));
        }
        if (armorStandModule != null) {
            steps.add(new TrimStep("ArmorStand", armorStandModule::trimCaches));
        }
        if (chunkModule != null) {
            steps.add(new TrimStep("ChunkOptimization", chunkModule::trimCaches));
        }
        if (schedulerAdapter == null || !schedulerAdapter.isFolia()) {
            if (fluidFloodModule != null) {
                steps.add(new TrimStep("FluidFloodProtection", fluidFloodModule::trimCaches));
            }
            if (netherChunkModule != null) {
                steps.add(new TrimStep("NetherChunkProtection", netherChunkModule::trimCaches));
            }
            if (entityCullingModule != null) {
                steps.add(new TrimStep("EntityCulling", entityCullingModule::trimCaches));
            }
            if (entityAIModule != null) {
                steps.add(new TrimStep("EntityAIOptimization", entityAIModule::trimCaches));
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

    public WorldStatsCache getWorldStatsCache() {
        return worldStatsCache;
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
