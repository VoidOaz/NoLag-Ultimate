package me.nolag.commands;

import me.nolag.NoLag;
import me.nolag.performance.PerformanceImpactAnalyzer.SystemSample;
import net.kyori.adventure.text.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class PerformanceCommand implements SubCommand {

    private static final int MAX_ROWS = 10;

    private final NoLag plugin;

    public PerformanceCommand(NoLag plugin) {
        this.plugin = plugin;
    }

    @Override
    public String name() {
        return "performance";
    }

    @Override
    public List<String> aliases() {
        return List.of("perf");
    }

    @Override
    public String permission() {
        return "nolag.performance";
    }

    @Override
    public int maxArgs() {
        return 1;
    }

    @Override
    public String usage(String label) {
        return "/" + label + " performance [reset]";
    }

    @Override
    public List<String> complete(CommandContext ctx, String[] args) {
        if (args.length == 2 && ctx.has("nolag.admin")) {
            return List.of("reset");
        }
        return List.of();
    }

    @Override
    public void execute(CommandContext ctx, String[] args) {
        if (args.length > 1 && !"reset".equalsIgnoreCase(args[1])) {
            ctx.prefixed("&cUsage: &f" + usage(ctx.label()));
            return;
        }
        if (!CommandCooldowns.allow(ctx.sender(), "performance", 1500L)) {
            ctx.prefixed("&ePlease wait a moment before running this command again.");
            return;
        }
        if (args.length > 1) {
            if (!ctx.has("nolag.admin")) {
                ctx.prefixed("&cYou do not have permission to reset performance statistics!");
                return;
            }
            var target = plugin.getPerformanceAnalyzer();
            if (target == null) {
                ctx.prefixed("&cPerformance analyzer is unavailable.");
                return;
            }
            target.resetTotals();
            ctx.prefixed("&aPerformance statistics were reset.");
            return;
        }

        double tps = Chat.tpsOf(plugin);
        double mspt = Chat.msptOf(plugin);
        Component message = Chat.separator()
                .append(Component.newline())
                .append(ctx.message("&6&lPerformance Impact Analyzer"))
                .append(Component.newline())
                .append(ctx.message("&7TPS: " + Chat.tpsColor(tps) + Chat.formatTps(tps)
                        + " &8| MSPT: " + Chat.msptColor(mspt) + Chat.formatMspt(mspt)));

        var analyzer = plugin.getPerformanceAnalyzer();
        Map<String, SystemSample> samples = analyzer == null ? Map.of() : analyzer.snapshot();
        List<Map.Entry<String, SystemSample>> rows = new ArrayList<>(samples.entrySet());
        rows.sort(Comparator.comparingDouble((Map.Entry<String, SystemSample> e) -> e.getValue().totalMs())
                .reversed());
        int shown = Math.min(MAX_ROWS, rows.size());
        if (shown == 0) {
            message = message.append(Component.newline())
                    .append(ctx.message("&7No activity recorded yet."));
        } else {
            for (int i = 0; i < shown; i++) {
                Map.Entry<String, SystemSample> entry = rows.get(i);
                SystemSample sample = entry.getValue();
                message = message.append(Component.newline())
                        .append(ctx.message("&7• "))
                        .append(Component.text(entry.getKey()))
                        .append(ctx.message(": &e" + String.format(Locale.ROOT, "%.2f", sample.totalMs())
                                + "ms total &8| &f" + sample.calls()
                                + " calls &8| avg &f"
                                + String.format(Locale.ROOT, "%.3f", sample.averageMs())
                                + "ms &8| est. &b"
                                + String.format(Locale.ROOT, "%.2f", sample.estimatedMspt())
                                + "ms/tick (NoLag code only)"));
            }
            if (rows.size() > shown) {
                message = message.append(Component.newline())
                        .append(ctx.message("&7… and " + (rows.size() - shown) + " more categories."));
            }
        }
        ctx.send(message.append(Component.newline()).append(Chat.separator()));
    }
}
