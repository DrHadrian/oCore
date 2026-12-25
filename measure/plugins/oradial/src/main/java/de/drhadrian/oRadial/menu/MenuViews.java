package de.drhadrian.oRadial.menu;

import net.kyori.adventure.text.Component;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;

/** Creates the floating entities of a menu. */
public interface MenuViews {

    /**
     * Spawns the menu for {@code viewer} only, on the viewer's thread.
     *
     * @param labels one label per slot, already rendered for the viewer's language
     * @param icons  one item id per slot
     * @param scale  the menu's size factor (the ring's radius is already scaled); keeps it the same size on screen
     * @return the menu, or null when it can't be shown here (part of it lies in another region)
     */
    @Nullable MenuView show(Player viewer, World world, RadialLayout.Ring ring, List<Component> labels, List<String> icons,
                            MenuSettings settings, float scale);
}
