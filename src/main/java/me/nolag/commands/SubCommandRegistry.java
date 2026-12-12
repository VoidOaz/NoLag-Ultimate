package me.nolag.commands;

import org.bukkit.command.CommandSender;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class SubCommandRegistry {

    private final List<SubCommand> ordered;
    private final Map<String, SubCommand> byName;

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
        List<String> names = new ArrayList<>(ordered.size());
        boolean isAdmin = sender.hasPermission("nolag.admin");
        for (SubCommand command : ordered) {
            String perm = command.permission();
            if (perm == null || perm.isBlank() || isAdmin || sender.hasPermission(perm)) {
                names.add(command.name());
            }
        }
        return Collections.unmodifiableList(names);
    }
}
