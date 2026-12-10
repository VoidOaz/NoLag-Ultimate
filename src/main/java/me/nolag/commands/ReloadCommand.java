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
        ctx.prefixed("&eReloading configuration...");
        plugin.reloadPluginConfigAsync(reloaded -> {
            if (!plugin.isEnabled()) {
                return;
            }
            String prefix = readConfig("messages.prefix", Chat.DEFAULT_PREFIX);
            String body = reloaded
                    ? readConfig("messages.reload-success", "&aConfiguration successfully reloaded!")
                    : "&cConfiguration reload failed or is already in progress. Check server logs.";
            ctx.sender().sendMessage(Chat.prefixed(prefix, body));
        });
    }

    private String readConfig(String key, String fallback) {
        try {
            String value = plugin.getConfig().getString(key, fallback);
            return value == null || value.isEmpty() ? fallback : value;
        } catch (RuntimeException exception) {
            return fallback;
        }
    }
}
