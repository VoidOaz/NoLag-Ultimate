package me.nolag.commands;

import me.nolag.NoLag;
import me.nolag.modules.redstone.RedstoneLagDetectorModule;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Locale;

/**
 * Admin control for the redstone detector. Before this command existed, a false positive could
 * only be lifted by a restart or by disabling the module.
 */
public final class RedstoneCommand implements SubCommand {

    private static final int TARGET_RANGE = 8;

    private final NoLag plugin;

    public RedstoneCommand(NoLag plugin) {
        this.plugin = plugin;
    }

    @Override
    public String name() {
        return "redstone";
    }

    @Override
    public List<String> aliases() {
        return List.of("rs", "redstonedetector");
    }

    @Override
    public String permission() {
        return "nolag.redstone";
    }

    @Override
    public int maxArgs() {
        return 5;
    }

    @Override
    public String usage(String label) {
        return "/" + label + " redstone <status|unfreeze|exempt|unexempt> [world x y z]";
    }

    @Override
    public List<String> complete(CommandContext ctx, String[] args) {
        if (args.length == 2) {
            return List.of("status", "unfreeze", "exempt", "unexempt");
        }
        if (args.length == 3) {
            List<String> names = new java.util.ArrayList<>();
            for (World world : Bukkit.getWorlds()) {
                names.add(world.getName());
            }
            return names;
        }
        return List.of();
    }

    @Override
    public void execute(CommandContext ctx, String[] args) {
        RedstoneLagDetectorModule module = plugin.getRedstoneLagDetectorModule();
        if (module == null) {
            ctx.prefixed("&cRedstone lag detector is unavailable on this server.");
            return;
        }
        String action = args.length > 1 ? args[1].toLowerCase(Locale.ROOT) : "status";
        switch (action) {
            case "status" -> sendStatus(ctx, module);
            case "unfreeze" -> unfreeze(ctx, module, args);
            case "exempt" -> setExempt(ctx, module, args, true);
            case "unexempt" -> setExempt(ctx, module, args, false);
            default -> ctx.prefixed("&cUsage: &f" + usage(ctx.label()));
        }
    }

    private void sendStatus(CommandContext ctx, RedstoneLagDetectorModule module) {
        double tps = Chat.tpsOf(plugin);
        ctx.prefixed("&6Redstone detector: "
                + (module.isEnabled() ? "&aactive" : "&cdisabled")
                + " &7| TPS: " + Chat.tpsColor(tps) + Chat.formatTps(tps)
                + " &7| freeze gate: &e" + formatGate(module.getTpsGate()));
        ctx.prefixed("&7Observed: &e" + module.getObservedTransitions()
                + " &7| Suppressed: &e" + module.getSuppressedTransitions()
                + " &7| Ineffective: &e" + module.getIneffectiveSuppressions()
                + " &7| Confirmed: &e" + module.getConfirmedMachines());
        ctx.prefixed("&7Area-assisted: &e" + module.getAreaAssistedSuppressions()
                + " &7| Blocked by TPS gate: &e" + module.getTpsGateSkips()
                + " &7| Detector errors: &e" + module.getDetectorErrors());
        ctx.prefixed("&7Tracked blocks: &e" + module.getTrackedBlockCount()
                + " &7| chunks: &e" + module.getTrackedChunkCount()
                + " &7| worlds: &e" + module.getTrackedWorldCount()
                + " &7| exempt worlds: &e" + module.getExemptWorlds().size());
        ctx.prefixed("&7Thresholds: block score &e" + module.getChunkBlockScore()
                + " &7| area hot blocks &e" + module.getAreaHotBlockThreshold()
                + " &7| freeze &e" + module.getBaseFreezeMillis() + "ms"
                + " &7(cap &e" + module.getMaxFreezeMillis() + "ms&7)");
        ctx.prefixed("&7Target a block to lift its freeze: &f/" + ctx.label()
                + " redstone unfreeze&7, or exempt it: &f/" + ctx.label() + " redstone exempt");
    }

    private void unfreeze(CommandContext ctx, RedstoneLagDetectorModule module, String[] args) {
        Block target = resolveBlock(ctx, args);
        if (target == null) {
            ctx.prefixed("&cLook at a block within " + TARGET_RANGE
                    + " blocks, or give &f<world> <x> <y> <z>&c.");
            return;
        }
        module.unfreeze(target);
        ctx.prefixed("&aFreeze lifted for &f" + describe(target)
                + "&a and its redstone evidence was cleared.");
    }

    private void setExempt(CommandContext ctx, RedstoneLagDetectorModule module, String[] args, boolean exempt) {
        // "redstone exempt world <name>" or "redstone exempt" while looking at a block.
        if (args.length == 3) {
            String worldName = args[2];
            World world = Bukkit.getWorld(worldName);
            if (world == null) {
                ctx.prefixed("&cUnknown world: &f" + worldName);
                return;
            }
            if (exempt) {
                module.exemptWorld(world.getUID());
            } else {
                module.unexemptWorld(world.getUID());
            }
            ctx.prefixed((exempt ? "&aExempted world &f" : "&aRemoved world exemption &f") + world.getName());
            return;
        }

        Block target = resolveBlock(ctx, args);
        if (target == null) {
            ctx.prefixed("&cLook at a block within " + TARGET_RANGE
                    + " blocks, or give &f<world> <x> <y> <z>&c.");
            return;
        }
        if (exempt) {
            module.exemptBlock(target);
        } else {
            module.unexemptBlock(target);
        }
        ctx.prefixed((exempt ? "&aExempted &f" : "&aRemoved exemption for &f") + describe(target));
    }

    private Block resolveBlock(CommandContext ctx, String[] args) {
        if (args.length >= 6) {
            World world = Bukkit.getWorld(args[2]);
            if (world == null) {
                return null;
            }
            try {
                return world.getBlockAt(Integer.parseInt(args[3]),
                        Integer.parseInt(args[4]), Integer.parseInt(args[5]));
            } catch (NumberFormatException notANumber) {
                return null;
            }
        }
        CommandSender sender = ctx.sender();
        if (sender instanceof Player player) {
            Block target = player.getTargetBlockExact(TARGET_RANGE);
            if (target != null) {
                return target;
            }
            Location location = player.getLocation();
            return location.getWorld() == null ? null : location.getBlock();
        }
        return null;
    }

    private static String describe(Block block) {
        return block.getWorld().getName() + " " + block.getX() + " " + block.getY() + " " + block.getZ();
    }

    private static String formatGate(double gate) {
        return gate <= 0.0D ? "off" : "TPS <= " + String.format(Locale.ROOT, "%.1f", gate);
    }
}
