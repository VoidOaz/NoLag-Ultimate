package me.nolag.commands;

import me.nolag.NoLag;
import me.nolag.platform.PlatformDetector;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;

public final class VersionCommand implements SubCommand {

    private final NoLag plugin;

    public VersionCommand(NoLag plugin) {
        this.plugin = plugin;
    }

    @Override
    public String name() {
        return "version";
    }

    @Override
    public String permission() {
        return "nolag.version";
    }

    @Override
    public void execute(CommandContext ctx, String[] args) {
        var versionChecker = plugin.getVersionChecker();
        String mcVersion = versionChecker == null ? null : versionChecker.getServerVersionString();
        if (mcVersion == null || mcVersion.isBlank()) {
            try {
                mcVersion = Bukkit.getBukkitVersion();
            } catch (RuntimeException exception) {
                mcVersion = "unknown";
            }
        }
        String platformName = PlatformDetector.getPlatformName(PlatformDetector.detect());
        Component message = ctx.prefixedMessage("&7NoLag-Ultimate Version &a")
                .append(Component.text(pluginVersion()))
                .append(Component.newline())
                .append(ctx.prefixedMessage("&7Running on Minecraft &b"))
                .append(Component.text(mcVersion))
                .append(ctx.message(" &7("))
                .append(Component.text(platformName))
                .append(ctx.message("&7)"));
        ctx.send(message);
    }

    private String pluginVersion() {
        try {
            String version = plugin.getPluginMeta().getVersion();
            if (version != null && !version.isBlank()) {
                return version;
            }
        } catch (RuntimeException | LinkageError exception) {
            // Fall through to the legacy description API.
        }
        try {
            return plugin.getDescription().getVersion();
        } catch (RuntimeException exception) {
            return "unknown";
        }
    }
}
