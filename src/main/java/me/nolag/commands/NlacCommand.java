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
        CheckStats autoTotem = summarize(ac.getAutoTotemCheck());
        CheckStats boatFly = summarize(ac.getBoatFlyCheck());
        CheckStats speed = summarize(ac.getSpeedCheck());
        CheckStats reach = summarize(ac.getReachCheck());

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
                .append(ctx.message("&7AutoTotem: " + autoTotem.stateLabel()
                        + " &8| &7Kick: " + (ac.isEnabled() && ac.isAutoTotemKickEnabled()
                        ? "&aEnabled" : "&cDisabled")
                        + " &8| &7Detections: &e" + ac.getAutoTotemDetectionCount()
                        + " &8| &7Kicks: &e" + ac.getAutoTotemKickCount()
                        + " &8(&f" + ac.getAutoTotemRequiredConfirmations()
                        + "/" + ac.getAutoTotemConfirmationWindowSeconds() + "s&8)"))
                .append(Component.newline())
                .append(ctx.message("&7BoatFly: " + boatFly.stateLabel()
                        + " &8| &7Tracked VL: &e" + boatFly.vl()
                        + " &8| &7Violations: &e" + boatFly.detections()
                        + " &8| &7Kicks: &e" + boatFly.kicks()))
                .append(Component.newline())
                .append(ctx.message("&7Speed: " + speed.stateLabel()
                        + " &8| &7Tracked VL: &e" + speed.vl()
                        + " &8| &7Violations: &e" + speed.detections()
                        + " &8| &7Kicks: &e" + speed.kicks()))
                .append(Component.newline())
                .append(ctx.message("&7Reach: " + reach.stateLabel()
                        + " &8| &7Tracked VL: &e" + reach.vl()
                        + " &8| &7Violations: &e" + reach.detections()
                        + " &8| &7Kicks: &e" + reach.kicks()))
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

    private record CheckStats(String stateLabel, long vl, long detections, long kicks) {
        private static final CheckStats UNAVAILABLE = new CheckStats("&7unavailable", 0L, 0L, 0L);

        static CheckStats of(boolean enabled, long vl, long detections, long kicks) {
            return new CheckStats(enabled ? "&aEnabled" : "&cDisabled", vl, detections, kicks);
        }
    }

    private static CheckStats summarize(Object check) {
        if (check == null) {
            return CheckStats.UNAVAILABLE;
        }
        return switch (check) {
            case me.nolag.modules.anticheat.AutoTotemCheck value ->
                    CheckStats.of(value.isEnabled(), 0L, value.getDetectionCount(), value.getKickCount());
            case me.nolag.modules.anticheat.BoatFlyCheck value ->
                    CheckStats.of(value.isEnabled(), value.getTotalViolationLevel(),
                            value.getDetectionCount(), value.getKickCount());
            case me.nolag.modules.anticheat.SpeedCheck value ->
                    CheckStats.of(value.isEnabled(), value.getTotalViolationLevel(),
                            value.getDetectionCount(), value.getKickCount());
            case me.nolag.modules.anticheat.ReachCheck value ->
                    CheckStats.of(value.isEnabled(), value.getTotalViolationLevel(),
                            value.getDetectionCount(), value.getKickCount());
            default -> CheckStats.UNAVAILABLE;
        };
    }
}
