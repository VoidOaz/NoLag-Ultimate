package me.nolag.commands;

import me.nolag.NoLag;
import me.nolag.modules.physics.PhysicsOptimizationModule;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class PhysicsCommand implements SubCommand {

    private final NoLag plugin;

    public PhysicsCommand(NoLag plugin) {
        this.plugin = plugin;
    }

    @Override
    public String name() {
        return "physics";
    }

    @Override
    public List<String> aliases() {
        return List.of("phys", "antilagmachine");
    }

    @Override
    public String permission() {
        return "nolag.physics";
    }

    @Override
    public int maxArgs() {
        return 1;
    }

    @Override
    public String usage(String label) {
        return "/" + label + " physics [status|restore|reset]";
    }

    @Override
    public List<String> complete(CommandContext ctx, String[] args) {
        if (args.length == 2) {
            List<String> options = new ArrayList<>(3);
            options.add("status");
            if (ctx.has("nolag.admin")) {
                options.add("restore");
                options.add("reset");
            }
            return options;
        }
        return List.of();
    }

    @Override
    public void execute(CommandContext ctx, String[] args) {
        PhysicsOptimizationModule module = plugin.getPhysicsModule();
        if (module == null) {
            ctx.prefixed("&cPhysics anti-lag module is unavailable on this server.");
            return;
        }
        String action = args.length > 1 && args[1] != null ? args[1].toLowerCase(Locale.ROOT) : "status";
        switch (action) {
            case "status" -> sendStatus(ctx, module);
            case "restore" -> {
                if (!ctx.has("nolag.admin")) {
                    ctx.prefixed("&cYou do not have permission to restore throttled physics blocks!");
                    return;
                }
                int scheduled = module.restoreThrottledBlocks();
                ctx.prefixed("&aQueued recovery updates for &e" + scheduled
                        + " &apreviously dampened redstone block(s).");
            }
            case "reset" -> {
                if (!ctx.has("nolag.admin")) {
                    ctx.prefixed("&cYou do not have permission to reset physics statistics!");
                    return;
                }
                module.resetStatistics();
                ctx.prefixed("&aPhysics anti-lag statistics were reset.");
            }
            default -> ctx.prefixed("&cUsage: &f" + usage(ctx.label()));
        }
    }

    private void sendStatus(CommandContext ctx, PhysicsOptimizationModule module) {
        double tps = Chat.tpsOf(plugin);
        String mode = module.isHardThrottleEnabled() ? "&eSoft Dampening" : "&bObservation Only";
        ctx.prefixed("&6Physics anti-lag: "
                + (module.isEnabled() ? "&aactive" : "&cdisabled")
                + " &7| Mode: " + mode
                + " &7| TPS: " + Chat.tpsColor(tps) + Chat.formatTps(tps));
        ctx.prefixed("&7Window: " + (module.isThrottleWindowActive() ? "&copen" : "&aclosed")
                + " &7(enter <= &e" + String.format(Locale.ROOT, "%.1f", module.getFreezeTps())
                + " &7/ exit >= &e" + String.format(Locale.ROOT, "%.1f", module.getExitTps()) + "&7)");
        ctx.prefixed("&7Tracked blocks: &e" + module.getTrackedBlockCount()
                + " &7| Dampened: &e" + module.getSuppressedUpdateCount()
                + " &7| Observed only: &e" + module.getObservationOnlyCount());
        ctx.prefixed("&7Recovered: &e" + module.getRecoveredUpdateCount()
                + " &7| Pending recovery: &e" + module.getPendingRecoveryCount());
    }
}
