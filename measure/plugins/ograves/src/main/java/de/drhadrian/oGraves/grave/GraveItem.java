package de.drhadrian.oGraves.grave;

import org.bukkit.inventory.ItemStack;

/**
 * One stack in a grave.
 *
 * @param slot the player inventory slot it came from (0-35 storage, 36-39 armor, 40 off hand), or
 *             {@link #NO_SLOT} for items another plugin added to the drops
 * @param item the stack; never empty
 */
public record GraveItem(int slot, ItemStack item) {

    public static final int NO_SLOT = -1;
    /** Player inventory slots a grave restores: storage, armor and off hand. */
    public static final int RESTORABLE_SLOTS = 41;

    public GraveItem {
        if (slot < NO_SLOT || slot >= RESTORABLE_SLOTS) {
            slot = NO_SLOT;
        }
    }
}
