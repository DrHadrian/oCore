package de.drhadrian.oModControl.listener;

import de.drhadrian.oModControl.check.Queue;
import de.drhadrian.oModControl.command.ModsCommand;
import de.drhadrian.oModControl.command.Permissions;
import de.drhadrian.oModControl.text.Msg;
import de.drhadrian.oModControl.text.Palette;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.slf4j.Logger;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/** Tells staff who decide on mods, when they join, how much is waiting in the queue. Info only: no sound. */
public final class StaffNotice implements Listener {

    private final Supplier<CompletableFuture<List<Queue.Item>>> queue;
    private final Logger logger;

    public StaffNotice(final Supplier<CompletableFuture<List<Queue.Item>>> queue, final Logger logger) {
        this.queue = queue;
        this.logger = logger;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(final PlayerJoinEvent event) {
        final Player player = event.getPlayer();
        if (!Permissions.has(player, Permissions.RULES)) {
            return;
        }
        this.queue.get().whenComplete((items, error) -> {
            if (error != null) {
                this.logger.warn("Could not count the approval queue for " + player.getName() + ": " + error.getMessage());
                return;
            }
            if (items.isEmpty() || !player.isOnline()) {
                return;
            }
            final String command = "/" + ModsCommand.ROOT + " queue";
            final Component click = Component.text(command, Palette.PRIMARY).clickEvent(ClickEvent.runCommand(command))
                .hoverEvent(HoverEvent.showText(Msg.of("omodcontrol.common.click-to-run")));
            // Chat messages are safe from any thread.
            player.sendMessage(items.size() == 1 ? Msg.of("omodcontrol.queue.notice-one", Argument.component("command", click))
                : Msg.of("omodcontrol.queue.notice", Argument.string("count", String.valueOf(items.size())), Argument.component("command", click)));
        });
    }
}
