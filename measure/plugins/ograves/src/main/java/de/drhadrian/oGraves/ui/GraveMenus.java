package de.drhadrian.oGraves.ui;

import de.drhadrian.oGraves.Threads;
import de.drhadrian.oGraves.grave.Grave;
import de.drhadrian.oGraves.grave.GraveItem;
import de.drhadrian.oGraves.grave.GraveService;
import de.drhadrian.oGraves.text.Msg;
import de.drhadrian.oGraves.text.Palette;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.translation.Argument;
import net.kyori.adventure.translation.GlobalTranslator;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The chest menu of a grave: its items on up to five rows (paged), the shared navigation row at the
 * bottom. Clicking an item takes it (handled by the menu listener and {@link GraveService#takeFromMenu});
 * every other click is cancelled. Menus are tracked per viewer so they can be refreshed when the
 * grave changes and closed when it goes away, when the viewer dies or changes world, and on reload.
 *
 * <p>Threads (Folia): an open inventory is only opened, filled and closed on its viewer's thread, and
 * a viewer's entry in the tracking map only changes there too (or when they leave), so the listener
 * keeps cancelling every click in the menu until it is really closed. Other threads (the grave's
 * thread after a loot, the global thread on reload) hand their work to the viewer's thread.
 */
public final class GraveMenus {

    /** Item slots per page (five rows). */
    public static final int PAGE_SIZE = 45;
    public static final int SIZE = 54;
    /** Navigation row positions (guideline §6): back 0, previous 2, close 4, next 6 within the bottom row. */
    public static final int PREVIOUS = PAGE_SIZE + 2;
    public static final int CLOSE = PAGE_SIZE + 4;
    public static final int NEXT = PAGE_SIZE + 6;

    /** Identifies our inventories (never matched by title). */
    public static final class Menu implements InventoryHolder {

        private final UUID graveId;
        private volatile int page; // the viewer's thread only; volatile for the readers
        private volatile @Nullable Inventory inventory;

        Menu(final UUID graveId, final int page) {
            this.graveId = graveId;
            this.page = page;
        }

        public UUID graveId() {
            return this.graveId;
        }

        public int page() {
            return this.page;
        }

        @Override
        public Inventory getInventory() {
            if (this.inventory == null) {
                throw new IllegalStateException("menu not built yet");
            }
            return this.inventory;
        }
    }

    private final GraveService service;
    private final Threads threads;
    /** Viewer id to the menu they have open; an entry only changes on that viewer's thread (or when they leave). */
    private final Map<UUID, Menu> open = new ConcurrentHashMap<>();

    public GraveMenus(final GraveService service) {
        this.service = service;
        this.threads = service.threads();
    }

    /** Opens the grave's menu for the viewer, on the viewer's thread (from the grave's items as they are then). */
    public void open(final Player viewer, final Grave grave, final int page) {
        this.threads.onPlayer(viewer, () -> {
            final Menu menu = new Menu(grave.id(), page);
            final Component title = GlobalTranslator.render(Msg.of("ograves.menu.title", Argument.string("owner", grave.ownerName()))
                .color(null), viewer.locale());
            final Inventory inventory = Bukkit.createInventory(menu, SIZE, title);
            menu.inventory = inventory;
            this.fill(menu, grave, viewer.locale());
            this.open.put(viewer.getUniqueId(), menu);
            viewer.openInventory(inventory);
            viewer.playSound(Sounds.OPEN);
        });
    }

    /** Previous or next page of the viewer's open menu (from a click, so on the viewer's thread). */
    public void turn(final Player viewer, final Menu menu, final int delta) {
        final Grave grave = this.service.registry().byId(menu.graveId());
        if (grave == null) {
            this.closeFor(viewer);
            return;
        }
        this.threads.onPlayer(viewer, () -> {
            menu.page = Math.max(0, menu.page + delta);
            this.fill(menu, grave, viewer.locale());
            viewer.playSound(Sounds.CLICK);
        });
    }

    /** Redraws every open menu of this grave (after items were taken), each on its viewer's thread. */
    public void refresh(final Grave grave) {
        for (final Map.Entry<UUID, Menu> entry : List.copyOf(this.open.entrySet())) {
            if (entry.getValue().graveId().equals(grave.id())) {
                final Player viewer = Bukkit.getPlayer(entry.getKey());
                final Menu menu = entry.getValue();
                if (viewer != null) {
                    this.threads.onPlayer(viewer, () -> {
                        if (this.open.get(viewer.getUniqueId()) == menu) {
                            this.fill(menu, grave, viewer.locale());
                        }
                    });
                }
            }
        }
    }

    private void fill(final Menu menu, final Grave grave, final Locale locale) {
        final Inventory inventory = menu.getInventory();
        final List<GraveItem> items = grave.items();
        final int pages = Math.max(1, (items.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        menu.page = Math.min(menu.page, pages - 1);
        final int first = menu.page * PAGE_SIZE;
        for (int slot = 0; slot < PAGE_SIZE; slot++) {
            final int index = first + slot;
            inventory.setItem(slot, index < items.size() ? items.get(index).item().clone() : null);
        }
        for (int slot = PAGE_SIZE; slot < SIZE; slot++) {
            inventory.setItem(slot, filler());
        }
        if (menu.page > 0) {
            inventory.setItem(PREVIOUS, button(Material.ARROW, Msg.of("ograves.common.previous-page"), locale));
        }
        inventory.setItem(CLOSE, button(Material.BARRIER, Msg.of("ograves.common.close-button"), locale));
        if (menu.page < pages - 1) {
            inventory.setItem(NEXT, button(Material.ARROW, Msg.of("ograves.common.next-page"), locale));
        }
    }

    /** The menu this viewer has open, or null. */
    public @Nullable Menu menuOf(final Player viewer) {
        return this.open.get(viewer.getUniqueId());
    }

    /**
     * The menu shown in this inventory, if it's one of ours for this viewer. Compared by identity
     * with the inventory our {@link Menu} holder created, which is cheaper than asking an inventory
     * for its holder (that copies the block state of every chest a player clicks in).
     */
    public @Nullable Menu showing(final Player viewer, final Inventory top) {
        final Menu menu = this.open.get(viewer.getUniqueId());
        return menu != null && menu.inventory == top ? menu : null;
    }

    /**
     * Closes the viewer's menu if one of ours is open, on the viewer's thread: until then the menu
     * stays tracked, so clicks in it keep being cancelled.
     */
    public void closeFor(final Player viewer) {
        this.threads.onPlayer(viewer, () -> {
            final Menu menu = this.open.remove(viewer.getUniqueId());
            if (menu != null && viewer.getOpenInventory().getTopInventory() == menu.inventory) {
                viewer.closeInventory();
            }
        });
    }

    /** Closes the menu of one viewer if it shows this grave (e.g. after untrusting them). */
    public void closeViewer(final Grave grave, final UUID viewerId) {
        final Menu menu = this.open.get(viewerId);
        final Player viewer = Bukkit.getPlayer(viewerId);
        if (menu != null && menu.graveId().equals(grave.id()) && viewer != null) {
            this.closeFor(viewer);
        }
    }

    /** Closes every menu of this grave. */
    public void closeAll(final Grave grave) {
        for (final Map.Entry<UUID, Menu> entry : List.copyOf(this.open.entrySet())) {
            if (entry.getValue().graveId().equals(grave.id())) {
                final Player viewer = Bukkit.getPlayer(entry.getKey());
                if (viewer != null) {
                    this.closeFor(viewer);
                } else {
                    this.open.remove(entry.getKey());
                }
            }
        }
    }

    /** On reload and storage migration: every menu, each on its viewer's thread. */
    public void closeEverything() {
        for (final UUID id : List.copyOf(this.open.keySet())) {
            final Player viewer = Bukkit.getPlayer(id);
            if (viewer != null) {
                this.closeFor(viewer);
            } else {
                this.open.remove(id);
            }
        }
    }

    /**
     * On disable: closes what this thread may close and forgets every menu (on Folia the regions have
     * stopped then, so nobody can click any more).
     */
    public void closeEverythingNow() {
        for (final UUID id : List.copyOf(this.open.keySet())) {
            final Player viewer = Bukkit.getPlayer(id);
            if (viewer != null && Bukkit.isOwnedByCurrentRegion(viewer)) {
                this.closeFor(viewer); // runs right here (always on Paper)
            }
        }
        this.open.clear();
    }

    /** The inventory was closed by the client. */
    public void closed(final UUID viewerId, final Menu menu) {
        this.open.remove(viewerId, menu);
    }

    /** The viewer left: forget them. */
    public void forget(final UUID viewerId) {
        this.open.remove(viewerId);
    }

    private static ItemStack filler() {
        final ItemStack pane = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
        final ItemMeta meta = pane.getItemMeta();
        meta.displayName(Component.empty());
        meta.setHideTooltip(true);
        pane.setItemMeta(meta);
        return pane;
    }

    /** A navigation button: name in primary, no italics, rendered for the viewer (item names aren't re-rendered per viewer). */
    private static ItemStack button(final Material material, final Component name, final Locale locale) {
        final ItemStack stack = new ItemStack(material);
        final ItemMeta meta = stack.getItemMeta();
        meta.displayName(GlobalTranslator.render(name.color(Palette.PRIMARY).decoration(TextDecoration.ITALIC, false), locale));
        stack.setItemMeta(meta);
        return stack;
    }

    /** True if the slot is in the items area of the menu. */
    public static boolean isItemSlot(final int slot) {
        return slot >= 0 && slot < PAGE_SIZE;
    }

    /** The grave item index behind an items-area slot. */
    public static int indexOf(final Menu menu, final int slot) {
        return menu.page() * PAGE_SIZE + slot;
    }
}
