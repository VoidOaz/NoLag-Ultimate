package me.nolag.modules.anticheat;

import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;
import io.papermc.paper.event.entity.EntityMoveEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

public final class PaperReachCheckListener implements Listener {

    private final ReachCheck check;

    public PaperReachCheckListener(ReachCheck check) {
        this.check = check;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityRemoved(EntityRemoveFromWorldEvent event) {
        check.handleEntityRemoved(event.getEntity());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityMove(EntityMoveEvent event) {
        check.handleEntityMove(event.getEntity(), event.getFrom(), event.getTo(), event.hasChangedPosition());
    }
}
