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
                new PhysicsCommand(plugin),
                new TntCommand(plugin),
                new ArmorStandCommand(plugin),
                new NettyCommand(plugin),
                new NlacCommand(plugin),
                new PlacementGuardCommand(plugin),
                new FloodCommand(plugin),
                new StatusCommand(plugin),
                new VersionCommand(plugin)
        ));
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        try {
            CommandContext ctx = CommandContext.create(plugin, sender, label);
            if (!hasCommandAccess(sender)) {
                ctx.send(ctx.noPermission());
                return true;
            }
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
        } catch (Error error) {
            throw error;
        } catch (Throwable failure) {
            plugin.getLogger().log(Level.SEVERE,
                    "Command /" + label + " failed to execute", failure);
            try {
                sender.sendMessage(Chat.color(
                        "&cInternal error while running this command. Check the console."));
            } catch (RuntimeException sendFailure) {
                plugin.getLogger().log(Level.FINE,
                        "Failed to send command error message to " + sender.getName(), sendFailure);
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
                    .append(Component.text(Chat.pluginVersion(plugin) + " Alpha version"))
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

    static boolean hasBaseCommandPermission(CommandSender sender) {
        return sender != null && (sender.hasPermission("nolag.admin") || sender.hasPermission("nolag.use"));
    }

    boolean hasCommandAccess(CommandSender sender) {
        return hasCommandAccess(sender, registry);
    }

    static boolean hasCommandAccess(CommandSender sender, SubCommandRegistry registry) {
        if (sender == null) {
            return false;
        }
        if (hasBaseCommandPermission(sender)) {
            return true;
        }
        return registry != null && !registry.permittedNames(sender).isEmpty();
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 0 || !hasCommandAccess(sender)) {
            return List.of();
        }
        try {
            String query = args[args.length - 1] == null
                    ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
            if (args.length == 1) {
                List<String> permitted = registry.permittedNames(sender);
                List<String> result = new ArrayList<>(permitted.size());
                for (String name : permitted) {
                    if (name != null && name.toLowerCase(Locale.ROOT).startsWith(query)) {
                        result.add(name);
                    }
                }
                return result;
            }
            SubCommand sub = registry.find(args[0]);
            if (sub == null || !(sender.hasPermission("nolag.admin")
                    || (sub.permission() == null || sub.permission().isBlank() || sender.hasPermission(sub.permission())))) {
                return List.of();
            }
            if (args.length - 1 > sub.maxArgs()) {
                return List.of();
            }
            CommandContext ctx = CommandContext.createForTabComplete(plugin, sender, alias);
            List<String> options = sub.complete(ctx, args);
            List<String> result = new ArrayList<>(options.size());
            for (String option : options) {
                if (option != null && option.toLowerCase(Locale.ROOT).startsWith(query)) {
                    result.add(option);
                }
            }
            return result;
        } catch (Error error) {
            throw error;
        } catch (Throwable failure) {
            plugin.getLogger().log(Level.WARNING,
                    "Tab completion failed for /" + alias, failure);
            return List.of();
        }
    }
}
