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
import java.util.function.Function;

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
        if (args.length >= 3 && args.length <= 6 && ("unfreeze".equalsIgnoreCase(args[1])
                || "exempt".equalsIgnoreCase(args[1])
                || "unexempt".equalsIgnoreCase(args[1]))) {
            List<String> names = new java.util.ArrayList<>();
            for (World world : Bukkit.getWorlds()) {
                names.add(world.getName());
            }
            if (args.length == 3) {
                return names;
            }
            if (args.length >= 4 && args.length <= 6) {
                return List.of("0");
            }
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
        String action = args.length > 1 && args[1] != null ? args[1].toLowerCase(Locale.ROOT) : "status";
        switch (action) {
            case "status" -> {
                if (args.length > 2) {
                    ctx.prefixed("&cUsage: &f" + usage(ctx.label()));
                    return;
                }
                sendStatus(ctx, module);
            }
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
        if (args.length == 2) {
            withTargetBlock(ctx, target -> {
                module.unfreeze(target);
                ctx.prefixed("&aFreeze lifted for &f" + describe(target)
                        + "&a and its redstone evidence was cleared.");
            });
            return;
        }
        if (args.length == 6) {
            executeAtCoordinates(ctx, args, target -> {
                module.unfreeze(target);
                return "&aFreeze lifted for &f" + describe(target)
                        + "&a and its redstone evidence was cleared.";
            });
            return;
        }
        ctx.prefixed("&cUsage: &f" + usage(ctx.label()));
    }

    private void setExempt(CommandContext ctx, RedstoneLagDetectorModule module, String[] args, boolean exempt) {
        if (args.length == 3) {
            String worldName = args[2];
            World world = worldName == null ? null : Bukkit.getWorld(worldName);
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

        if (args.length == 2) {
            withTargetBlock(ctx, target -> {
                if (exempt) {
                    module.exemptBlock(target);
                } else {
                    module.unexemptBlock(target);
                }
                ctx.prefixed((exempt ? "&aExempted &f" : "&aRemoved exemption for &f") + describe(target));
            });
            return;
        }

        if (args.length == 6) {
            executeAtCoordinates(ctx, args, target -> {
                if (exempt) {
                    module.exemptBlock(target);
                } else {
                    module.unexemptBlock(target);
                }
                return (exempt ? "&aExempted &f" : "&aRemoved exemption for &f") + describe(target);
            });
            return;
        }

        ctx.prefixed("&cUsage: &f" + usage(ctx.label()));
    }

    private void withTargetBlock(CommandContext ctx, java.util.function.Consumer<Block> action) {
        CommandSender sender = ctx.sender();
        if (!(sender instanceof Player player)) {
            ctx.prefixed("&cSpecify &f<world> <x> <y> <z>&c from console.");
            return;
        }
        var scheduler = plugin.getSchedulerAdapter();
        if (scheduler != null && (scheduler.isFolia() || !Bukkit.isPrimaryThread())) {
            var handle = scheduler.runEntity(player, () -> {
                if (!player.isOnline()) {
                    return;
                }
                applyTargetBlockAction(ctx, player, action);
            }, () -> ctx.prefixed("&cPlayer is no longer available."));
            if (handle == null || handle.isCancelled()) {
                ctx.prefixed("&cScheduler unavailable; could not inspect your targeted block.");
            }
            return;
        }
        if (!Bukkit.isPrimaryThread()) {
            ctx.prefixed("&cScheduler unavailable; could not inspect your targeted block safely.");
            return;
        }
        applyTargetBlockAction(ctx, player, action);
    }

    private void applyTargetBlockAction(CommandContext ctx, Player player,
                                        java.util.function.Consumer<Block> action) {
        Block target = resolveTargetBlock(player);
        if (target == null) {
            ctx.prefixed("&cLook at a block within " + TARGET_RANGE
                    + " blocks, or give &f<world> <x> <y> <z>&c.");
            return;
        }
        action.accept(target);
    }

    private void executeAtCoordinates(CommandContext ctx, String[] args, Function<Block, String> action) {
        World world = args[2] == null ? null : Bukkit.getWorld(args[2]);
        if (world == null) {
            ctx.prefixed("&cUnknown world: &f" + args[2]);
            return;
        }
        int x;
        int y;
        int z;
        try {
            x = Integer.parseInt(args[3]);
            y = Integer.parseInt(args[4]);
            z = Integer.parseInt(args[5]);
        } catch (NumberFormatException notANumber) {
            ctx.prefixed("&cInvalid coordinates. Usage: &f" + usage(ctx.label()));
            return;
        }
        if (y < world.getMinHeight() || y >= world.getMaxHeight()) {
            ctx.prefixed("&cY coordinate out of world bounds (&f"
                    + world.getMinHeight() + ".." + (world.getMaxHeight() - 1) + "&c).");
            return;
        }
        int chunkX = x >> 4;
        int chunkZ = z >> 4;
        Location targetLocation = new Location(world, x, y, z);
        var scheduler = plugin.getSchedulerAdapter();
        if (scheduler != null) {
            var handle = scheduler.runRegion(targetLocation, () -> {
                if (!world.isChunkLoaded(chunkX, chunkZ)) {
                    ctx.prefixedSafe("&cChunk is not loaded at &f"
                            + world.getName() + " " + x + " " + y + " " + z + "&c.");
                    return;
                }
                String feedback = action.apply(world.getBlockAt(x, y, z));
                if (feedback != null) {
                    ctx.prefixedSafe(feedback);
                }
            });
            if (handle == null || handle.isCancelled()) {
                ctx.prefixed("&cScheduler unavailable; could not access block at &f"
                        + world.getName() + " " + x + " " + y + " " + z + "&c.");
            }
            return;
        }
        if (Bukkit.isPrimaryThread()) {
            if (!world.isChunkLoaded(chunkX, chunkZ)) {
                ctx.prefixedSafe("&cChunk is not loaded at &f"
                        + world.getName() + " " + x + " " + y + " " + z + "&c.");
                return;
            }
            String feedback = action.apply(world.getBlockAt(x, y, z));
            if (feedback != null) {
                ctx.prefixedSafe(feedback);
            }
        } else {
            ctx.prefixed("&cScheduler unavailable; could not access block safely.");
        }
    }

    static Block resolveTargetBlock(Player player) {
        return player == null ? null : player.getTargetBlockExact(TARGET_RANGE);
    }

    private static String describe(Block block) {
        return block.getWorld().getName() + " " + block.getX() + " " + block.getY() + " " + block.getZ();
    }

    private static String formatGate(double gate) {
        return gate <= 0.0D ? "off" : "TPS <= " + String.format(Locale.ROOT, "%.1f", gate);
    }
}
