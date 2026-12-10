package me.nolag.modules.netty;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import org.bukkit.entity.Player;

import java.util.List;

interface NettyServerAdapter {
    Channel getPlayerChannel(Player player);

    List<ChannelFuture> findListenerChannels();

    boolean isAvailable();

    default String adapterName() {
        return getClass().getSimpleName();
    }
}
