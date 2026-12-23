package me.nolag.commands;

import me.nolag.NoLag;
import me.nolag.modules.itemguard.CancelledPlacementDropGuard;

import java.util.List;
import java.util.Locale;

public final class PlacementGuardCommand implements SubCommand {

    private final NoLag plugin;

    public PlacementGuardCommand(NoLag plugin) {
        this.plugin = plugin;
    }

    @Override
    public String name() {
        return "itemguard";
    }

    @Override
    public List<String> aliases() {
        return List.of("placementguard");
    }

    @Override
    public String permission() {
        return "nolag.itemguard";
    }

    @Override
    public int maxArgs() {
        return 1;
    }

    @Override
    public String usage(String label) {
        return "/" + label + " itemguard <status|reset>";
    }

    @Override
    public void execute(CommandContext ctx, String[] args) {
        CancelledPlacementDropGuard guard = plugin.getCancelledPlacementDropGuard();
        if (guard == null) {
            ctx.prefixed("&cPlacement drop guard is unavailable.");
            return;
        }
        String sub = args.length > 1 && args[1] != null
                ? args[1].toLowerCase(Locale.ROOT) : "status";
        if ("reset".equals(sub)) {
            if (ctx.deny("nolag.itemguard.admin")) {
                return;
            }
            guard.resetStatistics();
            ctx.prefixed("&aPlacement drop guard statistics have been reset.");
            return;
        }
        if (!"status".equals(sub) && !"stats".equals(sub)) {
            ctx.prefixed("&cUnknown subcommand. Use: &f" + usage(ctx.label()));
            return;
        }
        ctx.prefixed("&6&lCancelled Placement Drop Guard"
                + "\n&7Status: " + (guard.isEnabled() ? "&aEnabled" : "&cDisabled")
                + "\n&7Blocked drops: &e" + guard.getBlockedDrops());
    }

    @Override
    public List<String> complete(CommandContext ctx, String[] args) {
        if (args.length != 2) {
            return List.of();
        }
        return ctx.has("nolag.itemguard.admin")
                ? List.of("status", "stats", "reset")
                : List.of("status", "stats");
    }
}
