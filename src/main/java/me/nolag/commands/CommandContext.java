package me.nolag.commands;

import me.nolag.NoLag;
import me.nolag.text.AdventureText;
import net.kyori.adventure.text.Component;
import org.bukkit.command.CommandSender;

public final class CommandContext {

    private final NoLag plugin;
    private final CommandSender sender;
    private final String label;
    private final String prefixRaw;
    private final Component prefix;
    private final String noPermissionRaw;

    private CommandContext(NoLag plugin, CommandSender sender, String label,
                           String prefixRaw, String noPermissionRaw) {
        this.plugin = plugin;
        this.sender = sender;
        this.label = label;
        this.prefixRaw = prefixRaw;
        this.prefix = AdventureText.deserialize(prefixRaw);
        this.noPermissionRaw = noPermissionRaw;
    }

    public static CommandContext create(NoLag plugin, CommandSender sender, String label) {
        String prefix = readConfig(plugin, "messages.prefix", Chat.DEFAULT_PREFIX);
        String noPermission = readConfig(plugin, "messages.no-permission", Chat.DEFAULT_NO_PERMISSION);
        String safeLabel = label == null || label.isBlank() ? "nolag" : label;
        return new CommandContext(plugin, sender, safeLabel, prefix, noPermission);
    }

    private static String readConfig(NoLag plugin, String key, String fallback) {
        try {
            String value = plugin.getConfig().getString(key, fallback);
            return value == null || value.isEmpty() ? fallback : value;
        } catch (RuntimeException exception) {
            return fallback;
        }
    }

    public NoLag plugin() {
        return plugin;
    }

    public CommandSender sender() {
        return sender;
    }

    public String label() {
        return label;
    }

    public String prefixRaw() {
        return prefixRaw;
    }

    public Component prefix() {
        return prefix;
    }

    public boolean has(String permission) {
        if (permission == null || permission.isBlank()) {
            return true;
        }
        return sender.hasPermission("nolag.admin") || sender.hasPermission(permission);
    }

    public boolean deny(String permission) {
        if (has(permission)) {
            return false;
        }
        send(noPermission());
        return true;
    }

    public Component noPermission() {
        return AdventureText.prefixed(prefixRaw, noPermissionRaw);
    }

    public void send(Component component) {
        if (component != null) {
            sender.sendMessage(component);
        }
    }

    public void reply(Component component) {
        send(component);
    }

    public void legacy(String text) {
        send(Chat.color(text));
    }

    public void prefixed(String text) {
        send(Chat.prefixed(prefixRaw, text));
    }

    public Component message(String text) {
        return Chat.color(text);
    }

    public Component prefixedMessage(String text) {
        return Chat.prefixed(prefixRaw, text);
    }

    public void separator() {
        send(Chat.separator());
    }
}
