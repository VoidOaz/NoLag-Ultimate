package me.nolag.commands;

import me.nolag.NoLag;
import me.nolag.modules.flood.FluidFloodProtectionModule;
import net.kyori.adventure.text.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class FloodCommand implements SubCommand {

    private static final List<String> SUBCOMMANDS = List.of("status", "reset");

    private final NoLag plugin;

    public FloodCommand(NoLag plugin) {
        this.plugin = plugin;
    }

    @Override
    public String name() {
        return "flood";
    }

    @Override
    public String permission() {
        return "nolag.flood";
    }

    @Override
    public int maxArgs() {
        return 1;
    }

    @Override
    public String usage(String label) {
        return "/" + label + " flood <status|reset>";
    }

    @Override
    public void execute(CommandContext ctx, String[] args) {
        FluidFloodProtectionModule flood = plugin.getFluidFloodModule();
        if (flood == null) {
            ctx.prefixed("&cFluid flood protection module is unavailable.");
            return;
        }
        String sub = args.length > 1 && args[1] != null ? args[1].toLowerCase(Locale.ROOT) : "status";
        if ("reset".equals(sub)) {
            if (ctx.deny("nolag.flood.admin")) {
                return;
            }
            flood.resetStatistics();
            ctx.prefixed("&aFluid flood statistics have been reset.");
            return;
        }
        if (!"status".equals(sub)) {
            ctx.prefixed("&cUnknown flood subcommand. Use: &f" + usage(ctx.label()));
            return;
        }

        Component message = Chat.separator()
                .append(Component.newline())
                .append(ctx.message("&6&lFluid Flood Protection"))
                .append(Component.newline())
                .append(ctx.message("&7Status: " + (flood.isEnabled() ? "&aEnabled" : "&cDisabled")))
                .append(Component.newline())
                .append(ctx.message("&7Cancelled fluid events: &e" + flood.getBlockedFlowCount()))
                .append(Component.newline())
                .append(ctx.message("&7Suppressed machines: &e" + flood.getSuppressedMachineCount()))
                .append(Component.newline())
                .append(ctx.message("&7Blocked dispensers: &e" + flood.getBlockedDispenserCount()
                        + " &8| &7Blocked source placements: &e" + flood.getBlockedSourceCount()))
                .append(Component.newline())
                .append(ctx.message("&7Deep inspections: &e" + flood.getDeepInspectionCount()
                        + " &8| &7Tracked worlds: &e" + flood.getTrackedWorldCount()
                        + " &8| &7Live zones: &e" + flood.getLiveZoneCount()))
                .append(Component.newline())
                .append(Chat.separator());
        ctx.send(message);
    }

    @Override
    public List<String> complete(CommandContext ctx, String[] args) {
        if (args.length != 2) {
            return List.of();
        }
        List<String> options = new ArrayList<>(SUBCOMMANDS.size());
        for (String sub : SUBCOMMANDS) {
            if (!"reset".equals(sub) || ctx.has("nolag.flood.admin")) {
                options.add(sub);
            }
        }
        return options;
    }
}
