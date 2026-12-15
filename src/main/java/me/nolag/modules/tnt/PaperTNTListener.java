package me.nolag.modules.tnt;

import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

public final class PaperTNTListener implements Listener {

    private final TNTProtectionModule module;

    public PaperTNTListener(TNTProtectionModule module) {
        this.module = module;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityRemoved(EntityRemoveFromWorldEvent event) {
        module.handleEntityRemoved(event.getEntity());
    }
}
