package me.nolag.status;

import me.nolag.NoLag;
import me.nolag.config.FeatureFlags;
import me.nolag.modules.armorstand.ArmorStandModule;
import me.nolag.platform.PlatformDetector;
import me.nolag.status.ModuleStatusState.StatusInput;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

public final class ModuleStatusRegistry {

    private static final int REGISTERED_MODULE_COUNT = 21;
    private static final long STATUS_CACHE_TTL_NANOS = 2_000_000_000L;
    private static final Object COLLECTION_LOCK = new Object();

    private record CachedStatuses(WeakReference<NoLag> pluginRef, long collectedAtNanos,
                                  List<ModuleStatus> statuses) { }

    private static volatile CachedStatuses cachedStatuses;

    private ModuleStatusRegistry() {
    }

    public static int registeredModuleCount() {
        CachedStatuses cached = cachedStatuses;
        return cached != null ? cached.statuses().size() : REGISTERED_MODULE_COUNT;
    }

    public static void invalidateCache() {
        cachedStatuses = null;
    }

    public static List<ModuleStatus> collect(NoLag plugin) {
        if (plugin == null) {
            return List.of();
        }

        long now = System.nanoTime();
        CachedStatuses cached = cachedStatuses;
        if (cached != null
                && cached.pluginRef().get() == plugin
                && now - cached.collectedAtNanos() >= 0L
                && now - cached.collectedAtNanos() < STATUS_CACHE_TTL_NANOS) {
            return cached.statuses();
        }

        synchronized (COLLECTION_LOCK) {
            now = System.nanoTime();
            cached = cachedStatuses;
            if (cached != null
                    && cached.pluginRef().get() == plugin
                    && now - cached.collectedAtNanos() >= 0L
                    && now - cached.collectedAtNanos() < STATUS_CACHE_TTL_NANOS) {
                return cached.statuses();
            }

            var scheduler = plugin.getSchedulerAdapter();
            boolean folia = isFolia(scheduler);
            var config = plugin.getConfig();
            List<ModuleStatus> statuses = new ArrayList<>(REGISTERED_MODULE_COUNT);

        add(statuses, "Armor Stand Limiter", () -> {
            ArmorStandModule module = plugin.getArmorStandModule();
            String detail = module == null
                    ? "Armor Stand limiter is unavailable."
                    : "Tracked stands: " + module.getTrackedEntityCount()
                    + ", tracked chunks: " + module.getTrackedChunkCount()
                    + ", blocked placements: " + module.getBlockedPlacementCount()
                    + ", blocked dispensers: " + module.getBlockedDispenserCount()
                    + ", limit per chunk: " + module.getLimitPerChunk()
                    + "; a bounded background pass re-syncs loaded chunks and the index is capped.";
            return status("Armor Stand Limiter",
                    enabled(config, "features.armor-stand-limiter"), false,
                    module != null && module.isEnabled(), false,
                    detail, folia);
        });

        add(statuses, "Item Stacker", () -> {
            var module = plugin.getItemStackerModule();
            return status("Item Stacker", FeatureFlags.itemStackerEnabled(config), true,
                    module != null && module.isEnabled(), false,
                    folia ? "Cross-region item merging is intentionally disabled on Folia."
                            : "Merges nearby dropped items within bounded per-cycle budgets.",
                    folia);
        });

        add(statuses, "Mob Stacker", () -> {
            var module = plugin.getMobStackerModule();
            return status("Mob Stacker", enabled(config, "features.mob-stacker"), true,
                    module != null && module.isEnabled(), false,
                    folia ? "Disabled on Folia until chunk discovery uses a region-owned index."
                            : "Incremental scan slices process loaded chunks within a bounded time budget.",
                    folia);
        });

        add(statuses, "Physics Anti-Lag", () -> {
            var module = plugin.getPhysicsModule();
            boolean hardThrottle = config.getBoolean("advanced-optimization.redstone-hard-throttle-enabled", false);
            String detail = module == null
                    ? "Physics module is unavailable."
                    : "Tracked redstone blocks: " + module.getTrackedBlockCount()
                    + ", dampened updates: " + module.getSuppressedUpdateCount()
                    + ", recovered: " + module.getRecoveredUpdateCount()
                    + ", observation-only updates: " + module.getObservationOnlyCount()
                    + ", throttle window: " + (module.isThrottleWindowActive() ? "open" : "closed")
                    + "; " + (hardThrottle
                            ? "continuous oscillating signals are softly dampened below the TPS gate and recovered on exit."
                            : "observation only: increases are counted, not dampened, until "
                            + "advanced-optimization.redstone-hard-throttle-enabled is true.");
            return status("Physics Anti-Lag", FeatureFlags.antiLagMachineEnabled(config), false,
                    module != null && module.isEnabled(), false, detail, folia);
        });

        add(statuses, "Redstone Lag Detector", () -> {
            var module = plugin.getRedstoneLagDetectorModule();
            boolean configured = FeatureFlags.antiLagMachineEnabled(config)
                    && enabled(config, "features.redstone-lag-detector");
            String detail = module == null
                    ? "Redstone detector is unavailable."
                    : "Observed: " + module.getObservedTransitions()
                    + ", suppressed: " + module.getSuppressedTransitions()
                    + ", confirmed: " + module.getConfirmedMachines()
                    + ", TPS-gate skips: " + module.getTpsGateSkips()
                    + ", tracked blocks: " + module.getTrackedBlockCount()
                    + ", errors: " + module.getDetectorErrors()
                    + "; freezes only at or below " + String.format(java.util.Locale.ROOT, "%.1f", module.getTpsGate())
                    + " TPS.";
            return status("Redstone Lag Detector", configured, true,
                    module != null && module.isEnabled(), false, detail, folia);
        });

        add(statuses, "TNT Protection", () -> {
            var module = plugin.getTntModule();
            return status("TNT Protection", enabled(config, "features.tnt-protection"), false,
                    module != null && module.isEnabled(), false,
                    module == null ? "TNT module is unavailable." : module.getStatusSummary(), folia);
        });

        add(statuses, "Nether Chunk Protection", () -> {
            var module = plugin.getNetherChunkModule();
            return status("Nether Chunk Protection", enabled(config, "features.nether-chunk-protection"), true,
                    module != null && module.isEnabled(), false,
                    folia ? "Cross-player movement correlation is not enabled on Folia."
                            : "Guards Nether chunk traversal via movement dampening and adaptive player view distance.",
                    folia);
        });

        add(statuses, "Fluid Flood Protection", () -> {
            var module = plugin.getFluidFloodModule();
            String detail = module == null
                    ? "Fluid flood protection is unavailable."
                    : "Cancelled flows: " + module.getBlockedFlowCount()
                    + ", suppressed machines: " + module.getSuppressedMachineCount()
                    + ", live zones: " + module.getLiveZoneCount()
                    + ", tracked worlds: " + module.getTrackedWorldCount()
                    + ", deep inspections: " + module.getDeepInspectionCount()
                    + "; existing blocks are never modified.";
            return status("Fluid Flood Protection", enabled(config, "features.fluid-flood-protection"), true,
                    module != null && module.isEnabled(), false, detail, folia);
        });

        add(statuses, "Plugin Lag Watcher", () -> {
            var module = plugin.getPluginWatcherModule();
            String detail = module == null
                    ? "Plugin lag watcher is unavailable."
                    : (module.isTimingsAvailable()
                            ? "Listener profiling active (tasks/commands excluded); estimates are diagnostic, not causal proof. "
                            : "Listener profiling is disabled in bukkit.yml, so listener time is off (leak trend active); ")
                    + module.getAnalysisCycles() + " analysis cycles completed.";
            return status("Plugin Lag Watcher", enabled(config, "features.plugin-lag-watcher"), true,
                    module != null && module.isEnabled(), false, detail, folia);
        });

        add(statuses, "Chunk Optimizer", () -> {
            var module = plugin.getChunkModule();
            return status("Chunk Optimizer", config.getBoolean("chunk-optimizer.enabled", true), false,
                    module != null && module.isEnabled(), false,
                    folia ? "Adaptive distance control is active; global prefetch is not used."
                            : "Adaptive view and simulation distance control.", folia);
        });

        add(statuses, "Chunk Prefetch", () -> {
            var module = plugin.getChunkModule();
            boolean configured = config.getBoolean("chunk-optimizer.enabled", true)
                    && config.getBoolean("chunk-optimizer.enable-prefetch", false);
            boolean available = module != null && module.isPrefetchAvailable();
            boolean dependencyMissing = module != null && !folia && configured && !available;
            return status("Chunk Prefetch", configured, true, available, dependencyMissing,
                    "Only existing chunks are eligible; the feature never forces chunk generation.", folia);
        });

        add(statuses, "Item Expiry", () -> {
            var module = plugin.getItemExpiryModule();
            return status("Item Expiry", enabled(config, "features.item-expiry"), false,
                    module != null && module.isEnabled(), false,
                    folia ? "Active for tracked items; global startup entity scanning is omitted on Folia."
                            : "Tracks dropped item lifetimes with bounded background sweeps.", folia);
        });

        add(statuses, "Entity Culling", () -> {
            var module = plugin.getEntityCullingModule();
            String detail = module == null
                    ? "Entity culling is unavailable."
                    : (folia
                            ? "Disabled on Folia (cross-chunk visibility scanning is not region-safe). "
                            : "")
                    + "Hidden now: " + module.getCulledEntityCount()
                    + ", hide operations: " + module.getTotalHideOperations()
                    + ", show failures: " + module.getShowFailureCount()
                    + ", hide failures: " + module.getHideFailureCount()
                    + ", cap hits: " + module.getHiddenCapHitCount()
                    + " (limit " + module.getMaxHiddenPerPlayer() + "/player)"
                    + "; client-side visibility only, hidden mobs cannot stealth-attack and reveal on combat.";
            return status("Entity Culling", enabled(config, "features.entity-culling"), true,
                    module != null && module.isEnabled(), false, detail, folia);
        });

        add(statuses, "Entity AI Optimization", () -> {
            var module = plugin.getEntityAIModule();
            return status("Entity AI Optimization",
                    config.getBoolean("optimization.activation-range.enabled", false), true,
                    module != null && module.isEnabled(), false,
                    folia ? "Activation-range processing is disabled on Folia because it scans cross-region entities."
                            : "Pauses distant mob AI beyond activation range when MSPT exceeds threshold.",
                    folia);
        });

        add(statuses, "RamFixer", () -> {
            var module = plugin.getRamFixerModule();
            return status("RamFixer", enabled(config, "features.ram-fixer"), false,
                    module != null && module.isEnabled(), false,
                    "Cache cleanup and chunk inspection are bounded by configured per-cycle budgets.", folia);
        });

        add(statuses, "World Optimization", () -> {
            var module = plugin.getWorldModule();
            return status("World Optimization", enabled(config, "features.world-optimization"), false,
                    module != null && module.isEnabled(), false,
                    "World lifecycle protection and configured background-work coordination.", folia);
        });

        add(statuses, "Multiverse Integration", () -> {
            var module = plugin.getWorldModule();
            boolean configured = config.getBoolean(
                    "features.world-optimization.multiverse-protection.enabled", true)
                    && enabled(config, "features.world-optimization");
            boolean available = module != null && module.isMultiverseCoreAvailable();
            boolean dependencyMissing = module != null && configured && !available;
            return status("Multiverse Integration", configured, false, available, dependencyMissing,
                    "Optional world lifecycle integration requires Multiverse-Core.", folia);
        });

        add(statuses, "Netty Protection", () -> {
            var netty = plugin.getNettyProtectionModule();
            boolean classesAvailable = classAvailable(plugin, "io.netty.channel.Channel");
            boolean adapterAvailable = netty != null && netty.isAdapterAvailable();
            boolean active = netty != null && netty.isEnabled() && classesAvailable && adapterAvailable;
            String detail;
            if (netty == null) {
                detail = "Netty protection module is not loaded on this build.";
            } else if (!classesAvailable) {
                detail = "Netty runtime classes are unavailable.";
            } else if (!netty.isEnabled()) {
                detail = "Disabled by configuration.";
            } else if (!adapterAvailable) {
                detail = "Netty server adapter could not hook this server build; packet injection is unavailable.";
            } else {
                detail = "Guarded: " + netty.getActiveGuardedChannelCount()
                        + ", unprotected (no packet guard): " + netty.getActiveUnprotectedChannelCount()
                        + ", unprotected online: " + netty.getOnlineUnprotectedPlayerCount()
                        + ", lifetime failures: " + netty.getUnprotectedChannelsCount()
                        + ", early-stage listener: " + (netty.isEarlyStageListenerAttached() ? "attached" : "inactive")
                        + " (packet checks remain heuristic).";
            }
            return status("Netty Protection", enabled(config, "features.netty-protection"), false,
                    active, !classesAvailable, detail, folia);
        });

        add(statuses, "NLAC (NoLag-AC)", () -> {
            var antiCheat = plugin.getAntiCheatModule();
            String detail = antiCheat == null
                    ? "AntiCheat module is unavailable."
                    : antiCheat.getDetectionCount() + " detections, "
                    + antiCheat.getKickCount() + " kicks, "
                    + antiCheat.getTrackedPlayerCount() + " tracked players, "
                    + antiCheat.getClassifiedPacketCount() + " classified packets; bans are never used.";
            return status("NLAC (NoLag-AC)", config.getBoolean("anticheat.enabled", true), false,
                    antiCheat != null && antiCheat.isEnabled(), false, detail, folia);
        });

        add(statuses, "Dupe Protection", () -> {
            var dupeProtection = plugin.getDupeProtectionModule();
            String detail = dupeProtection == null
                    ? "Dupe protection is unavailable."
                    : dupeProtection.getTotalBlockedAttempts() + " blocked attempts (containers "
                    + dupeProtection.getPistonContainerBlocks()
                    + ", mounts " + dupeProtection.getMountInventoryBlocks()
                    + ", chunk " + dupeProtection.getChunkOverloadBlocks()
                    + ", portal " + dupeProtection.getPortalGravityBlocks()
                    + ", death " + dupeProtection.getDeathDisconnectBlocks()
                    + ", tripwire " + dupeProtection.getStringTripwireBlocks() + ").";
            if (folia && dupeProtection != null && dupeProtection.isMountInventoryProtectionActive()) {
                detail = detail + " Mount inventory protection: region-guarded on Folia.";
            }
            return status("Dupe Protection", enabled(config, "features.dupe-protection"), false,
                    dupeProtection != null && dupeProtection.isEnabled(), false, detail, folia);
        });

        add(statuses, "Performance Analyzer", () -> {
            var analyzer = plugin.getPerformanceAnalyzer();
            return status("Performance Analyzer", enabled(config, "features.performance-analyzer"), false,
                    analyzer != null && analyzer.isEnabled(), false,
                    "Measures registered NoLag code paths only; it is not a whole-server profiler.", folia);
        });

            List<ModuleStatus> snapshot = List.copyOf(statuses);
            cachedStatuses = new CachedStatuses(new WeakReference<>(plugin), now, snapshot);
            return snapshot;
        }
    }

    public static String summary(List<ModuleStatus> statuses) {
        if (statuses == null || statuses.isEmpty()) {
            return "0 modules reported";
        }
        int active = 0;
        int disabled = 0;
        int unsupported = 0;
        int unavailable = 0;
        int missing = 0;
        for (ModuleStatus status : statuses) {
            if (status == null || status.state() == null) {
                unavailable++;
                continue;
            }
            switch (status.state()) {
                case ACTIVE -> active++;
                case DISABLED_BY_CONFIGURATION -> disabled++;
                case UNSUPPORTED_ON_FOLIA -> unsupported++;
                case TEMPORARILY_UNAVAILABLE -> unavailable++;
                case MISSING_DEPENDENCY -> missing++;
            }
        }
        return statuses.size() + " modules: " + active + " active, " + disabled + " disabled, "
                + unsupported + " unsupported on Folia, " + unavailable + " unavailable, "
                + missing + " missing dependency";
    }

    private static void add(List<ModuleStatus> target, String name, StatusSupplier supplier) {
        try {
            ModuleStatus status = supplier.status();
            target.add(status != null ? status : failed(name, new IllegalStateException("no status")));
        } catch (Error error) {
            throw error;
        } catch (Throwable error) {
            target.add(failed(name, error));
        }
    }

    private static ModuleStatus failed(String name, Throwable error) {
        String reason = error.getClass().getSimpleName();
        String message = error.getMessage();
        if (message != null && !message.isBlank()) {
            reason = reason + ": " + message;
        }
        return new ModuleStatus(name, ModuleStatusState.TEMPORARILY_UNAVAILABLE,
                "Status check failed (" + reason + "); other modules are unaffected.");
    }

    private static ModuleStatus status(String name, boolean configured, boolean unsupportedOnFolia,
                                       boolean available, boolean missingDependency, String detail,
                                       boolean folia) {
        ModuleStatusState state = ModuleStatusState.resolve(new StatusInput(
                configured, folia && unsupportedOnFolia, available, missingDependency));
        return new ModuleStatus(name, state, detail);
    }

    private static boolean enabled(org.bukkit.configuration.file.FileConfiguration config, String key) {
        return FeatureFlags.flagEnabled(config, key);
    }

    private static boolean isFolia(me.nolag.platform.SchedulerAdapter scheduler) {
        if (scheduler != null) {
            return scheduler.isFolia();
        }
        return PlatformDetector.detect() == PlatformDetector.Platform.FOLIA;
    }

    private static boolean classAvailable(NoLag plugin, String className) {
        try {
            Class.forName(className, false, plugin.getClass().getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError exception) {
            return false;
        }
    }

    private interface StatusSupplier {
        ModuleStatus status();
    }

    public record ModuleStatus(String name, ModuleStatusState state, String detail) {
    }
}
