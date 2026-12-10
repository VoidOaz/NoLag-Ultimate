package me.nolag.commands;

import me.nolag.NoLag;
import me.nolag.modules.anticheat.AntiCheatModule;
import net.kyori.adventure.text.Component;

import java.util.Map;

public final class NlacCommand implements SubCommand {

    private static final int MAX_REACH_COUNTERS = 8;

    private final NoLag plugin;

    public NlacCommand(NoLag plugin) {
        this.plugin = plugin;
    }

    @Override
    public String name() {
        return "nlac";
    }

    @Override
    public String permission() {
        return "nolag.anticheat.admin";
    }

    @Override
    public void execute(CommandContext ctx, String[] args) {
        AntiCheatModule ac = plugin.getAntiCheatModule();
        if (ac == null) {
            ctx.prefixed("&cAntiCheat module is unavailable.");
            return;
        }
        var autoTotem = ac.getAutoTotemCheck();
        var boatFly = ac.getBoatFlyCheck();
        var speed = ac.getSpeedCheck();
        var reach = ac.getReachCheck();

        Component message = Chat.separator()
                .append(Component.newline())
                .append(ctx.message("&6&l" + AntiCheatModule.DISPLAY_NAME));
        message = message.append(Component.newline())
                .append(ctx.message("&7Status: " + (ac.isEnabled() ? "&aEnabled" : "&cDisabled")))
                .append(Component.newline())
                .append(ctx.message("&7Configured checks: &e"
                        + String.join(", ", ac.getRegisteredCheckNames())))
                .append(Component.newline())
                .append(ctx.message("&7Tracked players: &e" + ac.getTrackedPlayerCount()
                        + " &7| Packet handlers: &e" + ac.getPacketProtectedCount()))
                .append(Component.newline())
                .append(ctx.message("&7Total confirmed detections: &e" + ac.getDetectionCount()
                        + " &7| Total kicks: &e" + ac.getKickCount()));

        message = message.append(Component.newline())
                .append(ctx.message("&7AutoTotem: " + state(autoTotem)
                        + " &8| &7Kick: " + (ac.isEnabled() && ac.isAutoTotemKickEnabled()
                        ? "&aEnabled" : "&cDisabled")
                        + " &8| &7Detections: &e" + ac.getAutoTotemDetectionCount()
                        + " &8| &7Kicks: &e" + ac.getAutoTotemKickCount()
                        + " &8(&f" + ac.getAutoTotemRequiredConfirmations()
                        + "/" + ac.getAutoTotemConfirmationWindowSeconds() + "s&8)"))
                .append(Component.newline())
                .append(ctx.message("&7BoatFly: " + state(boatFly)
                        + " &8| &7Tracked VL: &e" + violations(boatFly)
                        + " &8| &7Violations: &e" + detections(boatFly)
                        + " &8| &7Kicks: &e" + kicks(boatFly)))
                .append(Component.newline())
                .append(ctx.message("&7Speed: " + state(speed)
                        + " &8| &7Tracked VL: &e" + violations(speed)
                        + " &8| &7Violations: &e" + detections(speed)
                        + " &8| &7Kicks: &e" + kicks(speed)))
                .append(Component.newline())
                .append(ctx.message("&7Reach: " + state(reach)
                        + " &8| &7Tracked VL: &e" + violations(reach)
                        + " &8| &7Violations: &e" + detections(reach)
                        + " &8| &7Kicks: &e" + kicks(reach)))
                .append(Component.newline())
                .append(ctx.message("&7Kick brakes: &eBoatFly "
                        + (ac.isBoatFlyKickEnabled() ? "on" : "off")
                        + " &8| &eSpeed " + (ac.isSpeedKickEnabled() ? "on" : "off")))
                .append(Component.newline())
                .append(ctx.message("&7Packet classification: &e" + ac.getClassifiedPacketCount()
                        + " &7classified &8| &e" + ac.getUnclassifiedPacketCount()
                        + " &7unclassified inbound"));

        Map<String, Integer> reachCounts = ac.getReachCheckViolationCounts();
        message = message.append(Component.newline());
        if (reachCounts == null || reachCounts.isEmpty()) {
            message = message.append(ctx.message("&7Reach check counters: &fno violations recorded yet"));
        } else {
            message = message.append(ctx.message("&7Reach check counters: "));
            int written = 0;
            for (Map.Entry<String, Integer> entry : reachCounts.entrySet()) {
                if (written >= MAX_REACH_COUNTERS) {
                    break;
                }
                if (written > 0) {
                    message = message.append(ctx.message(" &8| "));
                }
                String key = entry.getKey() == null ? "unknown" : entry.getKey();
                message = message.append(ctx.message("&e"))
                        .append(Component.text(key))
                        .append(ctx.message("&7: &f" + entry.getValue()));
                written++;
            }
            if (reachCounts.size() > written) {
                message = message.append(ctx.message(" &8(+" + (reachCounts.size() - written) + " more)"));
            }
        }

        message = message.append(Component.newline())
                .append(ctx.message("&7Automatic bans: &cNever"))
                .append(Component.newline())
                .append(ctx.message("&7Settings: &fconfig.yml &7| Reload: &f/" + ctx.label() + " reload"))
                .append(Component.newline())
                .append(Chat.separator());
        ctx.send(message);
    }

    private static String state(Object check) {
        if (check == null) {
            return "&7unavailable";
        }
        return switch (check) {
            case me.nolag.modules.anticheat.AutoTotemCheck value
                    -> value.isEnabled() ? "&aEnabled" : "&cDisabled";
            case me.nolag.modules.anticheat.BoatFlyCheck value
                    -> value.isEnabled() ? "&aEnabled" : "&cDisabled";
            case me.nolag.modules.anticheat.SpeedCheck value
                    -> value.isEnabled() ? "&aEnabled" : "&cDisabled";
            case me.nolag.modules.anticheat.ReachCheck value
                    -> value.isEnabled() ? "&aEnabled" : "&cDisabled";
            default -> "&7unavailable";
        };
    }

    private static long violations(Object check) {
        return switch (check) {
            case me.nolag.modules.anticheat.BoatFlyCheck value -> value.getTotalViolationLevel();
            case me.nolag.modules.anticheat.SpeedCheck value -> value.getTotalViolationLevel();
            case me.nolag.modules.anticheat.ReachCheck value -> value.getTotalViolationLevel();
            default -> 0L;
        };
    }

    private static long detections(Object check) {
        return switch (check) {
            case me.nolag.modules.anticheat.AutoTotemCheck value -> value.getDetectionCount();
            case me.nolag.modules.anticheat.BoatFlyCheck value -> value.getDetectionCount();
            case me.nolag.modules.anticheat.SpeedCheck value -> value.getDetectionCount();
            case me.nolag.modules.anticheat.ReachCheck value -> value.getDetectionCount();
            default -> 0L;
        };
    }

    private static long kicks(Object check) {
        return switch (check) {
            case me.nolag.modules.anticheat.AutoTotemCheck value -> value.getKickCount();
            case me.nolag.modules.anticheat.BoatFlyCheck value -> value.getKickCount();
            case me.nolag.modules.anticheat.SpeedCheck value -> value.getKickCount();
            case me.nolag.modules.anticheat.ReachCheck value -> value.getKickCount();
            default -> 0L;
        };
    }
}
