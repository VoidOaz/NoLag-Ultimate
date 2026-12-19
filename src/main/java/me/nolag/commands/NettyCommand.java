package me.nolag.commands;

import me.nolag.NoLag;
import me.nolag.modules.netty.NettyProtectionModule;
import me.nolag.platform.SchedulerAdapter.TaskHandle;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.logging.Level;

public final class NettyCommand implements SubCommand {

    private static final List<String> READ_SUBCOMMANDS = List.of("status", "stats");
    private static final List<String> ADMIN_SUBCOMMANDS = List.of("reset", "reload");

    private final NoLag plugin;

    public NettyCommand(NoLag plugin) {
        this.plugin = plugin;
    }

    @Override
    public String name() {
        return "netty";
    }

    @Override
    public List<String> aliases() {
        return List.of("network", "packet");
    }

    @Override
    public String permission() {
        return "nolag.netty";
    }

    @Override
    public int maxArgs() {
        return 1;
    }

    @Override
    public String usage(String label) {
        return "/" + label + " netty <status|stats|reset|reload>";
    }

    @Override
    public void execute(CommandContext ctx, String[] args) {
        NettyProtectionModule netty = plugin.getNettyProtectionModule();
        if (netty == null) {
            ctx.prefixed("&cNetty Protection Module is not loaded.");
            return;
        }
        String sub = args.length > 1 && args[1] != null
                ? args[1].toLowerCase(Locale.ROOT) : "status";
        if (READ_SUBCOMMANDS.contains(sub)) {
            showStatus(ctx, netty);
            return;
        }
        if (ADMIN_SUBCOMMANDS.contains(sub)) {
            if (ctx.deny("nolag.netty.admin")) {
                return;
            }
            boolean reset = "reset".equals(sub);
            runOnGlobal(ctx, reset ? netty::resetStatistics : netty::reload,
                    reset ? "&aNetty Protection statistics have been reset!"
                            : "&aNetty Protection configuration reloaded!");
            return;
        }
        ctx.prefixed("&cUnknown Netty subcommand. Use: &f" + usage(ctx.label()));
    }

    @Override
    public List<String> complete(CommandContext ctx, String[] args) {
        if (args.length != 2) {
            return List.of();
        }
        List<String> options = new ArrayList<>(ADMIN_SUBCOMMANDS.size() + READ_SUBCOMMANDS.size());
        options.addAll(READ_SUBCOMMANDS);
        if (ctx.has("nolag.netty.admin")) {
            options.addAll(ADMIN_SUBCOMMANDS);
        }
        return options;
    }

    private void runOnGlobal(CommandContext ctx, Runnable action, String feedback) {
        Component message = ctx.prefixedMessage(feedback);
        var scheduler = plugin.getSchedulerAdapter();
        if (scheduler == null) {
            if (Bukkit.isPrimaryThread()) {
                executeNettyAction(ctx, action, message);
            } else {
                ctx.prefixed("&cScheduler unavailable; Netty action was not executed.");
            }
            return;
        }
        TaskHandle handle = scheduler.runGlobal(() -> executeNettyAction(ctx, action, message));
        if (handle == null || handle.isCancelled()) {
            ctx.prefixed("&cFailed to schedule Netty action; please try again.");
        }
    }

    private void executeNettyAction(CommandContext ctx, Runnable action, Component successMessage) {
        try {
            action.run();
            ctx.sendSafe(successMessage);
        } catch (RuntimeException | LinkageError exception) {
            plugin.getLogger().log(Level.WARNING, "Netty command action failed", exception);
            String reason = exception.getMessage() == null || exception.getMessage().isBlank()
                    ? exception.getClass().getSimpleName()
                    : exception.getMessage();
            ctx.sendSafe(ctx.prefixedMessage("&cNetty action failed: ").append(Component.text(reason)));
        }
    }

    private void showStatus(CommandContext ctx, NettyProtectionModule netty) {
        String status;
        if (!netty.isEnabled()) {
            status = "&cDisabled";
        } else if (netty.isAdapterAvailable()) {
            status = "&aActive (Asynchronous Worker Pipeline)";
        } else {
            status = "&cUnprotected (Server Adapter Unavailable)";
        }
        Component message = Chat.separator()
                .append(Component.newline())
                .append(ctx.message("&6&lNetty Enterprise Network & Packet Protection"))
                .append(Component.newline())
                .append(ctx.message("&7• Status: " + status))
                .append(Component.newline())
                .append(ctx.message("&7• Early-Stage Listener: "
                        + (netty.isEarlyStageListenerAttached() ? "&aAttached" : "&eInactive")))
                .append(Component.newline())
                .append(ctx.message("&7• Guarded Player Connections: &b"
                        + netty.getActiveGuardedChannelCount()))
                .append(Component.newline())
                .append(ctx.message("&7• Unprotected Online Players (non-bypass): &c"
                        + netty.getOnlineUnprotectedPlayerCount()))
                .append(Component.newline())
                .append(ctx.message("&7• Full injection failures (lifetime): &c"
                        + netty.getUnprotectedChannelsCount()))
                .append(Component.newline())
                .append(ctx.message("&7• Unprotected channels (no packet guard): &e"
                        + netty.getActiveUnprotectedChannelCount()))
                .append(Component.newline())
                .append(ctx.message("&7• Crash payload inspection: &eheuristic, not exhaustive"))
                .append(Component.newline())
                .append(ctx.message("&7• Inspected Packets: &e" + netty.getTotalPacketsInspected()))
                .append(Component.newline())
                .append(ctx.message("&7• Blocked Flood Packets: &c" + netty.getTotalFloodPacketsBlocked()))
                .append(Component.newline())
                .append(ctx.message("&7• Blocked Crash / Exploit Packets: &c"
                        + netty.getTotalExploitsBlocked()))
                .append(Component.newline())
                .append(ctx.message("&7• Throttled Bot Handshake Bursts: &c"
                        + netty.getTotalBotBurstsBlocked()))
                .append(Component.newline())
                .append(ctx.message("&7• Rejected Connection-Flood Sockets: &c"
                        + netty.getTotalConnectionFloodsBlocked()
                        + " &8(limit " + netty.getMaxConcurrentConnectionsPerIp() + "/ip, "
                        + netty.getTrackedConcurrentConnectionIpCount() + " IPs tracked)"))
                .append(Component.newline())
                .append(ctx.message("&7• Packet Rate Limit: &f" + netty.getMaxPacketRatePerSecond()
                        + "/s &8(burst " + netty.getPacketRateBurst() + "/s)"))
                .append(Component.newline())
                .append(Chat.separator());
        ctx.send(message);
    }
}
