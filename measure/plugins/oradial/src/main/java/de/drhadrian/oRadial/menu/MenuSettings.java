package de.drhadrian.oRadial.menu;

import java.util.List;

/**
 * The {@code menu} block of config.yml.
 *
 * @param requireSneak   the menu opens on sneak + right-click only (otherwise every right-click on a player)
 * @param radius         the ring's radius in blocks
 * @param iconSize       an icon's size in blocks
 * @param hoverRadius    how close (blocks) the line of sight must pass an icon to select it
 * @param maxDistance    the viewer must be at most this far from the target to open and keep the menu
 * @param timeoutSeconds the menu closes by itself after this long
 * @param panels         a dark panel behind each icon (highlighted when selected)
 * @param labels         a label beside each icon, outside the ring (otherwise only the selected one is named, on the action bar)
 * @param hoverSound     a very quiet tick when the selection moves onto an entry
 * @param entries        the entries, in ring order (clockwise from the top)
 */
public record MenuSettings(boolean requireSneak, double radius, double iconSize, double hoverRadius, double maxDistance,
                           int timeoutSeconds, boolean panels, boolean labels, boolean hoverSound, List<MenuEntry> entries) {

    /** More entries don't fit around a player. */
    public static final int MAX_ENTRIES = 8;

    public MenuSettings {
        entries = List.copyOf(entries);
    }
}
