package me.nolag.commands;

import java.util.List;

public interface SubCommand {

    String name();

    default List<String> aliases() {
        return List.of();
    }

    String permission();

    default int maxArgs() {
        return 0;
    }

    default String usage(String label) {
        return "/" + label + " " + name();
    }

    void execute(CommandContext ctx, String[] args);

    default List<String> complete(CommandContext ctx, String[] args) {
        return List.of();
    }
}
