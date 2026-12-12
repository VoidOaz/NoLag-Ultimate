package me.nolag.commands;

import me.nolag.NoLag;

public final class ReloadCommand implements SubCommand {

    private final NoLag plugin;

    public ReloadCommand(NoLag plugin) {
        this.plugin = plugin;
    }

    @Override
    public String name() {
        return "reload";
    }

    @Override
    public String permission() {
        return "nolag.reload";
    }

    @Override
    public void execute(CommandContext ctx, String[] args) {
        if (!plugin.isEnabled() || plugin.getSchedulerAdapter() == null) {
            ctx.prefixed("&cConfiguration reload failed: scheduler is unavailable.");
            return;
        }
        ctx.prefixed("&eReloading configuration...");
        plugin.reloadPluginConfigAsync(reloaded -> {
            if (!plugin.isEnabled()) {
                return;
            }
            var messages = plugin.getMessageSettings();
            String body = reloaded
                    ? messages.reloadSuccess()
                    : "&cConfiguration reload failed or is already in progress. Check server logs.";
            ctx.sender().sendMessage(Chat.prefixed(messages.prefix(), body));
        });
    }
}
