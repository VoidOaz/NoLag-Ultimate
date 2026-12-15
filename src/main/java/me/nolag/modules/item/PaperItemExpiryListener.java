package me.nolag.modules.item;

import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

public final class PaperItemExpiryListener implements Listener {

    private final ItemExpiryModule module;

    public PaperItemExpiryListener(ItemExpiryModule module) {
        this.module = module;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityRemoved(EntityRemoveFromWorldEvent event) {
        module.handleEntityRemoved(event.getEntity());
    }
}
