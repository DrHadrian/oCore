package de.drhadrian.oNetworkBridge.proxy;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerRegisterChannelEvent;
import org.bukkit.plugin.messaging.PluginMessageListener;
import org.jspecify.annotations.NonNull;

/** Hands plugin messages on {@code onetwork:bridge}, and the proxy registering the channel for a player, to the {@link ProxyLink}. */
public final class ProxyListener implements Listener, PluginMessageListener {

    private final ProxyLink link;

    public ProxyListener(final ProxyLink link) {
        this.link = link;
    }

    @Override
    public void onPluginMessageReceived(final @NonNull String channel, final @NonNull Player player, final byte @NonNull [] message) {
        if (Codec.CHANNEL.equals(channel)) {
            this.link.received(message);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRegister(final PlayerRegisterChannelEvent event) {
        if (Codec.CHANNEL.equals(event.getChannel())) {
            this.link.channelRegistered(event.getPlayer());
        }
    }
}
