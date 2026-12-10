package me.nolag.commands;

import me.nolag.NoLag;
import me.nolag.platform.PlatformDetector;
import me.nolag.status.ModuleStatusRegistry;
import me.nolag.status.ModuleStatusState;
import net.kyori.adventure.text.Component;

public final class StatusCommand implements SubCommand {

    private final NoLag plugin;

    public StatusCommand(NoLag plugin) {
        this.plugin = plugin;
    }

    @Override
    public String name() {
        return "status";
    }

    @Override
    public String permission() {
        return "nolag.admin";
    }

    @Override
    public void execute(CommandContext ctx, String[] args) {
        Component message = Chat.separator()
                .append(Component.newline())
                .append(ctx.message("&6&lNoLag Module Compatibility"))
                .append(Component.newline())
                .append(ctx.message("&7Platform: &f"
                        + PlatformDetector.getPlatformName(PlatformDetector.detect())));
        var statuses = ModuleStatusRegistry.collect(plugin);
        for (ModuleStatusRegistry.ModuleStatus status : statuses) {
            String name = status.name() == null ? "unknown" : status.name();
            String detail = status.detail() == null ? "" : status.detail();
            message = message.append(Component.newline())
                    .append(ctx.message("&7• &f"))
                    .append(Component.text(name))
                    .append(ctx.message(": " + colorOf(status.state()) + labelOf(status.state())
                            + " &8| &7"))
                    .append(Component.text(detail));
        }
        message = message.append(Component.newline())
                .append(ctx.message("&8" + ModuleStatusRegistry.summary(statuses)));
        ctx.send(message.append(Component.newline()).append(Chat.separator()));
    }

    private static String colorOf(ModuleStatusState state) {
        return state == null ? "&7" : state.legacyColor();
    }

    private static String labelOf(ModuleStatusState state) {
        return state == null ? "Unknown" : state.label();
    }
}
