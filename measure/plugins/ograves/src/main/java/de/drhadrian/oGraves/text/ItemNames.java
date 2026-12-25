package de.drhadrian.oGraves.text;

import net.kyori.adventure.text.Component;
import org.bukkit.inventory.ItemStack;

/**
 * How item names are turned into components for messages, dialogs and displays.
 * <p>
 * The server uses {@link #EFFECTIVE} (the name exactly as the inventory shows it). The indirection exists so
 * tests can run on MockBukkit, which doesn't implement {@link ItemStack#effectiveName()}.
 */
@FunctionalInterface
public interface ItemNames {

    ItemNames EFFECTIVE = ItemStack::effectiveName;

    Component of(ItemStack stack);
}
