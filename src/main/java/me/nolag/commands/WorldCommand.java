package me.nolag.commands;

import me.nolag.NoLag;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;

public final class WorldCommand implements SubCommand {

    private final NoLag plugin;

    public WorldCommand(NoLag plugin) {
        this.plugin = plugin;
    }

    @Override
    public String name() {
        return "world";
    }

    @Override
    public String permission() {
        return "nolag.world";
    }

    @Override
    public void execute(CommandContext ctx, String[] args) {
        var worldModule = plugin.getWorldModule();
        String summary = worldModule == null
                ? "World optimization module is unavailable."
                : worldModule.getStatusSummary();
        Component message = Chat.separator()
                .append(Component.newline())
                .append(ctx.message("&6&lWorld Optimization Monitor"))
                .append(Component.newline())
                .append(Component.text(summary, NamedTextColor.GRAY))
                .append(Component.newline());
        if (plugin.getTPSMonitor() != null) {
            message = message.append(ctx.message(
                    "&7Actual TPS and MSPT values are never replaced by protected values."))
                    .append(Component.newline());
        }
        ctx.send(message.append(Chat.separator()));
    }
}
