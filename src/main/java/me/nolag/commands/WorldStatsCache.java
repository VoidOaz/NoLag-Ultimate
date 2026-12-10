package me.nolag.commands;

import org.bukkit.Bukkit;
import org.bukkit.World;

import java.util.concurrent.TimeUnit;

public final class WorldStatsCache {

    private static final long TTL_NANOS = TimeUnit.SECONDS.toNanos(5L);

    private volatile Snapshot snapshot = new Snapshot(0L, 0L, 0L);

    public Snapshot snapshot() {
        long now = System.nanoTime();
        Snapshot current = snapshot;
        if (now - current.sampledAtNanos() < TTL_NANOS || !Bukkit.isPrimaryThread()) {
            return current;
        }
        long entities = 0L;
        long chunks = 0L;
        try {
            for (World world : Bukkit.getWorlds()) {
                if (world == null) {
                    continue;
                }
                entities += entityCount(world);
                chunks += chunkCount(world);
            }
        } catch (RuntimeException | LinkageError exception) {
            return current;
        }
        Snapshot next = new Snapshot(entities, chunks, now);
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

    public record Snapshot(long entities, long chunks, long sampledAtNanos) {
    }
}
