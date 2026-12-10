package me.nolag.commands;

import me.nolag.NoLag;
import net.kyori.adventure.text.Component;

import java.util.Locale;

public final class RamCommand implements SubCommand {

    private final NoLag plugin;

    public RamCommand(NoLag plugin) {
        this.plugin = plugin;
    }

    @Override
    public String name() {
        return "ramfix";
    }

    @Override
    public java.util.List<String> aliases() {
        return java.util.List.of("ram", "ramfixer", "memory");
    }

    @Override
    public String permission() {
        return "nolag.admin";
    }

    @Override
    public void execute(CommandContext ctx, String[] args) {
        var ramFixer = plugin.getRamFixerModule();
        if (ramFixer == null) {
            ctx.legacy("&cRamFixer module is unavailable.");
            return;
        }
        var snapshot = ramFixer.getSnapshot();
        if (snapshot == null) {
            ctx.legacy("&7RamFixer is sampling its first memory snapshot; try again in a moment.");
            return;
        }
        var last = ramFixer.getLastResult();

        Component message = Chat.separator()
                .append(Component.newline())
                .append(ctx.message("&6&lRamFixer Background Monitor"))
                .append(Component.newline())
                .append(ctx.message("&7• Status: " + (ramFixer.isMonitorRunning() ? "&aACTIVE" : "&cINACTIVE")
                        + " &8| &7Pressure: &f" + snapshot.pressure()))
                .append(Component.newline())
                .append(ctx.message("&7• Java Heap: &f" + snapshot.heapUsedMb() + "MB / " + snapshot.heapMaxMb()
                        + "MB &8(" + String.format(Locale.ROOT, "%.1f", snapshot.heapUsagePercent()) + "%)"))
                .append(Component.newline())
                .append(ctx.message("&7• Heap committed: &f" + snapshot.heapCommittedMb() + "MB"
                        + " &8| &7Non-heap: &f" + snapshot.nonHeapUsedMb() + "MB"
                        + " &8| &7Direct buffers: &f" + snapshot.directBufferUsedMb() + "MB"))
                .append(Component.newline());

        String processCpu = Double.isFinite(snapshot.processCpuPercent())
                ? String.format(Locale.ROOT, "%.1f%%", snapshot.processCpuPercent()) : "sampling / unsupported";
        String systemCpu = Double.isFinite(snapshot.systemCpuPercent())
                ? String.format(Locale.ROOT, "%.1f%%", snapshot.systemCpuPercent()) : "sampling / unsupported";
        message = message.append(ctx.message("&7• Minecraft process CPU: &e" + processCpu
                        + " &8| &7Host CPU: &e" + systemCpu))
                .append(Component.newline())
                .append(ctx.message("&7• Background cadence: &f" + ramFixer.getMonitorIntervalSeconds() + "s monitor"
                        + " &8| &f" + ramFixer.getCacheCleanupIntervalSeconds() + "s cache maintenance"))
                .append(Component.newline());

        if (last == null) {
            message = message.append(ctx.message("&7• Last maintenance: &eWaiting for the first background cycle."))
                    .append(Component.newline());
        } else {
            double delta = last.heapDeltaMb();
            String heapChange;
            if (delta < -0.05D) {
                heapChange = "&a-" + String.format(Locale.ROOT, "%.1f", Math.abs(delta)) + "MB observed";
            } else if (delta > 0.05D) {
                heapChange = "&e+" + String.format(Locale.ROOT, "%.1f", delta) + "MB observed";
            } else {
                heapChange = "&7no meaningful heap change observed";
            }
            message = message.append(ctx.message("&7• Last maintenance heap change: " + heapChange
                            + " &8| &7removed cache entries: &b" + last.cacheEntriesRemoved()))
                    .append(Component.newline())
                    .append(ctx.message("&7• Chunk unloads: &e" + last.chunkUnloadRequests()
                            + " requested &8| &a" + last.chunksActuallyUnloaded() + " confirmed"))
                    .append(Component.newline());
        }

        message = message.append(ctx.message("&7• Since startup: &b" + ramFixer.getTotalCacheEntriesRemoved()
                        + " &7expired NoLag entries removed &8| &a" + ramFixer.getTotalChunksUnloaded()
                        + " &7confirmed chunk unloads"))
                .append(Component.newline())
                .append(ctx.message("&7• Background cycles: &f" + ramFixer.getTotalMaintenancePasses()
                        + " &8| &7chunk inspection passes: &f" + ramFixer.getTotalChunkInspectionPasses()
                        + " &8| &7tracked chunks: &f" + ramFixer.getTrackedChunkCount()))
                .append(Component.newline())
                .append(ctx.message("&7• Verified per-plugin RAM freed: &eNot measurable through Bukkit/JVM APIs."))
                .append(Component.newline())
                .append(ctx.message("&8   Heap change is an observed server-wide measurement, not an exact "
                        + "NoLag-only byte count."))
                .append(Component.newline())
                .append(Chat.separator());
        ctx.send(message);
    }
}
