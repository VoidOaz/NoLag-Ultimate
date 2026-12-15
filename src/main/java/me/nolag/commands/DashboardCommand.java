package me.nolag.commands;

import me.nolag.NoLag;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

public final class DashboardCommand implements SubCommand {

    private final NoLag plugin;

    public DashboardCommand(NoLag plugin) {
        this.plugin = plugin;
    }

    @Override
    public String name() {
        return "dashboard";
    }

    @Override
    public java.util.List<String> aliases() {
        return java.util.List.of("gui");
    }

    @Override
    public String permission() {
        return "nolag.dashboard";
    }

    @Override
    public void execute(CommandContext ctx, String[] args) {
        if (!(ctx.sender() instanceof Player player)) {
            ctx.prefixed("&cThis command can only be executed by in-game players!");
            return;
        }
        var gui = plugin.getDashboardGUI();
        if (gui == null) {
            ctx.prefixed("&cDashboard GUI is unavailable.");
            return;
        }
        var scheduler = plugin.getSchedulerAdapter();
        if (scheduler == null) {
            if (Bukkit.isPrimaryThread()) {
                gui.open(player);
            } else {
                ctx.prefixed("&cScheduler unavailable; dashboard cannot be opened safely.");
            }
            return;
        }
        var handle = scheduler.runEntity(player, () -> {
            if (player.isOnline()) {
                gui.open(player);
            }
        });
        if (handle == null || handle.isCancelled()) {
            ctx.prefixed("&cScheduler unavailable; dashboard cannot be opened right now.");
        }
    }
}
