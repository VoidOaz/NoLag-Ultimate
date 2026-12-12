package me.nolag.commands;

import org.bukkit.Bukkit;
import org.bukkit.World;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class WorldStatsCache {

    private static final long TTL_NANOS = TimeUnit.SECONDS.toNanos(5L);

    private final AtomicBoolean offThreadWarningLogged = new AtomicBoolean();
    private volatile Snapshot snapshot;

    public Snapshot snapshot() {
        long now = System.nanoTime();
        Snapshot current = snapshot;
        if (!Bukkit.isPrimaryThread()) {
            if (current != null) {
                return current;
            }
            if (offThreadWarningLogged.compareAndSet(false, true)) {
                Bukkit.getLogger().fine("[NoLag] WorldStatsCache queried off the primary thread before initial sampling.");
            }
            return new Snapshot(0L, 0L, now, false);
        }
        if (current != null && current.sampled() && now - current.sampledAtNanos() < TTL_NANOS) {
            return current;
        }
        long entities = 0L;
        long chunks = 0L;
        try {
            for (World world : Bukkit.getWorlds()) {
                entities += entityCount(world);
                chunks += chunkCount(world);
            }
        } catch (RuntimeException | LinkageError exception) {
            return current != null ? current : new Snapshot(0L, 0L, now, false);
        }
        Snapshot next = new Snapshot(entities, chunks, now, true);
        snapshot = next;
        return next;
    }

    private static int entityCount(World world) {
        try {
            return world.getEntityCount();
        } catch (RuntimeException | LinkageError exception) {
            return 0;
        }
    }

    private static int chunkCount(World world) {
        try {
            return world.getChunkCount();
        } catch (RuntimeException | LinkageError exception) {
            return 0;
        }
    }

    public record Snapshot(long entities, long chunks, long sampledAtNanos, boolean sampled) {
        public Snapshot(long entities, long chunks, long sampledAtNanos) {
            this(entities, chunks, sampledAtNanos, true);
        }
    }
}
