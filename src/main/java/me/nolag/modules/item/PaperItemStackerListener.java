package me.nolag.modules.item;

import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

public final class PaperItemStackerListener implements Listener {

    private final ItemStackerModule module;

    public PaperItemStackerListener(ItemStackerModule module) {
        this.module = module;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityRemoved(EntityRemoveFromWorldEvent event) {
        module.handleEntityRemoved(event.getEntity());
    }
}
