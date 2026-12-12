package me.nolag.commands;

import me.nolag.NoLag;
import me.nolag.platform.PlatformDetector;
import me.nolag.status.ModuleStatusRegistry;
import me.nolag.status.ModuleStatusState;
import net.kyori.adventure.text.Component;

import java.util.ArrayList;
import java.util.List;

public final class StatusCommand implements SubCommand {

    private static final int MODULES_PER_PAGE = 7;
    private static final int MAX_DETAIL_LENGTH = 160;

    private final NoLag plugin;

    public StatusCommand(NoLag plugin) {
        this.plugin = plugin;
    }

    @Override
    public String name() {
        return "status";
    }

    @Override
    public String permission() {
        return "nolag.admin";
    }

    @Override
    public int maxArgs() {
        return 1;
    }

    @Override
    public String usage(String label) {
        return "/" + label + " status [page]";
    }

    @Override
    public List<String> complete(CommandContext ctx, String[] args) {
        if (args.length != 2) {
            return List.of();
        }
        var statuses = ModuleStatusRegistry.collect(plugin);
        int totalPages = totalPages(statuses.size());
        List<String> pages = new ArrayList<>(totalPages);
        for (int i = 1; i <= totalPages; i++) {
            pages.add(Integer.toString(i));
        }
        return pages;
    }

    @Override
    public void execute(CommandContext ctx, String[] args) {
        var statuses = ModuleStatusRegistry.collect(plugin);
        int totalPages = totalPages(statuses.size());
        int page = 1;
        if (args.length > 1 && args[1] != null && !args[1].isBlank()) {
            try {
                page = Integer.parseInt(args[1].trim());
            } catch (NumberFormatException ignored) {
                ctx.prefixed("&cInvalid page number. Use: &f" + usage(ctx.label()));
                return;
            }
            if (page < 1 || page > totalPages) {
                ctx.prefixed("&cPage must be between &e1&c and &e" + totalPages + "&c.");
                return;
            }
        }

        Component message = Chat.separator()
                .append(Component.newline())
                .append(ctx.message("&6&lNoLag Module Compatibility &7(Page &e" + page + "&7/&e" + totalPages + "&7)"))
                .append(Component.newline())
                .append(ctx.message("&7Platform: &f"
                        + PlatformDetector.getPlatformName(PlatformDetector.detect())));

        int fromIndex = (page - 1) * MODULES_PER_PAGE;
        int toIndex = Math.min(statuses.size(), fromIndex + MODULES_PER_PAGE);
        for (int i = fromIndex; i < toIndex; i++) {
            ModuleStatusRegistry.ModuleStatus status = statuses.get(i);
            String name = status.name() == null ? "unknown" : status.name();
            String detail = truncate(status.detail(), MAX_DETAIL_LENGTH);
            message = message.append(Component.newline())
                    .append(ctx.message("&7• &f"))
                    .append(Component.text(name))
                    .append(ctx.message(": " + colorOf(status.state()) + labelOf(status.state())
                            + (detail.isEmpty() ? "" : " &8| &7")))
                    .append(detail.isEmpty() ? Component.empty() : Component.text(detail));
        }

        message = message.append(Component.newline())
                .append(ctx.message("&8" + ModuleStatusRegistry.summary(statuses)));
        if (totalPages > 1) {
            int nextPage = page < totalPages ? page + 1 : 1;
            message = message.append(Component.newline())
                    .append(ctx.message("&7Use &f/" + ctx.label() + " status " + nextPage
                            + " &7to view page " + nextPage + "/" + totalPages + "."));
        }
        ctx.send(message.append(Component.newline()).append(Chat.separator()));
    }

    static int totalPages(int moduleCount) {
        return Math.max(1, (moduleCount + MODULES_PER_PAGE - 1) / MODULES_PER_PAGE);
    }

    static String truncate(String detail, int maxLength) {
        if (detail == null || detail.isBlank()) {
            return "";
        }
        if (detail.length() <= maxLength || maxLength <= 3) {
            return detail;
        }
        return detail.substring(0, maxLength - 3) + "...";
    }

    private static String colorOf(ModuleStatusState state) {
        return state == null ? "&7" : state.legacyColor();
    }

    private static String labelOf(ModuleStatusState state) {
        return state == null ? "Unknown" : state.label();
    }
}
