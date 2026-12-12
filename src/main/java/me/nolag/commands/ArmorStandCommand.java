package me.nolag.commands;

import me.nolag.NoLag;
import me.nolag.modules.armorstand.ArmorStandModule;

import java.util.List;

public final class ArmorStandCommand implements SubCommand {

    private final NoLag plugin;

    public ArmorStandCommand(NoLag plugin) {
        this.plugin = plugin;
    }

    @Override
    public String name() {
        return "armorstand";
    }

    @Override
    public List<String> aliases() {
        return List.of("armorstands", "as");
    }

    @Override
    public String permission() {
        return "nolag.armorstand";
    }

    @Override
    public int maxArgs() {
        return 1;
    }

    @Override
    public String usage(String label) {
        return "/" + label + " armorstand [status]";
    }

    @Override
    public List<String> complete(CommandContext ctx, String[] args) {
        if (args.length == 2) {
            return List.of("status");
        }
        return List.of();
    }

    @Override
    public void execute(CommandContext ctx, String[] args) {
        if (args.length > 1 && !"status".equalsIgnoreCase(args[1])) {
            ctx.prefixed("&cUsage: &f" + usage(ctx.label()));
            return;
        }
        ArmorStandModule module = plugin.getArmorStandModule();
        if (module == null) {
            ctx.prefixed("&cThe Armor Stand limiter is unavailable on this server.");
            return;
        }
        ctx.prefixed("&6Armor Stand limiter: "
                + (module.isEnabled() ? "&aactive" : "&cdisabled")
                + " &7| limit per chunk: &e" + module.getLimitPerChunk());
        ctx.prefixed("&7Tracked stands: &e" + module.getTrackedEntityCount()
                + " &7| tracked chunks: &e" + module.getTrackedChunkCount());
        ctx.prefixed("&7Blocked placements: &e" + module.getBlockedPlacementCount()
                + " &7| blocked dispensers: &e" + module.getBlockedDispenserCount()
                + " &7| bypassed: &e" + module.getBypassedPlacementCount());
        ctx.prefixed("&7Chunks re-synced: &e" + module.getResyncedChunkCount());
    }
}
