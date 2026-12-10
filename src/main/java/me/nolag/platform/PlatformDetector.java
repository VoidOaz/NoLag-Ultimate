package me.nolag.platform;

import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.ref.WeakReference;
import java.util.Locale;

public final class PlatformDetector {

    private PlatformDetector() {

    }

    public enum Platform {
        PAPER,
        PURPUR,
        SPIGOT,
        BUKKIT,
        FOLIA,
        UNKNOWN
    }

    private static volatile Platform CACHED_PLATFORM = null;
    private static volatile WeakReference<Server> CACHED_SERVER = new WeakReference<>(null);

    public static void resetCache() {
        CACHED_PLATFORM = null;
        CACHED_SERVER = new WeakReference<>(null);
    }

    public static Platform detect() {
        try {
            Server server = Bukkit.getServer();

            if (server == null) {
                return Platform.UNKNOWN;
            }

            Platform cached = CACHED_PLATFORM;
            if (cached != null && CACHED_SERVER.get() == server) {
                return cached;
            }

            String serverName = safeLower(server.getName());
            String serverVersion = safeLower(server.getVersion());
            String bukkitVersion = safeLower(Bukkit.getBukkitVersion());
            String serverClass = safeLower(server.getClass().getName());

            Platform detected;
            if (isRegionizedServerPresent()
                    || containsAny(serverName, "folia", "threadedregions")
                    || containsAny(serverVersion, "folia", "threadedregions")
                    || containsAny(bukkitVersion, "folia", "threadedregions")
                    || containsAny(serverClass, "folia", "threadedregions")) {
                detected = Platform.FOLIA;
            } else if (containsAny(serverName, "purpur")
                    || containsAny(serverVersion, "purpur")
                    || containsAny(bukkitVersion, "purpur")
                    || containsAny(serverClass, "purpur")) {
                detected = Platform.PURPUR;
            } else if (containsAny(serverName, "paper")
                    || containsAny(serverVersion, "paper")
                    || containsAny(bukkitVersion, "paper")
                    || containsAny(serverClass, "paper")) {
                detected = Platform.PAPER;
            } else if (containsAny(serverName, "spigot")
                    || containsAny(serverVersion, "spigot")
                    || containsAny(bukkitVersion, "spigot")
                    || containsAny(serverClass, "spigot")) {
                detected = Platform.SPIGOT;
            } else if (containsAny(serverName, "craftbukkit", "bukkit")
                    || containsAny(serverVersion, "craftbukkit", "bukkit")
                    || containsAny(bukkitVersion, "craftbukkit", "bukkit")
                    || containsAny(serverClass, "craftbukkit")) {
                detected = Platform.BUKKIT;
            } else {
                detected = Platform.UNKNOWN;
            }

            CACHED_SERVER = new WeakReference<>(server);
            CACHED_PLATFORM = detected;
            return detected;
        } catch (RuntimeException | LinkageError ignored) {
            return Platform.UNKNOWN;
        }
    }

    private static boolean isRegionizedServerPresent() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer",
                    false, PlatformDetector.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError ignored) {
            return false;
        }
    }

    /**
     * Null-safe Folia check for code paths that run before the scheduler adapter exists.
     */
    public static boolean isFolia(me.nolag.platform.SchedulerAdapter scheduler) {
        if (scheduler != null) {
            return scheduler.isFolia();
        }
        return detect() == Platform.FOLIA;
    }

    public static boolean isSupported(Platform platform) {
        if (platform == null) {
            return false;
        }

        return switch (platform) {
            case PAPER, PURPUR, FOLIA -> true;
            case SPIGOT, BUKKIT, UNKNOWN -> false;
        };
    }

    public static boolean enforceSupportedPlatform(JavaPlugin plugin) {
        if (plugin == null) {
            return false;
        }

        Platform platform = detect();

        if (isSupported(platform)) {
            return true;
        }

        String platformName = getPlatformName(platform);

        plugin.getLogger().severe("========================================");
        plugin.getLogger().severe("UNSUPPORTED SERVER PLATFORM");
        plugin.getLogger().severe("Detected platform: " + platformName);
        plugin.getLogger().severe("");
        plugin.getLogger().severe(
                "Supported platforms: Paper, Purpur, Folia (Paper API required)"
        );
        plugin.getLogger().severe(
                "NoLag-Ultimate cannot run on this server platform."
        );
        plugin.getLogger().severe(
                "The plugin will now disable itself."
        );
        plugin.getLogger().severe("========================================");

        try {
            Bukkit.getPluginManager().disablePlugin(plugin);
        } catch (RuntimeException ignored) {}

        return false;
    }

    public static String getPlatformName(Platform platform) {
        if (platform == null) {
            return "Unknown";
        }

        return switch (platform) {
            case PAPER -> "Paper";
            case PURPUR -> "Purpur";
            case SPIGOT -> "Spigot";
            case BUKKIT -> "Bukkit/CraftBukkit";
            case FOLIA -> "Folia";
            case UNKNOWN -> "Unknown";
        };
    }

    private static String safeLower(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        return value.toLowerCase(Locale.ROOT);
    }

    private static boolean containsAny(String value, String... identifiers) {
        if (value == null || value.isEmpty() || identifiers == null) {
            return false;
        }

        for (String identifier : identifiers) {
            if (identifier != null
                    && !identifier.isEmpty()
                    && value.contains(identifier.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }

        return false;
    }
}
