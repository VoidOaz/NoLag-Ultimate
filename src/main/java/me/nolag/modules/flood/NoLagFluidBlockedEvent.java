package me.nolag.modules.flood;

import org.bukkit.block.Block;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

public final class NoLagFluidBlockedEvent extends Event implements Cancellable {

    private static final HandlerList HANDLERS = new HandlerList();

    private final Block block;
    private final Block toBlock;
    private final String reason;
    private boolean cancelled;

    public NoLagFluidBlockedEvent(Block block, Block toBlock, String reason) {
        super(false);
        this.block = block;
        this.toBlock = toBlock;
        this.reason = reason;
    }

    public Block getBlock() {
        return block;
    }

    public Block getToBlock() {
        return toBlock;
    }

    public String getReason() {
        return reason;
    }

    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    @Override
    public void setCancelled(boolean cancel) {
        this.cancelled = cancel;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
