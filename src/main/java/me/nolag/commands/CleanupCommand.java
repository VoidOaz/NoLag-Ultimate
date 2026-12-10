package me.nolag.commands;

import me.nolag.NoLag;
import me.nolag.modules.item.ItemExpiryModule;

public final class CleanupCommand implements SubCommand {

    private final NoLag plugin;

    public CleanupCommand(NoLag plugin) {
        this.plugin = plugin;
    }

    @Override
    public String name() {
        return "cleanup";
    }

    @Override
    public String permission() {
        return "nolag.cleanup";
    }

    @Override
    public void execute(CommandContext ctx, String[] args) {
        ItemExpiryModule expiry = plugin.getItemExpiryModule();
        if (expiry == null) {
            ctx.prefixed("&cItem expiry module is unavailable.");
            return;
        }
        if (!expiry.isEnabled()) {
            ctx.prefixed("&cItem expiry module is disabled in configuration.");
            return;
        }
        int queued = expiry.requestCleanup();
        int lifetime = expiry.getConfiguredLifetimeSeconds();
        ctx.send(ctx.prefixedMessage("&eCleanup queued " + queued + " expired tracked items for entity-safe removal.")
                .append(ctx.message("&7 Status: &aActive &8| &7Item Countdown: &e" + lifetime + "s"
                        + " &8| &7Tracked: &b" + expiry.getTrackedItemCount() + " items")));
    }
}
