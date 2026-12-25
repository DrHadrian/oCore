package de.drhadrian.oStats.listener;

import de.drhadrian.oStats.text.Msg;
import de.drhadrian.oStats.text.Texts;
import de.drhadrian.oStats.ui.ProfileMenus;
import de.drhadrian.oStats.ui.Sounds;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.slf4j.Logger;

import java.util.concurrent.Executor;

/**
 * The profile GUI's clicks. Every click and drag while one of our inventories is open is cancelled,
 * also in the player's own inventory (shift-click, number keys, double-click collect, drop keys), so
 * nothing can be taken out or put in. Ours are recognised by their holder, so a page that is being
 * replaced is protected too. A click on a button runs on the next tick of the global thread (which
 * owns the menus; opening or closing inventories during the click event isn't safe either).
 */
public final class MenuListener implements Listener {

    private final ProfileMenus menus;
    private final Executor nextTick;
    private final Logger logger;

    public MenuListener(final ProfileMenus menus, final Executor nextTick, final Logger logger) {
        this.menus = menus;
        this.nextTick = nextTick;
        this.logger = logger;
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onClick(final InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof final Player player)) {
            return;
        }
        final Inventory top = event.getView().getTopInventory();
        if (!(top.getHolder() instanceof ProfileMenus.Menu)) {
            return;
        }
        event.setCancelled(true);
        final ProfileMenus.Menu menu = this.menus.showing(player, top);
        if (menu == null || event.getClickedInventory() != top) {
            return; // a page being replaced, or a click in the player's own inventory: nothing happens
        }
        final int slot = event.getSlot();
        final boolean shift = event.isShiftClick();
        this.nextTick.execute(() -> {
            if (this.menus.showing(player, top) != menu) {
                return; // closed or changed in the meantime
            }
            try {
                this.menus.click(player, menu, slot, shift);
            } catch (final RuntimeException e) {
                this.logger.error("Error in the profile menu for " + player.getName() + " (" + player.getUniqueId() + ")", e);
                Texts.send(player, Msg.of("ostats.common.internal-error"), Sounds.ERROR);
                this.menus.closeFor(player);
            }
        });
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onDrag(final InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof ProfileMenus.Menu) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onClose(final InventoryCloseEvent event) {
        if (event.getPlayer() instanceof final Player player) {
            final ProfileMenus.Menu menu = this.menus.showing(player, event.getInventory());
            if (menu != null) {
                this.menus.closed(player.getUniqueId(), menu);
            }
        }
    }
}
