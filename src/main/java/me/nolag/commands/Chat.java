package me.nolag.commands;

import me.nolag.NoLag;
import me.nolag.text.AdventureText;
import net.kyori.adventure.text.Component;

import java.util.Locale;
import java.util.logging.Level;

public final class Chat {

    public static final String SEPARATOR = "&8&m----------------------------------------";
    public static final String DEFAULT_PREFIX = "&8[&6NoLag&8] &r";
    public static final String DEFAULT_NO_PERMISSION =
            "&cYou do not have permission to use this command!";
    public static final String UNAVAILABLE = "unavailable";

    private static final Component SEPARATOR_COMPONENT = AdventureText.deserialize(SEPARATOR);

    private Chat() {
    }

    public static Component color(String text) {
        return AdventureText.deserialize(text);
    }

    public static Component separator() {
        return SEPARATOR_COMPONENT;
    }

    public static Component prefixed(String prefix, String message) {
        return AdventureText.prefixed(prefix, message);
    }

    public static String formatMspt(double value) {
        return validMspt(value) ? String.format(Locale.ROOT, "%.2fms", value) : UNAVAILABLE;
    }

    public static boolean validMspt(double value) {
        return Double.isFinite(value) && value >= 0.0D;
    }

    public static String msptColor(double value) {
        if (!validMspt(value)) {
            return "&7";
        }
        return value < 40.0D ? "&a" : (value < 50.0D ? "&e" : "&c");
    }

    public static String formatTps(double tps) {
        if (!Double.isFinite(tps) || tps < 0.0D) {
            return UNAVAILABLE;
        }
        return String.format(Locale.ROOT, "%.2f", Math.min(tps, 20.0D));
    }

    public static String tpsColor(double tps) {
        if (!Double.isFinite(tps) || tps < 0.0D) {
            return "&7";
        }
        return tps >= 18.0D ? "&a" : (tps >= 15.0D ? "&e" : "&c");
    }

    public static double tpsOf(NoLag plugin) {
        var monitor = plugin == null ? null : plugin.getTPSMonitor();
        return monitor == null ? Double.NaN : monitor.getTPS();
    }

    public static double msptOf(NoLag plugin) {
        var monitor = plugin == null ? null : plugin.getTPSMonitor();
        return monitor == null ? Double.NaN : monitor.getMSPT();
    }

    public static String pluginVersion(NoLag plugin) {
        if (plugin == null) {
            return "unknown";
        }
        try {
            String version = plugin.getPluginMeta().getVersion();
            return version == null || version.isBlank() ? "unknown" : version;
        } catch (RuntimeException | LinkageError exception) {
            plugin.getLogger().log(Level.FINE, "Failed to read plugin meta version", exception);
            return "unknown";
        }
    }

    public static String readConfig(NoLag plugin, String key, String fallback) {
        if (plugin == null || key == null) {
            return fallback;
        }
        try {
            String value = plugin.getConfig().getString(key, fallback);
            return value == null || value.isEmpty() ? fallback : value;
        } catch (RuntimeException exception) {
            plugin.getLogger().log(Level.FINE, "Failed to read config key '" + key + "'", exception);
            return fallback;
        }
    }
}
