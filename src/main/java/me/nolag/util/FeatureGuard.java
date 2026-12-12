package me.nolag.util;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.util.Collection;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

public final class FeatureGuard {

    private static final int MAX_BYPASS_CHUNKS = 2_048;

    private final Map<World, Boolean> whitelistCache = new WeakHashMap<>();
    private final Map<ChunkRef, Long> chunkBypasses = new ConcurrentHashMap<>();
    private volatile Set<String> whitelistedWorldNames = Set.of();
    private volatile String bypassPermission;
    private final long bypassGraceNanos;

    public FeatureGuard(String defaultBypassPermission, long bypassGraceNanos) {
        this.bypassPermission = defaultBypassPermission == null ? "" : defaultBypassPermission;
        this.bypassGraceNanos = Math.max(1L, bypassGraceNanos);
    }

    public synchronized void configure(Collection<String> worldNames, String permission) {
        if (worldNames == null || worldNames.isEmpty()) {
            this.whitelistedWorldNames = Set.of();
        } else {
            Set<String> normalized = new HashSet<>(worldNames.size());
            for (String name : worldNames) {
                if (name != null && !name.isBlank()) {
                    normalized.add(name.trim().toLowerCase(Locale.ROOT));
                }
            }
            this.whitelistedWorldNames = Set.copyOf(normalized);
        }
        this.bypassPermission = permission == null ? "" : permission;
        if (isPrimaryServerThread()) {
            whitelistCache.clear();
        }
    }

    public boolean isWorldWhitelisted(World world) {
        if (world == null || whitelistedWorldNames.isEmpty()) {
            return false;
        }
        if (!isPrimaryServerThread()) {
            return whitelistedWorldNames.contains(world.getName().toLowerCase(Locale.ROOT));
        }
        synchronized (whitelistCache) {
            Boolean cached = whitelistCache.get(world);
            if (cached != null) {
                return cached;
            }
            boolean whitelisted = whitelistedWorldNames.contains(world.getName().toLowerCase(Locale.ROOT));
            whitelistCache.put(world, whitelisted);
            return whitelisted;
        }
    }

    public boolean hasBypass(Player player) {
        String permission = bypassPermission;
        return player != null && !permission.isEmpty() && player.hasPermission(permission);
    }

    public void markChunkBypass(UUID worldId, int chunkX, int chunkZ, long nowNanos) {
        if (worldId == null) {
            return;
        }
        ChunkRef key = new ChunkRef(worldId, chunkX, chunkZ);
        if (!chunkBypasses.containsKey(key) && chunkBypasses.size() >= MAX_BYPASS_CHUNKS) {
            pruneExpiredBypasses(nowNanos);
            if (chunkBypasses.size() >= MAX_BYPASS_CHUNKS) {
                ChunkRef oldestKey = null;
                Long oldestUntil = null;
                for (Map.Entry<ChunkRef, Long> entry : chunkBypasses.entrySet()) {
                    Long until = entry.getValue();
                    if (oldestUntil == null || until - oldestUntil < 0L) {
                        oldestUntil = until;
                        oldestKey = entry.getKey();
                    }
                }
                if (oldestKey != null) {
                    chunkBypasses.remove(oldestKey, oldestUntil);
                }
            }
        }
        chunkBypasses.put(key, nowNanos + bypassGraceNanos);
    }

    public boolean isChunkBypassed(UUID worldId, int chunkX, int chunkZ, long nowNanos) {
        if (worldId == null || chunkBypasses.isEmpty()) {
            return false;
        }
        ChunkRef key = new ChunkRef(worldId, chunkX, chunkZ);
        Long until = chunkBypasses.get(key);
        if (until == null) {
            return false;
        }
        if (until - nowNanos > 0L) {
            return true;
        }
        chunkBypasses.remove(key, until);
        return false;
    }

    public void pruneExpiredBypasses(long nowNanos) {
        if (chunkBypasses.isEmpty()) {
            return;
        }
        chunkBypasses.entrySet().removeIf(entry -> entry.getValue() - nowNanos <= 0L);
    }

    public void onWorldUnload(World world) {
        if (world == null) {
            return;
        }
        UUID worldId = world.getUID();
        if (!chunkBypasses.isEmpty()) {
            chunkBypasses.keySet().removeIf(ref -> worldId.equals(ref.worldId()));
        }
        if (isPrimaryServerThread()) {
            synchronized (whitelistCache) {
                whitelistCache.remove(world);
            }
        }
    }

    public void clear() {
        chunkBypasses.clear();
        if (isPrimaryServerThread()) {
            synchronized (whitelistCache) {
                whitelistCache.clear();
            }
        }
    }

    private static boolean isPrimaryServerThread() {
        return Bukkit.getServer() == null || Bukkit.isPrimaryThread();
    }

    private record ChunkRef(UUID worldId, int x, int z) {
    }
}
