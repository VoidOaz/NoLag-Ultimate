package me.nolag.commands;

import me.nolag.NoLag;
import me.nolag.modules.tnt.TNTProtectionModule;

import java.util.List;

/**
 * Reports what the TNT module is doing. Before this command the module had no counters at all, so
 * an unbounded entity map or a rejected spawn was invisible.
 */
public final class TntCommand implements SubCommand {

    private final NoLag plugin;

    public TntCommand(NoLag plugin) {
        this.plugin = plugin;
    }

    @Override
    public String name() {
        return "tnt";
    }

    @Override
    public List<String> aliases() {
        return List.of("tntprotection", "tntguard");
    }

    @Override
    public String permission() {
        return "nolag.tnt";
    }

    @Override
    public int maxArgs() {
        return 1;
    }

    @Override
    public String usage(String label) {
        return "/" + label + " tnt [status]";
    }

    @Override
    public void execute(CommandContext ctx, String[] args) {
        TNTProtectionModule module = plugin.getTntModule();
        if (module == null) {
            ctx.prefixed("&cTNT protection is unavailable on this server.");
            return;
        }
        ctx.prefixed("&6TNT protection: "
                + (module.isEnabled() ? "&aactive" : "&cdisabled")
                + " &7| per-chunk cap: " + (module.isCapEnabled() ? "&a" + "on" : "&coff")
                + " &7| chain guard: " + (module.isChainGuardEnabled() ? "&aon" : "&coff"));
        ctx.prefixed("&7Tracked entities: &e" + module.getTrackedEntityCount()
                + " &7| chunks: &e" + module.getTrackedChunkCount()
                + " &7| overflow (untracked, counted): &e" + module.getOverflowEntityCount());
        ctx.prefixed("&7Blocked primes: &e" + module.getBlockedPrimeCount()
                + " &7| cap rejections: &e" + module.getCapRejectionCount()
                + " &7| chain blocks: &e" + module.getChainBlockCount());
        ctx.prefixed("&7Explosions: &e" + module.getExplosionCount()
                + " &7| drop suppressions: &e" + module.getDropSuppressionCount());
        if (module.isTrackingDegraded()) {
            ctx.prefixed("&cEntity validation is degraded; counts rely on removal and chunk events only.");
        }
    }
}
