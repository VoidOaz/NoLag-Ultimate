package me.nolag.commands;

import me.nolag.NoLag;
import me.nolag.text.AdventureText;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

public final class CommandContext {

    private final NoLag plugin;
    private final CommandSender sender;
    private final String label;
    private final String prefixRaw;
    private final Component prefix;
    private final String noPermissionRaw;

    private CommandContext(NoLag plugin, CommandSender sender, String label,
                           String prefixRaw, Component prefix, String noPermissionRaw) {
        this.plugin = plugin;
        this.sender = sender;
        this.label = label;
        this.prefixRaw = prefixRaw;
        this.prefix = prefix;
        this.noPermissionRaw = noPermissionRaw;
    }

    public static CommandContext create(NoLag plugin, CommandSender sender, String label) {
        String prefix = Chat.readConfig(plugin, "messages.prefix", Chat.DEFAULT_PREFIX);
        String noPermission = Chat.readConfig(plugin, "messages.no-permission", Chat.DEFAULT_NO_PERMISSION);
        String safeLabel = label == null || label.isBlank() ? "nolag" : label;
        return new CommandContext(plugin, sender, safeLabel, prefix, AdventureText.deserialize(prefix), noPermission);
    }

    public static CommandContext createForTabComplete(NoLag plugin, CommandSender sender, String label) {
        String safeLabel = label == null || label.isBlank() ? "nolag" : label;
        return new CommandContext(plugin, sender, safeLabel, "", Component.empty(), "");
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

    public void sendSafe(Component component) {
        if (component == null) {
            return;
        }
        var scheduler = plugin != null ? plugin.getSchedulerAdapter() : null;
        if (sender instanceof Player player) {
            Runnable deliver = () -> {
                if (player.isOnline()) {
                    player.sendMessage(component);
                }
            };
            if (scheduler != null && scheduler.isFolia()) {
                scheduler.runEntity(player, deliver);
                return;
            }
            if (Bukkit.isPrimaryThread()) {
                deliver.run();
            } else if (scheduler != null) {
                scheduler.runGlobal(deliver);
            } else if (plugin != null && plugin.isEnabled()) {
                Bukkit.getScheduler().runTask(plugin, deliver);
            }
            return;
        }
        if (scheduler != null && scheduler.isFolia()) {
            if (scheduler.isGlobalThread()) {
                sender.sendMessage(component);
            } else {
                scheduler.runGlobal(() -> sender.sendMessage(component));
            }
            return;
        }
        if (Bukkit.isPrimaryThread()) {
            sender.sendMessage(component);
        } else if (scheduler != null) {
            scheduler.runGlobal(() -> sender.sendMessage(component));
        } else if (plugin != null && plugin.isEnabled()) {
            Bukkit.getScheduler().runTask(plugin, () -> sender.sendMessage(component));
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

    public void prefixedSafe(String text) {
        sendSafe(Chat.prefixed(prefixRaw, text));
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
