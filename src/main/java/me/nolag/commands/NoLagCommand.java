package me.nolag.commands;

import me.nolag.NoLag;
import net.kyori.adventure.text.Component;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.logging.Level;

public final class NoLagCommand implements CommandExecutor, TabCompleter {

    private final NoLag plugin;
    private final SubCommandRegistry registry;

    public NoLagCommand(NoLag plugin) {
        this.plugin = plugin;
        this.registry = new SubCommandRegistry(List.of(
                new ReloadCommand(plugin),
                new CleanupCommand(plugin),
                new RamCommand(plugin),
                new TpsCommand(plugin),
                new WorldCommand(plugin),
                new DashboardCommand(plugin),
                new PerformanceCommand(plugin),
                new ItemsCommand(plugin),
                new StatsCommand(plugin),
                new PluginsCommand(plugin),
                new RedstoneCommand(plugin),
                new TntCommand(plugin),
                new ArmorStandCommand(plugin),
                new NettyCommand(plugin),
                new NlacCommand(plugin),
                new DupeCommand(plugin),
                new FloodCommand(plugin),
                new StatusCommand(plugin),
                new VersionCommand(plugin)
        ));
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        try {
            CommandContext ctx = CommandContext.create(plugin, sender, label);
            if (args.length == 0) {
                sendHelp(ctx);
                return true;
            }
            if ("help".equalsIgnoreCase(args[0])) {
                sendHelp(ctx);
                return true;
            }
            SubCommand sub = registry.find(args[0]);
            if (sub == null) {
                sendUnknown(ctx);
                return true;
            }
            if (ctx.deny(sub.permission())) {
                return true;
            }
            int extra = args.length - 1;
            if (extra > sub.maxArgs()) {
                ctx.prefixed("&cToo many arguments. Usage: &f" + sub.usage(ctx.label()));
                return true;
            }
            sub.execute(ctx, args);
        } catch (Throwable failure) {
            plugin.getLogger().log(Level.SEVERE,
                    "Command /" + label + " failed to execute", failure);
            try {
                sender.sendMessage(Chat.color(
                        "&cInternal error while running this command. Check the console."));
            } catch (RuntimeException ignored) {
                // The sender may be gone; the console log above still records the failure.
            }
        }
        return true;
    }

    private void sendHelp(CommandContext ctx) {
        List<String> permitted = registry.permittedNames(ctx.sender());
        if (permitted.isEmpty()) {
            ctx.send(ctx.noPermission());
            return;
        }
        Component message = Chat.separator().append(Component.newline());
        if (ctx.has("nolag.version")) {
            message = message.append(ctx.message("&6&lNoLag-Ultimate &7v"))
                    .append(Component.text(pluginVersion()))
                    .append(ctx.message(" &8| &eServer Optimizer"));
        } else {
            message = message.append(ctx.message("&6&lNoLag-Ultimate &8| &eServer Optimizer"));
        }
        if (ctx.has("nolag.tps")) {
            double tps = Chat.tpsOf(plugin);
            double mspt = Chat.msptOf(plugin);
            message = message.append(Component.newline())
                    .append(ctx.message("&7• Live TPS: " + Chat.tpsColor(tps) + Chat.formatTps(tps)
                            + " &7| MSPT: " + Chat.msptColor(mspt) + Chat.formatMspt(mspt)));
        }
        message = message.append(Component.newline())
                .append(ctx.message("&7• Commands: &f/" + ctx.label() + " <"
                        + String.join("|", permitted) + ">"))
                .append(Component.newline())
                .append(Chat.separator());
        ctx.send(message);
    }

    private void sendUnknown(CommandContext ctx) {
        List<String> permitted = registry.permittedNames(ctx.sender());
        if (permitted.isEmpty()) {
            ctx.send(ctx.noPermission());
            return;
        }
        ctx.prefixed("&cUnknown subcommand. Use: &f/" + ctx.label()
                + " <" + String.join("|", permitted) + ">");
    }

    private String pluginVersion() {
        try {
            String version = plugin.getPluginMeta().getVersion();
            if (version != null && !version.isBlank()) {
                return version;
            }
        } catch (RuntimeException | LinkageError exception) {
            // Fall through to the legacy description API.
        }
        try {
            return plugin.getDescription().getVersion();
        } catch (RuntimeException exception) {
            return "unknown";
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 0) {
            return List.of();
        }
        try {
            CommandContext ctx = CommandContext.create(plugin, sender, alias);
            String query = args[args.length - 1] == null
                    ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
            if (args.length == 1) {
                List<String> permitted = registry.permittedNames(sender);
                List<String> result = new ArrayList<>(permitted.size());
                for (String name : permitted) {
                    if (name.startsWith(query)) {
                        result.add(name);
                    }
                }
                return result;
            }
            SubCommand sub = registry.find(args[0]);
            if (sub == null || !ctx.has(sub.permission())) {
                return List.of();
            }
            if (args.length - 1 > sub.maxArgs()) {
                return List.of();
            }
            List<String> options = sub.complete(ctx, args);
            List<String> result = new ArrayList<>(options.size());
            for (String option : options) {
                if (option != null && option.startsWith(query)) {
                    result.add(option);
                }
            }
            return result;
        } catch (Throwable failure) {
            return List.of();
        }
    }
}
