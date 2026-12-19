package me.nolag.commands;

import me.nolag.NoLag;
import me.nolag.modules.antidupe.DupeProtectionModule;
import net.kyori.adventure.text.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class DupeCommand implements SubCommand {

    private static final List<String> READ_SUBCOMMANDS = List.of("status", "stats");
    private static final List<String> ADMIN_SUBCOMMANDS = List.of("reset");

    private final NoLag plugin;

    public DupeCommand(NoLag plugin) {
        this.plugin = plugin;
    }

    @Override
    public String name() {
        return "dupe";
    }

    @Override
    public List<String> aliases() {
        return List.of("antidupe", "dupe-protection");
    }

    @Override
    public String permission() {
        return "nolag.antidupe";
    }

    @Override
    public int maxArgs() {
        return 1;
    }

    @Override
    public String usage(String label) {
        return "/" + label + " dupe <status|stats|reset>";
    }

    @Override
    public void execute(CommandContext ctx, String[] args) {
        DupeProtectionModule dupe = plugin.getDupeProtectionModule();
        if (dupe == null) {
            ctx.prefixed("&cDupe protection module is unavailable.");
            return;
        }
        String sub = args.length > 1 && args[1] != null
                ? args[1].toLowerCase(Locale.ROOT) : "status";
        if (ADMIN_SUBCOMMANDS.contains(sub)) {
            if (ctx.deny("nolag.antidupe.admin")) {
                return;
            }
            dupe.resetStatistics();
            ctx.prefixed("&aDupe protection statistics have been reset!");
            return;
        }
        if (!READ_SUBCOMMANDS.contains(sub)) {
            ctx.prefixed("&cUnknown dupe subcommand. Use: &f" + usage(ctx.label()));
            return;
        }
        boolean folia = plugin.getSchedulerAdapter() != null && plugin.getSchedulerAdapter().isFolia();
        String mountStatus = dupe.isMountInventoryProtectionActive()
                ? (folia ? "&aEnabled (Region-guarded)" : "&aEnabled")
                : "&cDisabled";
        Component message = Chat.separator()
                .append(Component.newline())
                .append(ctx.message("&6&lDupe Protection Guard"))
                .append(Component.newline())
                .append(ctx.message("&7Status: " + (dupe.isEnabled() ? "&aEnabled" : "&cDisabled")
                        + " &8| &7Mount guard: " + mountStatus))
                .append(Component.newline())
                .append(ctx.message("&7Total blocked attempts: &e" + dupe.getTotalBlockedAttempts()))
                .append(Component.newline())
                .append(ctx.message("&7Piston-container: &e" + dupe.getPistonContainerBlocks()
                        + " &8| &7Mount inventory: &e" + dupe.getMountInventoryBlocks()
                        + " &8| &7Chunk overload: &e" + dupe.getChunkOverloadBlocks()))
                .append(Component.newline())
                .append(ctx.message("&7Portal-gravity: &e" + dupe.getPortalGravityBlocks()
                        + " &8| &7Death/disconnect: &e" + dupe.getDeathDisconnectBlocks()
                        + " &8| &7String/tripwire: &e" + dupe.getStringTripwireBlocks()))
                .append(Component.newline())
                .append(Chat.separator());
        ctx.send(message);
    }

    @Override
    public List<String> complete(CommandContext ctx, String[] args) {
        if (args.length != 2) {
            return List.of();
        }
        List<String> options = new ArrayList<>(READ_SUBCOMMANDS.size() + 1);
        options.addAll(READ_SUBCOMMANDS);
        if (ctx.has("nolag.antidupe.admin")) {
            options.addAll(ADMIN_SUBCOMMANDS);
        }
        return options;
    }
}
