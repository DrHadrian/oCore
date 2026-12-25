package de.drhadrian.oShops.shop;

import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

/**
 * Works on copies of inventory contents so a whole trade can be simulated
 * first and applied in one go only if every step succeeds.
 */
public final class InventoryMath {

    private InventoryMath() {
    }

    public static @Nullable ItemStack[] copy(final @Nullable ItemStack[] contents) {
        final ItemStack[] copy = new ItemStack[contents.length];
        for (int i = 0; i < contents.length; i++) {
            final ItemStack stack = contents[i];
            copy[i] = isEmpty(stack) ? null : stack.clone();
        }
        return copy;
    }

    public static boolean isEmpty(final @Nullable ItemStack stack) {
        return stack == null || stack.isEmpty();
    }

    public static boolean isEmpty(final @Nullable ItemStack[] contents) {
        for (final ItemStack stack : contents) {
            if (!isEmpty(stack)) {
                return false;
            }
        }
        return true;
    }

    public static int count(final @Nullable ItemStack[] contents, final ItemStack template) {
        int total = 0;
        for (final ItemStack stack : contents) {
            if (!isEmpty(stack) && stack.isSimilar(template)) {
                total += stack.getAmount();
            }
        }
        return total;
    }

    /** Removes {@code amount} matching items. Returns false (and leaves a partially edited array) if there are not enough. */
    public static boolean remove(final @Nullable ItemStack[] contents, final ItemStack template, int amount) {
        for (int i = contents.length - 1; i >= 0 && amount > 0; i--) {
            final ItemStack stack = contents[i];
            if (isEmpty(stack) || !stack.isSimilar(template)) {
                continue;
            }
            final int take = Math.min(amount, stack.getAmount());
            amount -= take;
            if (take == stack.getAmount()) {
                contents[i] = null;
            } else {
                stack.setAmount(stack.getAmount() - take);
            }
        }
        return amount == 0;
    }

    /** Adds {@code amount} items. Returns how many did not fit. */
    public static int add(final @Nullable ItemStack[] contents, final ItemStack template, int amount, final int inventoryMaxStack) {
        final int maxStack = Math.max(1, Math.min(template.getMaxStackSize(), inventoryMaxStack));
        // top up existing stacks first
        for (int i = 0; i < contents.length && amount > 0; i++) {
            final ItemStack stack = contents[i];
            if (isEmpty(stack) || !stack.isSimilar(template) || stack.getAmount() >= maxStack) {
                continue;
            }
            final int put = Math.min(amount, maxStack - stack.getAmount());
            stack.setAmount(stack.getAmount() + put);
            amount -= put;
        }
        // then empty slots
        for (int i = 0; i < contents.length && amount > 0; i++) {
            if (!isEmpty(contents[i])) {
                continue;
            }
            final int put = Math.min(amount, maxStack);
            contents[i] = template.asQuantity(put);
            amount -= put;
        }
        return amount;
    }
}
