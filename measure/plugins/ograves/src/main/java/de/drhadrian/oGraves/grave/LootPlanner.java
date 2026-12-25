package de.drhadrian.oGraves.grave;

import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Works out where a grave's items go in a player's inventory, without touching the player: the
 * caller applies the result in one step on the main thread (and only if something changed).
 *
 * <p>The owner gets every item back into the slot it came from when that slot is free, armor and
 * off hand included. Everything else (and everything for trusted players or staff) goes into the
 * 36 storage slots: first onto matching stacks, then into empty slots, hotbar first. Whatever
 * doesn't fit stays in the grave, with its original slot.
 */
public final class LootPlanner {

    /** Storage slots of a player inventory (hotbar 0-8, main 9-35). */
    public static final int STORAGE_SLOTS = 36;

    /**
     * @param inventory the new contents of player slots 0-40 (only slots that changed differ from the input)
     * @param taken     what was taken, for the loot log
     * @param remaining what stays in the grave
     */
    public record Result(@Nullable ItemStack[] inventory, List<ItemStack> taken, List<GraveItem> remaining) {

        public boolean tookAnything() {
            return !this.taken.isEmpty();
        }
    }

    private LootPlanner() {
    }

    /**
     * @param inventory    player slots 0-40 as {@code getItem(i)} returns them (null or empty for free slots); not changed
     * @param items        the grave's items, in order
     * @param restoreSlots true for the owner: put items back into their original slots when free
     */
    public static Result plan(final @Nullable ItemStack[] inventory, final List<GraveItem> items, final boolean restoreSlots) {
        final ItemStack[] inv = new ItemStack[GraveItem.RESTORABLE_SLOTS];
        for (int i = 0; i < inv.length && i < inventory.length; i++) {
            inv[i] = empty(inventory[i]) ? null : inventory[i].clone();
        }
        final List<ItemStack> taken = new ArrayList<>();
        final List<GraveItem> remaining = new ArrayList<>();
        final List<GraveItem> rest = new ArrayList<>();

        for (final GraveItem item : items) {
            final int slot = item.slot();
            if (restoreSlots && slot >= 0 && slot < inv.length && inv[slot] == null
                && item.item().getAmount() <= item.item().getMaxStackSize()) {
                inv[slot] = item.item().clone();
                taken.add(item.item().clone());
            } else {
                rest.add(item);
            }
        }
        for (final GraveItem item : rest) {
            final ItemStack stack = item.item();
            int left = stack.getAmount();
            final int max = Math.max(1, stack.getMaxStackSize());
            // onto matching stacks first
            for (int i = 0; i < STORAGE_SLOTS && left > 0; i++) {
                final ItemStack there = inv[i];
                if (there != null && there.isSimilar(stack) && there.getAmount() < max) {
                    final int add = Math.min(left, max - there.getAmount());
                    there.setAmount(there.getAmount() + add);
                    left -= add;
                }
            }
            // then into empty slots
            for (int i = 0; i < STORAGE_SLOTS && left > 0; i++) {
                if (inv[i] == null) {
                    final int add = Math.min(left, max);
                    inv[i] = stack.asQuantity(add);
                    left -= add;
                }
            }
            final int moved = stack.getAmount() - left;
            if (moved > 0) {
                taken.add(stack.asQuantity(moved));
            }
            if (left > 0) {
                remaining.add(new GraveItem(item.slot(), stack.asQuantity(left)));
            }
        }
        return new Result(inv, taken, remaining);
    }

    private static boolean empty(final @Nullable ItemStack stack) {
        return stack == null || stack.isEmpty();
    }
}
