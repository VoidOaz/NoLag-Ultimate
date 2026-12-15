package me.nolag.commands;

import me.nolag.NoLag;
import me.nolag.platform.PlatformDetector;
import me.nolag.tps.TPSMonitor;
import net.kyori.adventure.text.Component;

import java.util.Locale;

public final class StatsCommand implements SubCommand {

    private final NoLag plugin;
    private final WorldStatsCache worldStatsCache;

    public StatsCommand(NoLag plugin) {
        this.plugin = plugin;
        WorldStatsCache shared = plugin != null ? plugin.getWorldStatsCache() : null;
        this.worldStatsCache = shared != null ? shared : new WorldStatsCache();
    }

    @Override
    public String name() {
        return "stats";
    }

    @Override
    public String permission() {
        return "nolag.admin";
    }

    @Override
    public void execute(CommandContext ctx, String[] args) {
        if (!CommandCooldowns.allow(ctx.sender(), "stats", 1500L)) {
            ctx.prefixed("&ePlease wait a moment before running this command again.");
            return;
        }
        TPSMonitor.MemoryStats memory = TPSMonitor.getMemoryStats();
        Component message = Chat.separator()
                .append(Component.newline())
                .append(ctx.message("&6&lNoLag Real-time Server Diagnostics:"))
                .append(Component.newline())
                .append(ctx.message("&7• Heap: &f" + memory.usedMb() + "MB / " + memory.maxMb() + "MB (&e"
                        + String.format(Locale.ROOT, "%.1f%%", memory.usagePercent()) + "&7)"))
                .append(Component.newline());

        if (isFolia()) {
            message = message.append(ctx.message(
                    "&7• Entities/Chunks: &8world-wide counters disabled in Folia safe mode"));
        } else {
            WorldStatsCache.Snapshot snapshot = worldStatsCache.snapshot();
            if (snapshot.sampled()) {
                message = message.append(ctx.message("&7• Entities: &e" + snapshot.entities()
                        + " &7| Chunks: &e" + snapshot.chunks()));
            } else {
                message = message.append(ctx.message("&7• Entities/Chunks: &eunavailable off main thread"));
            }
        }
        message = message.append(Component.newline());

        var chunkModule = plugin.getChunkModule();
        if (chunkModule == null) {
            message = message.append(ctx.message("&7• Chunk module: &cUnavailable"));
        } else {
            message = message.append(ctx.message("&7• View Distance: &b" + chunkModule.getCurrentViewDistance()
                            + " &8| &7Simulation Distance: &b" + chunkModule.getCurrentSimulationDistance()))
                    .append(Component.newline())
                    .append(ctx.message("&7• Chunk Pressure: &e" + chunkModule.getPressureLevel()
                            + "/" + chunkModule.getMaxPressureLevel()
                            + " &8| &7Native chunk loads/unloads observed: &e"
                            + chunkModule.getChunkLoadEvents() + "/" + chunkModule.getChunkUnloadEvents()))
                    .append(Component.newline())
                    .append(ctx.message("&7• Existing-chunk prefetch: &e" + chunkModule.getPrefetchCompletions()
                            + " completed &8| &e" + chunkModule.getPrefetchInFlight() + " pending"));
        }
        ctx.send(message.append(Component.newline()).append(Chat.separator()));
    }

    private boolean isFolia() {
        return PlatformDetector.detect() == PlatformDetector.Platform.FOLIA;
    }
}
