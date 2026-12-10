package me.nolag.commands;

import me.nolag.NoLag;
import me.nolag.modules.item.ItemExpiryModule;
import net.kyori.adventure.text.Component;

import java.util.Locale;

public final class ItemsCommand implements SubCommand {

    private final NoLag plugin;

    public ItemsCommand(NoLag plugin) {
        this.plugin = plugin;
    }

    @Override
    public String name() {
        return "items";
    }

    @Override
    public java.util.List<String> aliases() {
        return java.util.List.of("item", "itemlifetime", "item-expiry");
    }

    @Override
    public String permission() {
        return "nolag.items";
    }

    @Override
    public void execute(CommandContext ctx, String[] args) {
        ItemExpiryModule module = plugin.getItemExpiryModule();
        Component message = Chat.separator()
                .append(Component.newline())
                .append(ctx.message("&6&lItem Lifetime Monitor"))
                .append(Component.newline());
        if (module == null) {
            message = message.append(ctx.message("&7Status: &cUnavailable"));
        } else {
            boolean enabled = module.isEnabled();
            int lifetime = module.getConfiguredLifetimeSeconds();
            int vanillaSeconds = ItemExpiryModule.getVanillaLifetimeSeconds();
            message = message.append(ctx.message("&7Status: " + (enabled ? "&aEnabled" : "&cDisabled")))
                    .append(Component.newline())
                    .append(ctx.message("&7Lifetime: &f"
                            + String.format(Locale.ROOT, "%.1f", lifetime / 60.0D)
                            + " min &8| &7Tracked: &e" + module.getTrackedItemCount() + " dropped items"))
                    .append(Component.newline())
                    .append(ctx.message("&7Vanilla despawn timer: &f" + vanillaSeconds + "s"));
            if (enabled) {
                message = message.append(ctx.message(lifetime < vanillaSeconds
                        ? " &c(configured lifetime is shorter than vanilla, items disappear early)"
                        : " &a(not shorter than vanilla)"));
            }
        }
        ctx.send(message.append(Component.newline()).append(Chat.separator()));
    }
}
