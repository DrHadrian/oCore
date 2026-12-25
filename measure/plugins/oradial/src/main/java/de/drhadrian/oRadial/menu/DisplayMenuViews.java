package de.drhadrian.oRadial.menu;

import de.drhadrian.oRadial.Threads;
import de.drhadrian.oRadial.text.Palette;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.ItemType;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Transformation;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Shows a menu with display entities that only the viewer can see. Per entry:
 * <ul>
 *   <li>a dark square panel ({@link TextDisplay} background of one space),</li>
 *   <li>a blue frame behind the panel, only visible while the entry is selected,</li>
 *   <li>the item icon ({@link ItemDisplay}, flat GUI look),</li>
 *   <li>the label, a chip beside the icon on the outside of the ring.</li>
 * </ul>
 * Everything always faces the viewer, is lit as by day, is never saved with the chunk and carries
 * the {@code oradial:menu} key. Positions inside an entry are display translations, which the
 * client interpolates: entries fly out from the centre one after another, selection grows smoothly
 * and closing pulls everything back in.
 */
public final class DisplayMenuViews implements MenuViews {

    /** Ticks the opening flight takes; entries start one tick after another. */
    private static final int OPEN_TICKS = 5;
    /** Ticks a selection change takes. */
    private static final int HOVER_TICKS = 3;
    /** Ticks the closing animation takes before the entities are removed. */
    private static final int CLOSE_TICKS = 4;
    /** Nearly nothing: a display can't be scaled to 0 cleanly. */
    private static final float TINY = 0.001f;
    /** A selected icon grows by this much, its panel a little. */
    private static final float ICON_GROWTH = 1.22f;
    private static final float PANEL_GROWTH = 1.06f;
    /** A chosen icon pulses to this size before the menu closes. */
    private static final float CHOSEN_PULSE = 1.45f;
    /** Width of the selection frame around the panel (blocks, times the menu's scale). */
    private static final float FRAME = 0.028f;
    /**
     * A text display's background for one space at scale 1 (blocks), measured in game: 3 px glyph
     * + 1 px spacing + 1 px padding = 5 px wide, 10 px high.
     */
    private static final float SPACE_WIDTH = 5 / 40f;
    private static final float SPACE_HEIGHT = 10 / 40f;
    /**
     * The background of a text display is not drawn centred on it: the client draws it from the
     * text's left edge to one pixel past its right edge, so for one space (4 px) it spans -2..+3 px,
     * half a pixel right of centre, which is a tenth of its 5 px width. Panels move back by that much.
     */
    private static final float PANEL_SHIFT = 0.1f;
    /** How far behind its icon (seen from the viewer) the panel and the frame float. */
    private static final double PANEL_DEPTH = 0.03;
    private static final double FRAME_DEPTH = 0.05;

    /** Panels and labels: a near-black glass. A selected panel lightens, a selected label turns blue. */
    private static final Color GLASS = Color.fromARGB(0xC8, 0x12, 0x14, 0x19);
    private static final Color GLASS_SELECTED = Color.fromARGB(0xE0, 0x22, 0x27, 0x30);
    private static final Color ACCENT = Color.fromARGB(0xF0, Palette.PRIMARY.red(), Palette.PRIMARY.green(), Palette.PRIMARY.blue());
    /** Label text: the palette's base text, white on the accent of a selected entry. */
    private static final TextColor SELECTED_TEXT = NamedTextColor.WHITE;

    private final Plugin plugin;
    private final Threads threads;
    private final NamespacedKey key;

    public DisplayMenuViews(final Plugin plugin, final Threads threads) {
        this.plugin = plugin;
        this.threads = threads;
        this.key = new NamespacedKey(plugin, "menu");
    }

    /** The key every menu entity carries. */
    public NamespacedKey key() {
        return this.key;
    }

    @Override
    public @Nullable MenuView show(final Player viewer, final World world, final RadialLayout.Ring ring, final List<Component> labels,
                                   final List<String> icons, final MenuSettings settings, final float scale) {
        // Folia: the whole ring must be in the viewer's region (it spans at most a few blocks).
        if (!Bukkit.isOwnedByCurrentRegion(at(world, ring.center()), 1)) {
            return null;
        }
        final float iconSize = (float) settings.iconSize() * scale;
        final List<Slot> slots = new ArrayList<>();
        final List<Entity> all = new ArrayList<>();
        for (int i = 0; i < ring.slots().size(); i++) {
            final double angle = ring.angles().get(i);
            // From the slot back to the centre, in the display's own frame (x: the viewer's right, y: up).
            final Vector3f home = new Vector3f((float) (-Math.cos(angle) * ring.radius()), (float) (-Math.sin(angle) * ring.radius()), 0);
            final float panelSide = LabelMetrics.panelHalf(iconSize) * 2;

            TextDisplay frame = null;
            TextDisplay panel = null;
            if (settings.panels()) {
                frame = this.spawn(viewer, at(world, ring.behind(i, FRAME_DEPTH)), TextDisplay.class, text -> {
                    text.text(Component.text(" "));
                    text.setBackgroundColor(ACCENT);
                    text.setTransformation(square(TINY, home));
                });
                panel = this.spawn(viewer, at(world, ring.behind(i, PANEL_DEPTH)), TextDisplay.class, text -> {
                    text.text(Component.text(" "));
                    text.setBackgroundColor(GLASS);
                    text.setTransformation(square(TINY, home));
                });
                all.add(frame);
                all.add(panel);
            }
            final ItemStack item = item(icons.get(i));
            final ItemDisplay icon = this.spawn(viewer, at(world, ring.slots().get(i)), ItemDisplay.class, display -> {
                display.setItemStack(item);
                display.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.GUI);
                display.setTransformation(uniform(TINY, home));
            });
            all.add(icon);
            TextDisplay label = null;
            Vector3f labelOffset = new Vector3f();
            if (settings.labels()) {
                final Component text = LabelMetrics.padded(labels.get(i));
                labelOffset = LabelMetrics.offset(ring.labelSide(i), labels.get(i), iconSize, scale);
                final Vector3f from = new Vector3f(home);
                label = this.spawn(viewer, at(world, ring.slots().get(i)), TextDisplay.class, display -> {
                    display.text(text.color(Palette.TEXT));
                    display.setBackgroundColor(GLASS);
                    display.setShadowed(false);
                    display.setLineWidth(400);
                    display.setTransformation(uniform(TINY, from));
                });
                all.add(label);
            }
            slots.add(new Slot(icon, panel, frame, label, LabelMetrics.padded(labels.get(i)), home, labelOffset, iconSize, panelSide,
                FRAME * scale, LabelMetrics.LABEL_SCALE * scale));
        }
        return new View(this.threads, viewer, slots, all);
    }

    private <T extends Display> T spawn(final Player viewer, final Location at, final Class<T> type, final Consumer<T> setup) {
        final T entity = at.getWorld().spawn(at, type, display -> {
            display.setPersistent(false);
            display.setVisibleByDefault(false); // before the spawn is sent: nobody but the viewer ever sees it
            display.getPersistentDataContainer().set(this.key, PersistentDataType.BYTE, (byte) 1);
            display.setBillboard(Display.Billboard.CENTER);
            display.setBrightness(new Display.Brightness(15, 15));
            display.setShadowRadius(0);
            setup.accept(display);
        });
        viewer.showEntity(this.plugin, entity);
        return entity;
    }

    private static Location at(final World world, final Vec3 point) {
        return new Location(world, point.x(), point.y(), point.z());
    }

    /** The item for an id checked by the config; paper when it doesn't exist (any more). */
    private static ItemStack item(final String id) {
        final NamespacedKey key = NamespacedKey.fromString(id);
        final ItemType type = key == null ? null : RegistryAccess.registryAccess().getRegistry(RegistryKey.ITEM).get(key);
        return (type == null ? ItemType.PAPER : type).createItemStack();
    }

    /** Uniform scale, moved by {@code translation} in the display's own frame. */
    private static Transformation uniform(final float size, final Vector3f translation) {
        return new Transformation(new Vector3f(translation), new AxisAngle4f(), new Vector3f(size), new AxisAngle4f());
    }

    /**
     * A square of {@code side} blocks from the background of one space, centred on its position
     * (plus {@code translation}). Text displays grow upwards and their background sits a little
     * right, so it is moved down by half its height and left by {@link #PANEL_SHIFT}.
     */
    private static Transformation square(final float side, final Vector3f translation) {
        return new Transformation(new Vector3f(translation.x - side * PANEL_SHIFT, translation.y - side / 2, translation.z),
            new AxisAngle4f(), new Vector3f(side / SPACE_WIDTH, side / SPACE_HEIGHT, 1), new AxisAngle4f());
    }

    private static void animate(final Display display, final Transformation to, final int ticks, final int delay) {
        display.setInterpolationDelay(delay);
        display.setInterpolationDuration(ticks);
        display.setTransformation(to);
    }

    /**
     * One entry's entities and sizes.
     *
     * @param home        from the slot to the ring's centre, in the display frame (where entries fly from and back to)
     * @param labelOffset the label's place beside the icon, in the display frame
     */
    private record Slot(ItemDisplay icon, @Nullable TextDisplay panel, @Nullable TextDisplay frame, @Nullable TextDisplay label,
                        Component text, Vector3f home, Vector3f labelOffset, float iconSize, float panelSide, float frameWidth,
                        float labelScale) {

        /** Shows the entry at rest or selected. */
        void style(final boolean selected, final int ticks, final int delay) {
            animate(this.icon, uniform(this.iconSize * (selected ? ICON_GROWTH : 1f), new Vector3f()), ticks, delay);
            final float panel = this.panelSide * (selected ? PANEL_GROWTH : 1f);
            if (this.panel != null && this.frame != null) {
                this.panel.setBackgroundColor(selected ? GLASS_SELECTED : GLASS);
                animate(this.panel, square(panel, new Vector3f()), ticks, delay);
                // The frame is the panel plus a border; at rest it is gone (the panel is see-through).
                animate(this.frame, square(selected ? panel + 2 * this.frameWidth : TINY, new Vector3f()), ticks, delay);
            }
            if (this.label != null) {
                this.label.setBackgroundColor(selected ? ACCENT : GLASS);
                this.label.text(this.text.color(selected ? SELECTED_TEXT : Palette.TEXT));
                animate(this.label, uniform(this.labelScale, this.labelOffset), ticks, delay);
            }
        }

        /** Pulls the entry back to the centre. A chosen entry stays in place and only its icon is left, pulsing. */
        void collapse(final boolean chosen) {
            if (chosen) {
                animate(this.icon, uniform(this.iconSize * CHOSEN_PULSE, new Vector3f()), 2, 0);
            } else {
                animate(this.icon, uniform(TINY, this.home), CLOSE_TICKS, 0);
            }
            final Vector3f to = chosen ? new Vector3f() : this.home;
            if (this.panel != null && this.frame != null) {
                animate(this.panel, square(TINY, to), CLOSE_TICKS, 0);
                animate(this.frame, square(TINY, to), CLOSE_TICKS, 0);
            }
            if (this.label != null) {
                animate(this.label, uniform(TINY, chosen ? this.labelOffset : this.home), CLOSE_TICKS, 0);
            }
        }

        /** After the pulse: the chosen icon shrinks away too. */
        void fade() {
            animate(this.icon, uniform(TINY, new Vector3f()), 2, 0);
        }
    }

    /** One menu's entities. */
    private record View(Threads threads, Player viewer, List<Slot> slots, List<Entity> all) implements MenuView {

        @Override
        public void appear() {
            for (int i = 0; i < this.slots.size(); i++) {
                this.slots.get(i).style(false, OPEN_TICKS, i); // one entry after another, clockwise
            }
        }

        @Override
        public void hover(final int previous, final int now) {
            if (previous >= 0) {
                this.slots.get(previous).style(false, HOVER_TICKS, 0);
            }
            if (now >= 0) {
                this.slots.get(now).style(true, HOVER_TICKS, 0);
            }
        }

        @Override
        public boolean owned() {
            for (final Entity entity : this.all) {
                if (!entity.isValid() || !Bukkit.isOwnedByCurrentRegion(entity)) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public void dismiss(final int chosen) {
            for (int i = 0; i < this.slots.size(); i++) {
                this.slots.get(i).collapse(i == chosen);
            }
            if (chosen >= 0) {
                final Slot slot = this.slots.get(chosen);
                // A change in the same tick would replace the pulse: the shrink follows two ticks later.
                this.threads.laterOnPlayer(this.viewer, () -> {
                    if (slot.icon().isValid()) {
                        slot.fade();
                    }
                }, null, 2);
            }
            // Removed once the animation ran; at once if the viewer left in the meantime.
            this.threads.laterOnPlayer(this.viewer, this::remove, this::remove, CLOSE_TICKS + 1);
        }

        @Override
        public void remove() {
            for (final Entity entity : this.all) {
                this.threads.onEntity(entity, entity::remove, null);
            }
        }
    }
}
