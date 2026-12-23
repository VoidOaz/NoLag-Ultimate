package me.nolag.modules.chunk;

import me.nolag.NoLag;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;

import java.util.concurrent.atomic.LongAdder;

public final class ChunkTelemetryModule implements Listener {

    private final NoLag plugin;
    private final LongAdder chunkLoadEvents = new LongAdder();
    private final LongAdder chunkUnloadEvents = new LongAdder();
    private volatile boolean stopped;

    public ChunkTelemetryModule(NoLag plugin) {
        if (plugin == null) {
            throw new IllegalArgumentException("plugin cannot be null");
        }
        this.plugin = plugin;
    }

    public void prepareShutdown() {
        stopped = true;
    }

    public void reload() {
        stopped = false;
    }

    public boolean isEnabled() {
        return !stopped && plugin.isEnabled();
    }

    public int getCurrentViewDistance() {
        int distance = Integer.MAX_VALUE;
        boolean found = false;
        for (World world : Bukkit.getWorlds()) {
            try {
                distance = Math.min(distance, world.getViewDistance());
                found = true;
            } catch (RuntimeException ignored) {
            }
        }
        return found ? distance : 0;
    }

    public int getCurrentSimulationDistance() {
        int distance = Integer.MAX_VALUE;
        boolean found = false;
        for (World world : Bukkit.getWorlds()) {
            try {
                distance = Math.min(distance, world.getSimulationDistance());
                found = true;
            } catch (RuntimeException ignored) {
            }
        }
        return found ? distance : 0;
    }

    public long getChunkLoadEvents() {
        return chunkLoadEvents.sum();
    }

    public long getChunkUnloadEvents() {
        return chunkUnloadEvents.sum();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChunkLoad(ChunkLoadEvent event) {
        if (!stopped) {
            chunkLoadEvents.increment();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent event) {
        if (!stopped) {
            chunkUnloadEvents.increment();
        }
    }
}
