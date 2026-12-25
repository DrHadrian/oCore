package de.drhadrian.oRadial.menu;

import net.kyori.adventure.text.Component;

import java.util.List;
import java.util.UUID;

/**
 * One open menu. Created, changed and closed only on the viewer's thread; {@link #closed} is
 * volatile because the tick loop and other threads check it.
 */
final class MenuSession {

    final UUID viewer;
    final UUID target;
    final String targetName;
    final UUID world;
    /** Where the target stood when the menu opened. */
    final Vec3 anchor;
    final RadialLayout.Ring ring;
    /** What selects each entry when looked at: its icon and label. */
    final List<RadialLayout.Target> targets;
    /** How close the line of sight must pass a target (scaled with the menu). */
    final double hoverRadius;
    final List<MenuEntry> entries;
    final List<Component> labels;
    final MenuView view;
    /** Ticks since the menu opened. */
    int age;
    /** The entry looked at, -1 for none. */
    int hovered = -1;
    /** When the action bar was last sent (age). */
    int actionBarAt = -1000;
    volatile boolean closed;

    MenuSession(final UUID viewer, final UUID target, final String targetName, final UUID world, final Vec3 anchor,
                final RadialLayout.Ring ring, final List<RadialLayout.Target> targets, final double hoverRadius, final List<MenuEntry> entries,
                final List<Component> labels, final MenuView view) {
        this.viewer = viewer;
        this.target = target;
        this.targetName = targetName;
        this.world = world;
        this.anchor = anchor;
        this.ring = ring;
        this.targets = List.copyOf(targets);
        this.hoverRadius = hoverRadius;
        this.entries = List.copyOf(entries);
        this.labels = List.copyOf(labels);
        this.view = view;
    }
}
