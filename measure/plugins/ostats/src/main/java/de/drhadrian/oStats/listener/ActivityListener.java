package de.drhadrian.oStats.listener;

import de.drhadrian.oStats.stats.ActivityClock;
import io.papermc.paper.event.player.AsyncChatEvent;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInputEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;

/**
 * Notes when a player does something themselves, for the AFK detection. Only things that need the
 * player's own input count: looking around, pressing or releasing a movement key, chatting, commands,
 * clicking, breaking and placing blocks, hitting, scrolling the hotbar. Being moved (water streams,
 * minecarts, pistons) and stepping on pressure plates don't.
 *
 * <p>Cancelled events count too (a player clicking in a protected area is still at the keyboard), so
 * these handlers listen at MONITOR with {@code ignoreCancelled = false} and never change anything.
 * Every handler only stores a timestamp.
 */
public final class ActivityListener implements Listener {

    private final ActivityClock activity;

    public ActivityListener(final ActivityClock activity) {
        this.activity = activity;
    }

    private void active(final Player player) {
        this.activity.active(player.getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInput(final PlayerInputEvent event) {
        this.active(event.getPlayer());
    }

    /** Hot event: only compares the view direction (position changes alone don't count, the player may be pushed). */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onLook(final PlayerMoveEvent event) {
        final Location from = event.getFrom();
        final Location to = event.getTo();
        if (from.getYaw() != to.getYaw() || from.getPitch() != to.getPitch()) {
            this.active(event.getPlayer());
        }
    }

    /** Runs off the game threads; {@link ActivityClock} is thread-safe. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onChat(final AsyncChatEvent event) {
        this.active(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onCommand(final PlayerCommandPreprocessEvent event) {
        this.active(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInteract(final PlayerInteractEvent event) {
        if (event.getAction() != Action.PHYSICAL) {
            this.active(event.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInteractEntity(final PlayerInteractEntityEvent event) {
        this.active(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBreak(final BlockBreakEvent event) {
        this.active(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlace(final BlockPlaceEvent event) {
        this.active(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onHit(final EntityDamageByEntityEvent event) {
        if (event.getDamager() instanceof final Player player) {
            this.active(player);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onHotbar(final PlayerItemHeldEvent event) {
        this.active(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onSwapHands(final PlayerSwapHandItemsEvent event) {
        this.active(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDrop(final PlayerDropItemEvent event) {
        this.active(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryClick(final InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof final Player player) {
            this.active(player);
        }
    }
}
