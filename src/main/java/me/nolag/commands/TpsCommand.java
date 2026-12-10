package me.nolag.commands;

import me.nolag.NoLag;

public final class TpsCommand implements SubCommand {

    private final NoLag plugin;

    public TpsCommand(NoLag plugin) {
        this.plugin = plugin;
    }

    @Override
    public String name() {
        return "tps";
    }

    @Override
    public String permission() {
        return "nolag.tps";
    }

    @Override
    public void execute(CommandContext ctx, String[] args) {
        double tps = Chat.tpsOf(plugin);
        double mspt = Chat.msptOf(plugin);
        ctx.prefixed("Live TPS: " + Chat.tpsColor(tps) + Chat.formatTps(tps)
                + " &7| MSPT: " + Chat.msptColor(mspt) + Chat.formatMspt(mspt));
    }
}
