package me.nolag.commands;

import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public final class CommandCooldowns {

    private static final int DEFAULT_MAX_ENTRIES = 512;
    private static final long MAX_RETENTION_NANOS = TimeUnit.MINUTES.toNanos(10L);
    private static final int PRUNE_INTERVAL = 64;

    private static final Object LOCK = new Object();
    private static final LinkedHashMap<String, Long> COOLDOWNS = new LinkedHashMap<>(256, 0.75f, false);

    private static volatile int maxEntries = DEFAULT_MAX_ENTRIES;
    private static int writeCount;

    private CommandCooldowns() {
    }

    public static void configure(int limit) {
        synchronized (LOCK) {
            maxEntries = Math.max(64, Math.min(65_536, limit));
            evictExcessLocked();
        }
    }

    public static void clear() {
        synchronized (LOCK) {
            COOLDOWNS.clear();
            writeCount = 0;
        }
    }

    public static boolean allow(CommandSender sender, String key, long cooldownMillis) {
        if (sender == null || key == null || cooldownMillis <= 0L) {
            return true;
        }
        String id = senderKey(sender) + ":" + key;
        return allowKey(id, cooldownMillis, System.nanoTime());
    }

    static boolean allowKey(String id, long cooldownMillis, long nowNanos) {
        if (id == null || cooldownMillis <= 0L) {
            return true;
        }
        long cooldownNanos = TimeUnit.MILLISECONDS.toNanos(cooldownMillis);
        synchronized (LOCK) {
            Long existing = COOLDOWNS.get(id);
            if (existing != null && nowNanos - existing < cooldownNanos) {
                return false;
            }
            if (existing != null) {
                COOLDOWNS.remove(id);
            }
            COOLDOWNS.put(id, nowNanos);
            writeCount++;
            if ((writeCount & (PRUNE_INTERVAL - 1)) == 0) {
                pruneExpiredLocked(nowNanos);
            }
            evictExcessLocked();
            return true;
        }
    }

    static void clearForTest() {
        clear();
    }

    static int trackedSizeForTest() {
        synchronized (LOCK) {
            return COOLDOWNS.size();
        }
    }

    private static String senderKey(CommandSender sender) {
        if (sender instanceof Player player) {
            return "player:" + player.getUniqueId();
        }
        String name = sender.getName();
        if (name == null) {
            return sender.getClass().getName() + ":<null>:" + System.identityHashCode(sender);
        }
        return sender.getClass().getName() + ":" + name;
    }

    private static void pruneExpiredLocked(long nowNanos) {
        if (COOLDOWNS.isEmpty()) {
            return;
        }
        Iterator<Map.Entry<String, Long>> iterator = COOLDOWNS.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, Long> entry = iterator.next();
            if (nowNanos - entry.getValue() > MAX_RETENTION_NANOS) {
                iterator.remove();
            }
        }
    }

    private static void evictExcessLocked() {
        int limit = maxEntries;
        while (COOLDOWNS.size() > limit) {
            Iterator<Map.Entry<String, Long>> iterator = COOLDOWNS.entrySet().iterator();
            if (!iterator.hasNext()) {
                break;
            }
            iterator.next();
            iterator.remove();
        }
    }
}
