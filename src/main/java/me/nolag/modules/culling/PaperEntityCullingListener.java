package me.nolag.modules.culling;

import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

public final class PaperEntityCullingListener implements Listener {

    private final EntityCullingModule module;

    public PaperEntityCullingListener(EntityCullingModule module) {
        this.module = module;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityRemoved(EntityRemoveFromWorldEvent event) {
        module.handleEntityRemoved(event.getEntity());
    }
}
