package de.drhadrian.oRadial.menu;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.joml.Vector3f;

/**
 * Sizes of the menu's panels and labels, in blocks. Text displays use 1/40 block per font pixel at
 * scale 1. The label width is estimated from the default font's glyph widths (the server can't
 * measure text), which is close enough to place a label beside its icon and to make it selectable.
 * Every size takes the menu's {@code scale}, which keeps the menu the same size on screen at any
 * distance.
 */
public final class LabelMetrics {

    /** Labels are text displays at this scale (times the menu's scale). */
    public static final float LABEL_SCALE = 0.7f;
    /** The panel's side is this much of the icon's size. */
    public static final float PANEL_FACTOR = 1.4f;
    /** Space between a panel and its label (times the menu's scale). */
    public static final float GAP = 0.035f;
    /** One space of padding on each side of a label's text, so it reads as a chip, not a highlight. */
    public static final String PAD = " ";
    private static final float PIXEL = 1 / 40f;
    /** A text display's background is one pixel wider than the text on each side. */
    private static final int PADDING = 1;
    /** One line: 9 px font plus the background's top padding. */
    private static final int LINE = 10;

    private LabelMetrics() {
    }

    /** The label as shown: its text with a space of padding on each side. */
    public static Component padded(final Component label) {
        return Component.text(PAD).append(label).append(Component.text(PAD));
    }

    /** Half the side of the panel behind an icon of this (already scaled) size. */
    public static float panelHalf(final float iconSize) {
        return iconSize * PANEL_FACTOR / 2;
    }

    /** A label's height with its background. */
    public static float height(final float scale) {
        return LINE * PIXEL * LABEL_SCALE * scale;
    }

    /** A label's estimated width with its background and padding. */
    public static float width(final Component label, final float scale) {
        final String text = PlainTextComponentSerializer.plainText().serialize(padded(label));
        int pixels = 2 * PADDING;
        for (int i = 0; i < text.length(); i++) {
            pixels += advance(text.charAt(i));
        }
        return pixels * PIXEL * LABEL_SCALE * scale;
    }

    /** Glyph width plus one pixel of spacing, for the default Minecraft font. */
    static int advance(final char c) {
        return switch (c) {
            case 'i', '!', '.', ',', ':', ';', '|', '\'' -> 2;
            case 'l', '`' -> 3;
            case ' ', 't', 'I', '[', ']', '"', '*' -> 4;
            case 'f', 'k', '<', '>', '(', ')', '{', '}' -> 5;
            case '@', '~' -> 7;
            default -> 6;
        };
    }

    /**
     * Where a label sits relative to its icon, in the display's own frame (x is the viewer's right,
     * y up, because the display always faces the viewer). Text displays grow upwards from their
     * position and are centred horizontally, so side labels move by half their width.
     */
    public static Vector3f offset(final RadialLayout.LabelSide side, final Component label, final float iconSize, final float scale) {
        final float width = width(label, scale);
        final float height = height(scale);
        final float half = panelHalf(iconSize) + GAP * scale;
        return switch (side) {
            case RIGHT -> new Vector3f(half + width / 2, -height / 2, 0);
            case LEFT -> new Vector3f(-half - width / 2, -height / 2, 0);
            case ABOVE -> new Vector3f(0, half, 0);
            case BELOW -> new Vector3f(0, -half - height, 0);
        };
    }

    /**
     * How far from the icon's centre the label reaches, outwards (blocks): the part of the entry
     * that can be looked at to select it, besides the icon itself.
     */
    public static float reach(final RadialLayout.LabelSide side, final Component label, final float iconSize, final float scale) {
        final float half = panelHalf(iconSize) + GAP * scale;
        return switch (side) {
            case RIGHT, LEFT -> half + width(label, scale);
            case ABOVE, BELOW -> half + height(scale);
        };
    }
}
