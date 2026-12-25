package de.drhadrian.oGraves.listener;

import de.drhadrian.oGraves.Threads;
import de.drhadrian.oGraves.grave.Grave;
import de.drhadrian.oGraves.grave.GraveService;
import de.drhadrian.oGraves.text.Msg;
import de.drhadrian.oGraves.text.Texts;
import de.drhadrian.oGraves.ui.GraveDialogs;
import de.drhadrian.oGraves.ui.GraveMenus;
import de.drhadrian.oGraves.ui.Sounds;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;

/**
 * Players and graves: a grave on death, right-click to get the items back, sneak + right-click for
 * the item menu, the menu itself, and closing menus and dialogs when they must not stay open.
 */
public final class GraveListener implements Listener {

    private final GraveService service;
    private final GraveMenus menus;
    private final GraveDialogs dialogs;

    public GraveListener(final GraveService service, final GraveDialogs dialogs) {
        this.service = service;
        this.menus = service.menus();
        this.dialogs = dialogs;
    }

    // ------------------------------------------------------------------ dying

    /**
     * HIGHEST, so other plugins (keep-inventory rules, soulbound items, ...) changed the drops
     * already; what is still in the drops goes into the grave.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDeath(final PlayerDeathEvent event) {
        try {
            this.service.handleDeath(event);
        } catch (final RuntimeException e) {
            // The drops are only cleared after the grave exists, so the items drop normally then.
            final Player player = event.getPlayer();
            this.service.logger().error("Could not create a grave for " + player.getName() + " (" + player.getUniqueId() + ") at "
                + player.getLocation() + "; their items drop as usual", e);
            this.service.notCreated(player, event.getDrops(), "error");
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeathCleanup(final PlayerDeathEvent event) {
        this.dialogs.open().closeFor(event.getPlayer());
        this.menus.closeFor(event.getPlayer());
    }

    // ------------------------------------------------------------------ the tombstone

    /**
     * Right-click: loot (or "this is X's grave"); sneak + right-click: the item menu. Not
     * ignoreCancelled: graves are ours, so they work even where a protection plugin cancels
     * interactions (spawn regions and the like).
     */
    @EventHandler(priority = EventPriority.HIGH)
    public void onInteract(final PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK || event.getClickedBlock() == null) {
            return;
        }
        final Grave grave = this.service.registry().at(event.getClickedBlock());
        if (grave == null) {
            return;
        }
        event.setCancelled(true); // no placing blocks against it, no bucket use, no second hand
        if (event.getHand() != EquipmentSlot.HAND) {
            return;
        }
        final Player player = event.getPlayer();
        try {
            if (player.isSneaking()) {
                this.service.openMenu(player, grave);
            } else {
                this.service.quickLoot(player, grave);
            }
        } catch (final RuntimeException e) {
            this.service.logger().error("Error while " + player.getName() + " (" + player.getUniqueId() + ") used grave " + grave.id(), e);
            Texts.send(player, Msg.of("ograves.common.internal-error"), Sounds.ERROR);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBreak(final BlockBreakEvent event) {
        final Grave grave = this.service.registry().at(event.getBlock());
        if (grave == null) {
            return;
        }
        event.setCancelled(true);
        final Player player = event.getPlayer();
        if (grave.mayLoot(player.getUniqueId())) {
            Texts.send(player, Msg.of("ograves.grave.break-own"), Sounds.ERROR);
        } else {
            Texts.send(player, Msg.of("ograves.grave.not-yours", Argument.string("owner", grave.ownerName())), Sounds.ERROR);
        }
    }

    // ------------------------------------------------------------------ the item menu

    /** Every click in our menu is cancelled; only a click on an item takes it, and the navigation buttons work. */
    @EventHandler(priority = EventPriority.HIGH)
    public void onMenuClick(final InventoryClickEvent event) {
        final Inventory top = event.getView().getTopInventory();
        if (!(event.getWhoClicked() instanceof final Player player)) {
            return;
        }
        final GraveMenus.Menu menu = this.menus.showing(player, top);
        if (menu == null) {
            return;
        }
        event.setCancelled(true);
        if (event.getClickedInventory() != top) {
            return; // clicks in the player's own inventory (shift-click, collect, ...) do nothing
        }
        final int slot = event.getSlot();
        try {
            if (GraveMenus.isItemSlot(slot)) {
                if (event.getCurrentItem() != null && !event.getCurrentItem().isEmpty()) {
                    this.service.takeFromMenu(player, menu.graveId(), GraveMenus.indexOf(menu, slot), event.getCurrentItem());
                }
            } else if (slot == GraveMenus.CLOSE) {
                Threads.forPlayer(player, () -> player.playSound(Sounds.CLICK));
                this.menus.closeFor(player);
            } else if (slot == GraveMenus.PREVIOUS && menu.page() > 0) {
                this.menus.turn(player, menu, -1);
            } else if (slot == GraveMenus.NEXT && event.getCurrentItem() != null && !event.getCurrentItem().isEmpty()
                && event.getCurrentItem().getType() == org.bukkit.Material.ARROW) {
                this.menus.turn(player, menu, 1);
            }
        } catch (final RuntimeException e) {
            this.service.logger().error("Error in the grave menu for " + player.getName() + " (" + player.getUniqueId() + ")", e);
            Texts.send(player, Msg.of("ograves.common.internal-error"), Sounds.ERROR);
            this.menus.closeFor(player);
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onMenuDrag(final InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof final Player player && this.menus.showing(player, event.getView().getTopInventory()) != null) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onMenuClose(final InventoryCloseEvent event) {
        if (event.getPlayer() instanceof final Player player) {
            final GraveMenus.Menu menu = this.menus.showing(player, event.getInventory());
            if (menu != null) {
                this.menus.closed(player.getUniqueId(), menu);
            }
        }
    }

    // ------------------------------------------------------------------ joining, leaving, travelling

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(final PlayerJoinEvent event) {
        this.service.onJoin(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(final PlayerQuitEvent event) {
        this.dialogs.open().forget(event.getPlayer().getUniqueId());
        this.menus.forget(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(final PlayerChangedWorldEvent event) {
        this.dialogs.open().closeFor(event.getPlayer());
        this.menus.closeFor(event.getPlayer());
    }
}
