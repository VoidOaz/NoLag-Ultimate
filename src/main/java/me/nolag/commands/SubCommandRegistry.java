package me.nolag.commands;

import org.bukkit.command.CommandSender;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public final class SubCommandRegistry {

    private static final long PERMISSION_CACHE_NANOS = TimeUnit.MILLISECONDS.toNanos(1500L);
    private static final int MAX_PERMISSION_CACHE_ENTRIES = 256;

    private final List<SubCommand> ordered;
    private final Map<String, SubCommand> byName;
    private final Map<String, PermissionSnapshot> permissionCache = new ConcurrentHashMap<>();

    public SubCommandRegistry(List<SubCommand> commands) {
        if (commands == null || commands.isEmpty()) {
            throw new IllegalArgumentException("commands cannot be empty");
        }
        this.ordered = List.copyOf(commands);
        Map<String, SubCommand> lookup = new LinkedHashMap<>();
        for (SubCommand command : this.ordered) {
            put(lookup, command.name(), command);
            for (String alias : command.aliases()) {
                put(lookup, alias, command);
            }
        }
        this.byName = Map.copyOf(lookup);
    }

    private static void put(Map<String, SubCommand> lookup, String key, SubCommand command) {
        if (key == null || key.isBlank()) {
            return;
        }
        SubCommand previous = lookup.put(key.toLowerCase(Locale.ROOT), command);
        if (previous != null && previous != command) {
            throw new IllegalArgumentException("duplicate subcommand alias: " + key);
        }
    }

    public SubCommand find(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return byName.get(raw.toLowerCase(Locale.ROOT));
    }

    public List<SubCommand> ordered() {
        return ordered;
    }

    public List<String> permittedNames(CommandSender sender) {
        if (sender == null) {
            return List.of();
        }
        String key = sender.getName() == null ? "console" : sender.getName();
        long now = System.nanoTime();
        PermissionSnapshot cached = permissionCache.get(key);
        if (cached != null && now - cached.sampledAtNanos() < PERMISSION_CACHE_NANOS) {
            return cached.names();
        }
        List<String> names = new ArrayList<>(ordered.size() + 4);
        for (SubCommand command : ordered) {
            if (sender.hasPermission("nolag.admin") || sender.hasPermission(command.permission())) {
                names.add(command.name());
            }
        }
        List<String> snapshot = List.copyOf(names);
        permissionCache.put(key, new PermissionSnapshot(now, snapshot));
        prunePermissionCache(now);
        return snapshot;
    }

    /**
     * Drops expired snapshots first and then the oldest samples. The cache is never cleared as a
     * whole: that would force a fresh {@code hasPermission} pass for every player and throw away
     * the remaining TTL.
     */
    private void prunePermissionCache(long now) {
        if (permissionCache.size() <= MAX_PERMISSION_CACHE_ENTRIES) {
            return;
        }
        permissionCache.entrySet().removeIf(entry ->
                now - entry.getValue().sampledAtNanos() >= PERMISSION_CACHE_NANOS);
        while (permissionCache.size() > MAX_PERMISSION_CACHE_ENTRIES) {
            String oldestKey = null;
            long oldestSample = Long.MAX_VALUE;
            for (Map.Entry<String, PermissionSnapshot> entry : permissionCache.entrySet()) {
                long sampledAt = entry.getValue().sampledAtNanos();
                if (sampledAt < oldestSample) {
                    oldestSample = sampledAt;
                    oldestKey = entry.getKey();
                }
            }
            if (oldestKey == null) {
                return;
            }
            permissionCache.remove(oldestKey);
        }
    }

    private record PermissionSnapshot(long sampledAtNanos, List<String> names) {
    }
}
