package me.nolag.commands;

import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

public final class CommandCooldowns {

    private static final int DEFAULT_MAX_ENTRIES = 512;
    private static final long MAX_RETENTION_NANOS = TimeUnit.MINUTES.toNanos(10L);
    private static final int PRUNE_INTERVAL = 64;

    private static final ConcurrentHashMap<String, CooldownEntry> LAST_RUN = new ConcurrentHashMap<>(256);
    private static final ConcurrentLinkedQueue<OrderNode> INSERTION_ORDER = new ConcurrentLinkedQueue<>();
    private static final AtomicLong SEQUENCE = new AtomicLong();
    private static final AtomicInteger WRITE_COUNT = new AtomicInteger();
    private static final ReentrantLock PRUNE_LOCK = new ReentrantLock();

    private static volatile int maxEntries = DEFAULT_MAX_ENTRIES;

    private record CooldownEntry(long timestampNanos, long seq) {
    }

    private record OrderNode(String id, long seq) {
    }

    private CommandCooldowns() {
    }

    public static void configure(int limit) {
        maxEntries = Math.max(64, Math.min(65_536, limit));
    }

    public static void clear() {
        PRUNE_LOCK.lock();
        try {
            LAST_RUN.clear();
            INSERTION_ORDER.clear();
            WRITE_COUNT.set(0);
        } finally {
            PRUNE_LOCK.unlock();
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
        CooldownEntry current = LAST_RUN.get(id);
        if (current != null && nowNanos - current.timestampNanos() < cooldownNanos) {
            return false;
        }

        final boolean[] allowed = new boolean[1];
        final long[] assignedSeq = new long[1];
        LAST_RUN.compute(id, (ignored, existing) -> {
            if (existing != null && nowNanos - existing.timestampNanos() < cooldownNanos) {
                allowed[0] = false;
                return existing;
            }
            allowed[0] = true;
            long seq = SEQUENCE.incrementAndGet();
            assignedSeq[0] = seq;
            return new CooldownEntry(nowNanos, seq);
        });
        if (!allowed[0]) {
            return false;
        }

        INSERTION_ORDER.offer(new OrderNode(id, assignedSeq[0]));
        int writes = WRITE_COUNT.incrementAndGet();
        if (LAST_RUN.size() > maxEntries || (writes & (PRUNE_INTERVAL - 1)) == 0) {
            prune(nowNanos);
        }
        return true;
    }

    static void clearForTest() {
        clear();
    }

    static int trackedSizeForTest() {
        return LAST_RUN.size();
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

    private static void prune(long now) {
        if (!PRUNE_LOCK.tryLock()) {
            if (LAST_RUN.size() <= maxEntries) {
                return;
            }
            PRUNE_LOCK.lock();
        }
        try {
            int limit = maxEntries;
            if (LAST_RUN.isEmpty()) {
                INSERTION_ORDER.clear();
                return;
            }
            LAST_RUN.entrySet().removeIf(entry -> now - entry.getValue().timestampNanos() > MAX_RETENTION_NANOS);
            while (LAST_RUN.size() > limit) {
                OrderNode oldest = INSERTION_ORDER.poll();
                if (oldest == null) {
                    break;
                }
                CooldownEntry current = LAST_RUN.get(oldest.id());
                if (current != null && current.seq() == oldest.seq()) {
                    LAST_RUN.remove(oldest.id(), current);
                }
            }
        } finally {
            PRUNE_LOCK.unlock();
        }
    }
}
