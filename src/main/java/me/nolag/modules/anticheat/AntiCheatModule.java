package me.nolag.modules.anticheat;

import me.nolag.NoLag;
import me.nolag.platform.SchedulerAdapter;
import me.nolag.tps.TPSMonitor;
import org.bukkit.configuration.file.FileConfiguration;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public final class AntiCheatModule {
    public static final String DISPLAY_NAME = "NLAC (NoLag-AC)";

    private final NoLag plugin;
    private final NlacNettyBridge nettyBridge;
    private final NlacLagGuard lagGuard;
    private final AutoTotemCheck autoTotemCheck;
    private final BoatFlyCheck boatFlyCheck;
    private final SpeedCheck speedCheck;
    private final ReachCheck reachCheck;
    private volatile boolean enabled;
    private volatile SchedulerAdapter.TaskHandle lagSamplerTask;

    public AntiCheatModule(NoLag plugin) {
        this.plugin = Objects.requireNonNull(plugin, "plugin cannot be null");
        this.nettyBridge = new NlacNettyBridge(plugin);
        this.lagGuard = new NlacLagGuard();
        this.autoTotemCheck = new AutoTotemCheck(plugin, nettyBridge, lagGuard);
        this.boatFlyCheck = new BoatFlyCheck(plugin, nettyBridge, lagGuard);
        this.speedCheck = new SpeedCheck(plugin, nettyBridge, lagGuard);
        this.reachCheck = new ReachCheck(plugin, nettyBridge, lagGuard);
        reload();
    }

    public synchronized void reload() {
        FileConfiguration config = plugin.getConfig();
        enabled = config.getBoolean("anticheat.enabled", true);
        nettyBridge.configureAlerts(
                config.getBoolean("anticheat.alerts.console", true),
                config.getBoolean("anticheat.alerts.ops", true));
        lagGuard.reload(enabled, config);
        restartLagSampler(enabled);
        autoTotemCheck.reload(enabled, config);
        boatFlyCheck.reload(enabled, config);
        speedCheck.reload(enabled, config);
        reachCheck.reload(enabled, config);
    }

    private void restartLagSampler(boolean anticheatEnabled) {
        SchedulerAdapter scheduler = plugin.getSchedulerAdapter();
        SchedulerAdapter.TaskHandle previous = lagSamplerTask;
        lagSamplerTask = null;
        if (previous != null) {
            previous.cancel();
        }
        if (!anticheatEnabled || scheduler == null) {
            return;
        }
        lagSamplerTask = scheduler.runGlobalTimer(() -> {
            if (!enabled) return;
            TPSMonitor monitor = plugin.getTPSMonitor();
            double tps = monitor != null ? monitor.getTPS() : 20.0D;
            double mspt = monitor != null ? monitor.getMSPT() : Double.NaN;
            long now = System.nanoTime();
            lagGuard.sampleServer(now, tps, mspt);
            if (monitor != null && monitor.isRunning()) {
                lagGuard.sampleStall(now, monitor.getMaxRecentTickMs());
            }
        }, 20L, 20L);
    }

    public synchronized void stop() {
        enabled = false;
        SchedulerAdapter.TaskHandle sampler = lagSamplerTask;
        lagSamplerTask = null;
        if (sampler != null) {
            sampler.cancel();
        }
        lagGuard.clear();
        autoTotemCheck.stop();
        boatFlyCheck.stop();
        speedCheck.stop();
        reachCheck.stop();
        nettyBridge.shutdown();
    }

    public void registerListeners(org.bukkit.plugin.PluginManager pluginManager) {
        Objects.requireNonNull(pluginManager, "pluginManager cannot be null");
        pluginManager.registerEvents(autoTotemCheck, plugin);
        var paperAutoTotem = autoTotemCheck.createPaperListenerIfSupported();
        if (paperAutoTotem != null) {
            pluginManager.registerEvents(paperAutoTotem, plugin);
        }
        pluginManager.registerEvents(boatFlyCheck, plugin);
        pluginManager.registerEvents(speedCheck, plugin);
        pluginManager.registerEvents(reachCheck, plugin);
        var paperReach = reachCheck.createPaperListenerIfSupported();
        if (paperReach != null) {
            pluginManager.registerEvents(paperReach, plugin);
        }
    }

    public boolean isEnabled() {
        return enabled && (autoTotemCheck.isEnabled() || boatFlyCheck.isEnabled()
                || speedCheck.isEnabled() || reachCheck.isEnabled());
    }

    public AutoTotemCheck getAutoTotemCheck() {
        return autoTotemCheck;
    }

    public BoatFlyCheck getBoatFlyCheck() {
        return boatFlyCheck;
    }

    public SpeedCheck getSpeedCheck() {
        return speedCheck;
    }

    public ReachCheck getReachCheck() {
        return reachCheck;
    }

    public int getTrackedPlayerCount() {
        return Math.max(
                Math.max(autoTotemCheck.getTrackedPlayerCount(), boatFlyCheck.getTrackedPlayerCount()),
                Math.max(speedCheck.getTrackedPlayerCount(), reachCheck.getTrackedPlayerCount())
        );
    }

    public long getPacketProtectedCount() {
        return Math.max(
                Math.max(autoTotemCheck.getPacketProtectedCount(), boatFlyCheck.getPacketProtectedCount()),
                Math.max(speedCheck.getPacketProtectedCount(), reachCheck.getInjectedPlayerCount())
        );
    }

    public long getDetectionCount() {
        return autoTotemCheck.getDetectionCount()
                + boatFlyCheck.getDetectionCount()
                + speedCheck.getDetectionCount()
                + reachCheck.getDetectionCount();
    }

    public long getKickCount() {
        return autoTotemCheck.getKickCount()
                + boatFlyCheck.getKickCount()
                + speedCheck.getKickCount()
                + reachCheck.getKickCount();
    }

    public boolean isBoatFlyKickEnabled() {
        return boatFlyCheck.isKickEnabled();
    }

    public boolean isSpeedKickEnabled() {
        return speedCheck.isKickEnabled();
    }

    public long getClassifiedPacketCount() {
        return nettyBridge.getClassifiedPacketCount();
    }

    public long getUnclassifiedPacketCount() {
        return nettyBridge.getUnclassifiedPacketCount();
    }

    public java.util.Map<String, Integer> getReachCheckViolationCounts() {
        return reachCheck.getCheckViolationCounts();
    }

    public long getAutoTotemDetectionCount() {
        return autoTotemCheck.getDetectionCount();
    }

    public long getAutoTotemKickCount() {
        return autoTotemCheck.getKickCount();
    }

    public long getBoatFlyDetectionCount() {
        return boatFlyCheck.getDetectionCount();
    }

    public long getBoatFlyKickCount() {
        return boatFlyCheck.getKickCount();
    }

    public long getSpeedDetectionCount() {
        return speedCheck.getDetectionCount();
    }

    public long getSpeedKickCount() {
        return speedCheck.getKickCount();
    }

    public long getReachDetectionCount() {
        return reachCheck.getDetectionCount();
    }

    public long getReachKickCount() {
        return reachCheck.getKickCount();
    }

    public boolean isAutoTotemKickEnabled() {
        return autoTotemCheck.isKickEnabled();
    }

    public int getAutoTotemRequiredConfirmations() {
        return autoTotemCheck.getRequiredConfirmations();
    }

    public int getAutoTotemConfirmationWindowSeconds() {
        return autoTotemCheck.getConfirmationWindowSeconds();
    }

    public List<String> getRegisteredCheckNames() {
        List<String> names = new ArrayList<>(4);
        if (autoTotemCheck.isEnabled()) {
            names.add("AutoTotem");
        }
        if (boatFlyCheck.isEnabled()) {
            names.add("BoatFly");
        }
        if (speedCheck.isEnabled()) {
            names.add("Speed");
        }
        if (reachCheck.isEnabled()) {
            names.add("Reach");
        }
        return List.copyOf(names);
    }
}
