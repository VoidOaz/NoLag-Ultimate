package me.nolag.modules.anticheat;

import io.papermc.paper.event.player.PlayerInventorySlotChangeEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

public final class PaperAutoTotemListener implements Listener {

    private final AutoTotemCheck check;

    public PaperAutoTotemListener(AutoTotemCheck check) {
        this.check = check;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventorySlotChange(PlayerInventorySlotChangeEvent event) {
        check.handleInventorySlotChange(event.getPlayer(), event.getSlot(),
                event.getOldItemStack(), event.getNewItemStack());
    }
}
