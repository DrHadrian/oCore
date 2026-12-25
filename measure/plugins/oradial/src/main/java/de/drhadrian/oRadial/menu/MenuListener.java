package de.drhadrian.oRadial.menu;

import io.papermc.paper.event.player.PlayerArmSwingEvent;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractAtEntityEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.slf4j.Logger;

/**
 * Opens the menu on sneak + right-click on a player, turns clicks into choices while it is open,
 * and closes it when the viewer leaves, dies, changes world or is teleported. Every handler runs on
 * the viewer's thread (Folia: their region), except the damage handler, which only reads whether
 * the attacker has a menu open.
 */
public final class MenuListener implements Listener {

    private final MenuService menus;
    private final Logger logger;

    public MenuListener(final MenuService menus, final Logger logger) {
        this.menus = menus;
        this.logger = logger;
    }

    /**
     * Right-click on an entity. Paper (26.3) only calls the "interact at" variant now; it shares this
     * event's handler list. A plain event (older servers send both for one click) is only cancelled
     * while a menu is open, so one click never counts twice.
     */
    @EventHandler(priority = EventPriority.LOW)
    public void onInteractEntity(final PlayerInteractEntityEvent event) {
        final Player viewer = event.getPlayer();
        final boolean at = event instanceof PlayerInteractAtEntityEvent;
        if (this.menus.isOpen(viewer.getUniqueId())) {
            event.setCancelled(true);
            if (at && event.getHand() == EquipmentSlot.HAND) {
                this.guarded(viewer, () -> this.menus.click(viewer));
            }
            return;
        }
        if (!at || event.isCancelled() || event.getHand() != EquipmentSlot.HAND || !(event.getRightClicked() instanceof final Player target)) {
            return;
        }
        if (this.menus.settings().requireSneak() && !viewer.isSneaking()) {
            return;
        }
        this.guarded(viewer, () -> {
            if (this.menus.open(viewer, target)) {
                event.setCancelled(true);
            }
        });
    }

    /** Left-click (in the air, on a block or on an entity): the client always sends the arm swing. */
    @EventHandler(priority = EventPriority.LOW)
    public void onSwing(final PlayerArmSwingEvent event) {
        if (event.getHand() == EquipmentSlot.HAND && this.menus.isOpen(event.getPlayer().getUniqueId())) {
            this.guarded(event.getPlayer(), () -> this.menus.click(event.getPlayer()));
        }
    }

    /** While a menu is open, clicks don't break, place or use anything; a right-click with an item chooses. */
    @EventHandler(priority = EventPriority.LOW)
    public void onInteract(final PlayerInteractEvent event) {
        final Player viewer = event.getPlayer();
        if (!this.menus.isOpen(viewer.getUniqueId())) {
            return;
        }
        event.setUseInteractedBlock(Event.Result.DENY);
        event.setUseItemInHand(Event.Result.DENY);
        if (event.getAction().isRightClick() && event.getHand() == EquipmentSlot.HAND) {
            this.guarded(viewer, () -> this.menus.click(viewer));
        }
    }

    /** The drop key closes the menu (dropping swings the arm too, which must not choose an entry). */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onDrop(final PlayerDropItemEvent event) {
        if (this.menus.isOpen(event.getPlayer().getUniqueId())) {
            event.setCancelled(true);
            this.menus.close(event.getPlayer().getUniqueId(), MenuService.Reason.CLICKED_NOTHING);
        }
    }

    /** A left-click aimed at the menu often lands on the player behind it: never hurt them. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onDamage(final EntityDamageByEntityEvent event) {
        if (event.getDamager() instanceof final Player attacker && this.menus.isOpen(attacker.getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(final PlayerQuitEvent event) {
        this.menus.close(event.getPlayer().getUniqueId(), MenuService.Reason.VIEWER_GONE);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(final PlayerDeathEvent event) {
        this.menus.close(event.getPlayer().getUniqueId(), MenuService.Reason.VIEWER_GONE);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(final PlayerChangedWorldEvent event) {
        this.menus.close(event.getPlayer().getUniqueId(), MenuService.Reason.VIEWER_GONE);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(final PlayerTeleportEvent event) {
        this.menus.close(event.getPlayer().getUniqueId(), MenuService.Reason.VIEWER_GONE);
    }

    private void guarded(final Player viewer, final Runnable action) {
        try {
            action.run();
        } catch (final RuntimeException e) {
            this.logger.error("Error in the radial menu of " + viewer.getName() + " (" + viewer.getUniqueId() + ")", e);
            this.menus.close(viewer.getUniqueId(), MenuService.Reason.PLUGIN);
        }
    }
}
