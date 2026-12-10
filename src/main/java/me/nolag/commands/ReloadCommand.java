package me.nolag.commands;

import me.nolag.NoLag;
import net.kyori.adventure.text.Component;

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
        ctx.prefixed("&eReloading configuration...");
        String successText = readMessage("messages.reload-success",
                "&aConfiguration successfully reloaded!");
        Component success = ctx.prefixedMessage(successText);
        Component failure = ctx.prefixedMessage(
                "&cConfiguration reload failed or is already in progress. Check server logs.");
        plugin.reloadPluginConfigAsync(reloaded -> {
            if (!plugin.isEnabled()) {
                return;
            }
            ctx.sender().sendMessage(reloaded ? success : failure);
        });
    }

    private String readMessage(String key, String fallback) {
        try {
            String value = plugin.getConfig().getString(key, fallback);
            return value == null || value.isEmpty() ? fallback : value;
        } catch (RuntimeException exception) {
            return fallback;
        }
    }
}
