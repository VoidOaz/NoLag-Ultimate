package me.nolag.commands;

import me.nolag.NoLag;
import me.nolag.modules.plugins.PluginLagWatcherModule;
import net.kyori.adventure.text.Component;

import java.util.List;
import java.util.Locale;

public final class PluginsCommand implements SubCommand {

    private static final int MAX_ROWS = 10;

    private final NoLag plugin;

    public PluginsCommand(NoLag plugin) {
        this.plugin = plugin;
    }

    @Override
    public String name() {
        return "plugins";
    }

    @Override
    public List<String> aliases() {
        return List.of("plugin", "lagwatch", "inspect");
    }

    @Override
    public String permission() {
        return "nolag.plugins";
    }

    @Override
    public void execute(CommandContext ctx, String[] args) {
        if (!CommandCooldowns.allow(ctx.sender(), "plugins", 1500L)) {
            ctx.prefixed("&ePlease wait a moment before running this command again.");
            return;
        }
        var watcher = plugin.getPluginWatcherModule();
        if (watcher == null) {
            ctx.prefixed("&cPlugin Lag Watcher is unavailable on this server.");
            return;
        }
        if (!watcher.isEnabled()) {
            ctx.prefixed("&cPlugin Lag Watcher is disabled in configuration.");
            return;
        }

        List<PluginLagWatcherModule.PluginProfile> topList = watcher.getTopLaggingPlugins();
        boolean timingsAvailable = watcher.isTimingsAvailable();
        double tps = Chat.tpsOf(plugin);
        double mspt = watcher.resolveServerMspt(Chat.msptOf(plugin));
        Component message = Chat.separator()
                .append(Component.newline())
                .append(ctx.message("&6&lPlugin Performance & Lag Inspector:"))
                .append(Component.newline())
                .append(ctx.message("&7Server: " + Chat.tpsColor(tps) + Chat.formatTps(tps)
                        + " TPS &8| " + Chat.msptColor(mspt) + Chat.formatMspt(mspt)
                        + " MSPT &8| &7Analysis cycles: &e" + watcher.getAnalysisCycles()))
                .append(Component.newline())
                .append(ctx.message(timingsAvailable
                        ? "&8Estimates measure Bukkit listener execution time only (tasks and commands excluded)."
                        : "&cListener profiling (bukkit.yml plugin-profiling) is off — listener time is unavailable."))
                .append(Component.newline())
                .append(ctx.message("&eThese estimates do not prove that a plugin caused lag. "
                        + "Confirm findings with Spark or a Java profiler."));
        if (watcher.getAnalysisCycles() < 4L) {
            message = message.append(Component.newline())
                    .append(ctx.message("&eListener timing data is warming up; allow several analysis cycles "
                            + "for useful estimates."));
        }
        if (topList.isEmpty()) {
            message = message.append(Component.newline())
                    .append(ctx.message("&7No enabled third-party plugins are available to inspect."));
        } else {
            int shown = Math.min(MAX_ROWS, topList.size());
            for (int i = 0; i < shown; i++) {
                PluginLagWatcherModule.PluginProfile profile = topList.get(i);
                String name = profile.name() == null || profile.name().isBlank() ? "unknown" : profile.name();
                String version = profile.version() == null || profile.version().isBlank()
                        ? "unknown" : profile.version();
                String risk = profile.riskLevel() == null
                        ? "&7unknown" : profile.riskLevel().getDisplay();
                String impactText = timingsAvailable
                        ? String.format(Locale.ROOT, "&e~%.2f ms/tick listener time", profile.msptImpact())
                        : "&8listener time n/a";
                String activityText = timingsAvailable
                        ? String.format(Locale.ROOT, "&8| &7Sample activity: &b%.1f%%", profile.activityPercent())
                        : "&8| &7Sample activity: &8n/a";
                message = message.append(Component.newline())
                        .append(ctx.message("&7• &f"))
                        .append(Component.text(name))
                        .append(ctx.message(" &8(v"))
                        .append(Component.text(version))
                        .append(ctx.message("): " + impactText + " &8| &7Listeners: &e"
                                + profile.listenerCount() + " " + activityText + " &8| "))
                        .append(Chat.color(timingsAvailable ? risk : "&8n/a"));
            }
            if (topList.size() > shown) {
                message = message.append(Component.newline())
                        .append(ctx.message("&7… and " + (topList.size() - shown) + " more plugins."));
            }
        }
        ctx.send(message.append(Component.newline()).append(Chat.separator()));
    }
}
