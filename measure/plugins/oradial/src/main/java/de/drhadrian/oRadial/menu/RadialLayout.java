package de.drhadrian.oRadial.menu;

import java.util.ArrayList;
import java.util.List;

/**
 * Where the menu's entries float, and which one the viewer looks at.
 *
 * <p>The ring stands upright between the viewer and the target, a little in front of the target's
 * chest, facing the viewer. The entries go clockwise as the viewer sees them, starting half a step
 * right of the top: the top itself stays free for the target's name tag, two entries sit left and
 * right, four on the diagonals. Plain maths, no server objects.
 */
public final class RadialLayout {

    /** How far the ring floats in front of the target, towards the viewer (blocks). */
    public static final double FORWARD = 0.6;
    /** Entries further than this from the vertical axis (cosine of their angle) get their label beside them. */
    static final double SIDE_THRESHOLD = 0.35;

    /** Where a label sits next to its icon. */
    public enum LabelSide { LEFT, RIGHT, ABOVE, BELOW }

    private RadialLayout() {
    }

    /**
     * The ring for one opening.
     *
     * @param center    the ring's centre (in front of the target's chest), its plane faces {@code toViewer}
     * @param right     the viewer's right along the ring's plane (horizontal, length 1)
     * @param toViewer  horizontal direction from the target to the viewer (length 1)
     * @param slots     one position per entry
     * @param angles    each entry's angle on the ring (radians, 0 = right, counter-clockwise as seen by the viewer)
     * @param radius    the ring's radius
     * @param eye       the viewer's eyes when the menu opened
     */
    public record Ring(Vec3 center, Vec3 right, Vec3 toViewer, List<Vec3> slots, List<Double> angles, double radius, Vec3 eye) {

        public Ring {
            slots = List.copyOf(slots);
            angles = List.copyOf(angles);
        }

        /** Which side of its icon an entry's label goes on: always away from the centre, so the target stays visible. */
        public LabelSide labelSide(final int slot) {
            final double cos = Math.cos(this.angles.get(slot));
            if (cos > SIDE_THRESHOLD) {
                return LabelSide.RIGHT;
            }
            if (cos < -SIDE_THRESHOLD) {
                return LabelSide.LEFT;
            }
            return Math.sin(this.angles.get(slot)) > 0 ? LabelSide.ABOVE : LabelSide.BELOW;
        }

        /**
         * Slightly behind a slot, straight along the viewer's line of sight to it: layers at different
         * depths (panel, frame) then stay exactly centred on each other on screen. Pushed back along
         * any other direction, an entry seen at an angle would show them shifted (parallax).
         */
        public Vec3 behind(final int slot, final double depth) {
            final Vec3 at = this.slots.get(slot);
            return at.plus(at.minus(this.eye).normalized(this.toViewer.times(-1)).times(depth));
        }
    }

    /**
     * Lays out {@code count} entries around the target.
     *
     * @param targetChest the point the ring is centred on (the target's chest)
     * @param viewerEye   the viewer's eyes
     */
    public static Ring around(final Vec3 targetChest, final Vec3 viewerEye, final int count, final double radius) {
        if (count < 1) {
            throw new IllegalArgumentException("a ring needs at least one entry");
        }
        final Vec3 flat = new Vec3(viewerEye.x() - targetChest.x(), 0, viewerEye.z() - targetChest.z());
        final Vec3 toViewer = flat.normalized(new Vec3(0, 0, 1));
        // The viewer looks along -toViewer; their right is (-toViewer) x up.
        final Vec3 right = new Vec3(toViewer.z(), 0, -toViewer.x());
        final Vec3 center = targetChest.plus(toViewer.times(FORWARD));
        final List<Vec3> slots = new ArrayList<>(count);
        final List<Double> angles = new ArrayList<>(count);
        final double step = 2 * Math.PI / count;
        for (int i = 0; i < count; i++) {
            final double angle = Math.PI / 2 - step / 2 - i * step;
            angles.add(angle);
            slots.add(center.plus(right.times(Math.cos(angle) * radius)).plus(Vec3.UP.times(Math.sin(angle) * radius)));
        }
        return new Ring(center, right, toViewer, slots, angles, radius, viewerEye);
    }

    /** The part of an entry that selects it when looked at: from its icon to the end of its label. */
    public record Target(Vec3 from, Vec3 to) {

        public static Target point(final Vec3 at) {
            return new Target(at, at);
        }
    }

    /**
     * What the viewer can look at to select each entry: the icon and, with labels, the label too,
     * which reaches outwards from the icon.
     *
     * @param reaches how far each entry's label reaches from its icon (0 without labels)
     */
    public static List<Target> targets(final Ring ring, final List<Double> reaches) {
        final List<Target> out = new ArrayList<>(ring.slots().size());
        for (int i = 0; i < ring.slots().size(); i++) {
            final Vec3 icon = ring.slots().get(i);
            final double reach = reaches.get(i);
            final Vec3 towards = switch (ring.labelSide(i)) {
                case RIGHT -> ring.right();
                case LEFT -> ring.right().times(-1);
                case ABOVE -> Vec3.UP;
                case BELOW -> Vec3.UP.times(-1);
            };
            out.add(new Target(icon, icon.plus(towards.times(reach))));
        }
        return out;
    }

    /** {@link #hovered(Vec3, Vec3, List, double)} for icons only. */
    public static int hoveredPoint(final Vec3 eye, final Vec3 direction, final List<Vec3> slots, final double hoverRadius) {
        return hovered(eye, direction, slots.stream().map(Target::point).toList(), hoverRadius);
    }

    /** Points checked along a target (icon to label end). */
    private static final int SAMPLES = 12;

    /**
     * The entry the viewer looks at: the one whose icon or label is closest to their line of sight,
     * if that line passes within {@code hoverRadius} of it in front of them; -1 for none.
     *
     * @param direction where the viewer looks (length 1)
     */
    public static int hovered(final Vec3 eye, final Vec3 direction, final List<Target> targets, final double hoverRadius) {
        int best = -1;
        double bestDistance = hoverRadius;
        for (int i = 0; i < targets.size(); i++) {
            final Target target = targets.get(i);
            final int samples = target.from().equals(target.to()) ? 0 : SAMPLES;
            for (int k = 0; k <= samples; k++) {
                final Vec3 point = samples == 0 ? target.from()
                    : target.from().plus(target.to().minus(target.from()).times((double) k / samples));
                final Vec3 toPoint = point.minus(eye);
                final double along = toPoint.dot(direction);
                if (along <= 0) {
                    continue; // behind the viewer
                }
                final double off = toPoint.minus(direction.times(along)).length();
                if (off <= bestDistance) {
                    bestDistance = off;
                    best = i;
                }
            }
        }
        return best;
    }
}
