package me.nolag.util;

import org.bukkit.World;
import org.bukkit.entity.Player;

import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class FeatureGuard {

    private static final int MAX_BYPASS_CHUNKS = 2_048;

    private volatile WhitelistState whitelistState = new WhitelistState(Set.of(), new ConcurrentHashMap<>());
    private final Object bypassLock = new Object();
    private final LinkedHashMap<ChunkRef, Long> chunkBypasses = new LinkedHashMap<>(128, 0.75f, false);
    private volatile String bypassPermission;
    private final long bypassGraceNanos;

    public FeatureGuard(String defaultBypassPermission, long bypassGraceNanos) {
        this.bypassPermission = defaultBypassPermission == null ? "" : defaultBypassPermission;
        this.bypassGraceNanos = Math.max(1L, bypassGraceNanos);
    }

    public synchronized void configure(Collection<String> worldNames, String permission) {
        Set<String> nextNames;
        if (worldNames == null || worldNames.isEmpty()) {
            nextNames = Set.of();
        } else {
            Set<String> normalized = new HashSet<>(worldNames.size());
            for (String name : worldNames) {
                if (name != null && !name.isBlank()) {
                    normalized.add(name.trim().toLowerCase(Locale.ROOT));
                }
            }
            nextNames = Set.copyOf(normalized);
        }
        this.bypassPermission = permission == null ? "" : permission;
        this.whitelistState = new WhitelistState(nextNames, new ConcurrentHashMap<>());
    }

    public boolean isWorldWhitelisted(World world) {
        if (world == null) {
            return false;
        }
        WhitelistState state = this.whitelistState;
        Set<String> allowed = state.names();
        if (allowed.isEmpty()) {
            return false;
        }
        UUID worldId = world.getUID();
        ConcurrentHashMap<UUID, Boolean> cache = state.cache();
        Boolean cached = cache.get(worldId);
        if (cached != null) {
            return cached;
        }
        boolean whitelisted = allowed.contains(world.getName().toLowerCase(Locale.ROOT));
        cache.put(worldId, whitelisted);
        return whitelisted;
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
        long expiresAt = nowNanos + bypassGraceNanos;
        synchronized (bypassLock) {
            if (chunkBypasses.containsKey(key)) {
                chunkBypasses.remove(key);
            } else {
                evictExpiredHeadLocked(nowNanos);
                while (chunkBypasses.size() >= MAX_BYPASS_CHUNKS) {
                    Iterator<Map.Entry<ChunkRef, Long>> iterator = chunkBypasses.entrySet().iterator();
                    if (!iterator.hasNext()) {
                        break;
                    }
                    iterator.next();
                    iterator.remove();
                }
            }
            chunkBypasses.put(key, expiresAt);
        }
    }

    private void evictExpiredHeadLocked(long nowNanos) {
        int checked = 0;
        Iterator<Map.Entry<ChunkRef, Long>> iterator = chunkBypasses.entrySet().iterator();
        while (iterator.hasNext() && checked < 8) {
            Map.Entry<ChunkRef, Long> entry = iterator.next();
            if (entry.getValue() - nowNanos <= 0L) {
                iterator.remove();
                checked++;
            } else {
                break;
            }
        }
    }

    public boolean isChunkBypassed(UUID worldId, int chunkX, int chunkZ, long nowNanos) {
        if (worldId == null) {
            return false;
        }
        ChunkRef key = new ChunkRef(worldId, chunkX, chunkZ);
        synchronized (bypassLock) {
            if (chunkBypasses.isEmpty()) {
                return false;
            }
            Long until = chunkBypasses.get(key);
            if (until == null) {
                return false;
            }
            if (until - nowNanos > 0L) {
                return true;
            }
            chunkBypasses.remove(key);
            return false;
        }
    }

    public void pruneExpiredBypasses(long nowNanos) {
        synchronized (bypassLock) {
            if (chunkBypasses.isEmpty()) {
                return;
            }
            chunkBypasses.entrySet().removeIf(entry -> entry.getValue() - nowNanos <= 0L);
        }
    }

    public void onWorldUnload(World world) {
        if (world == null) {
            return;
        }
        UUID worldId = world.getUID();
        synchronized (bypassLock) {
            if (!chunkBypasses.isEmpty()) {
                chunkBypasses.keySet().removeIf(ref -> worldId.equals(ref.worldId()));
            }
        }
        whitelistState.cache().remove(worldId);
    }

    public void clear() {
        synchronized (bypassLock) {
            chunkBypasses.clear();
        }
        whitelistState.cache().clear();
    }

    int trackedBypassCountForTest() {
        synchronized (bypassLock) {
            return chunkBypasses.size();
        }
    }

    boolean isWorldCachedForTest(UUID worldId) {
        return worldId != null && whitelistState.cache().containsKey(worldId);
    }

    private record WhitelistState(Set<String> names, ConcurrentHashMap<UUID, Boolean> cache) {
    }

    private record ChunkRef(UUID worldId, int x, int z) {
    }
}
