package me.nolag.commands;

import org.bukkit.command.CommandSender;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

public final class CommandCooldowns {

    private static final int DEFAULT_MAX_ENTRIES = 512;
    private static final long MAX_RETENTION_MILLIS = 10L * 60L * 1_000L;

    private static final Map<String, Long> LAST_RUN = new LinkedHashMap<>(256, 0.75f, true);

    private static volatile int maxEntries = DEFAULT_MAX_ENTRIES;

    private CommandCooldowns() {
    }

    public static void configure(int limit) {
        maxEntries = Math.max(64, Math.min(65_536, limit));
    }

    public static boolean allow(CommandSender sender, String key, long cooldownMillis) {
        if (sender == null || key == null) {
            return true;
        }
        String id = sender.getName() + ":" + key;
        long now = System.currentTimeMillis();
        synchronized (LAST_RUN) {
            Long previous = LAST_RUN.get(id);
            if (previous != null && now - previous < cooldownMillis) {
                return false;
            }
            LAST_RUN.put(id, now);
            prune(now);
        }
        return true;
    }

    private static void prune(long now) {
        int limit = maxEntries;
        if (LAST_RUN.size() <= limit) {
            return;
        }
        LAST_RUN.entrySet().removeIf(entry -> now - entry.getValue() > MAX_RETENTION_MILLIS);
        if (LAST_RUN.size() <= limit) {
            return;
        }
        Iterator<Map.Entry<String, Long>> iterator = LAST_RUN.entrySet().iterator();
        while (LAST_RUN.size() > limit && iterator.hasNext()) {
            iterator.next();
            iterator.remove();
        }
    }
}
