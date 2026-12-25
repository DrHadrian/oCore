package de.drhadrian.oGraves.display;

import de.drhadrian.oGraves.text.Msg;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextColor;

import java.util.List;

/**
 * The look of the {@code headstone} style: a stone on a plinth with a stepped, rounded top, a few
 * moss patches and an engraving on the front. The player head (a real block) sits on top of it.
 * <p>
 * All sizes are in pixels (1/16 block). x and z are measured from the centre of the block, y from
 * its bottom. The front of the stone faces +z (south) and the whole model is turned with the head.
 * This class only describes the model; {@link DisplayManager} spawns it.
 */
public final class HeadstoneModel {

    /** One block display: a block stretched to a box. */
    public record Part(String block, float x, float y, float z, float width, float height, float depth) {

        static Part box(final String block, final float x1, final float x2, final float y1, final float y2, final float z1, final float z2) {
            return new Part(block, x1, y1, z1, x2 - x1, y2 - y1, z2 - z1);
        }

        public float maxX() {
            return this.x + this.width;
        }

        public float maxY() {
            return this.y + this.height;
        }

        public float maxZ() {
            return this.z + this.depth;
        }
    }

    private static final String PLINTH = "minecraft:smooth_stone";
    private static final String STONE = "minecraft:andesite";
    private static final String MOSS = "minecraft:moss_block";

    /** The stone (plinth, body, shoulders, crown), then the moss patches, which stick out a little so they don't flicker. */
    public static final List<Part> PARTS = List.of(
        Part.box(PLINTH, -7, 7, 0, 2, -4, 4),
        Part.box(STONE, -6, 6, 2, 13, -2, 2),
        Part.box(STONE, -5, 5, 13, 15, -2, 2),
        Part.box(STONE, -4, 4, 15, 16, -2, 2),
        // bottom left corner of the stone
        Part.box(MOSS, -6.2f, -3.5f, 2, 5, -0.5f, 2.2f),
        // on the plinth, front right
        Part.box(MOSS, 1.5f, 7.1f, 1.9f, 2.3f, 1.8f, 4.1f),
        // right side, halfway up
        Part.box(MOSS, 5.9f, 6.2f, 7, 11, -1, 1.5f),
        // top left shoulder
        Part.box(MOSS, -5.2f, -3.6f, 12.5f, 15.2f, -2.2f, 2.2f));

    /** Where the front face of the stone is (pixels, +z). */
    public static final float FRONT = 2;
    /** Height of the middle of the engraving (pixels). */
    public static final float ENGRAVING_CENTRE = 8.5f;
    /** The engraving uses at most this much of the stone's width (blocks; the stone is 0.75 wide). */
    public static final float ENGRAVING_WIDTH = 0.6f;
    /** Names up to this length are engraved; longer ones would be too small to read, so they get "RIP". */
    public static final int MAX_NAME_LENGTH = 10;
    /** The largest text scale (short names and "RIP"). */
    public static final float MAX_TEXT_SCALE = 0.9f;
    /** Dark grey, so the letters look carved into the stone. A material colour, not a chat colour. */
    public static final TextColor ENGRAVING_COLOR = TextColor.color(0x2E3236);

    /** Text display font metrics: one font pixel is 0.025 blocks at scale 1; a character is about 6 font pixels wide, a line 10 high. */
    private static final float FONT_PIXEL = 0.025f;
    private static final int CHAR_WIDTH = 6;
    private static final int LINE_HEIGHT = 10;

    private HeadstoneModel() {
    }

    /**
     * The yaw the model's parts are spawned with, for a head turned to {@code headYaw}
     * ({@link de.drhadrian.oGraves.grave.GraveService#yaw}). A head and a display entity with the
     * same yaw face opposite ways (seen in game), so the model is turned half way round to put the
     * engraving on the same side as the face.
     */
    public static float modelYaw(final float headYaw) {
        final float yaw = (headYaw + 180f) % 360f;
        return yaw < 0 ? yaw + 360f : yaw;
    }

    /** True if the owner's name fits on the stone; otherwise the lang key {@code ograves.tombstone.engraving} ("RIP") is used. */
    public static boolean engravesName(final String ownerName) {
        return !ownerName.isBlank() && ownerName.length() <= MAX_NAME_LENGTH;
    }

    /** The engraving: the owner's name if it fits, else "RIP" (translatable). */
    public static Component engraving(final String ownerName) {
        final Component text = engravesName(ownerName)
            ? Component.text(ownerName)
            : Msg.of("ograves.tombstone.engraving");
        return text.color(ENGRAVING_COLOR);
    }

    /** The number of characters the engraving shows, for sizing. */
    public static int engravingLength(final String ownerName) {
        return engravesName(ownerName) ? ownerName.length() : 3;
    }

    /** Text scale so the engraving fits {@link #ENGRAVING_WIDTH}, at most {@link #MAX_TEXT_SCALE}. */
    public static float textScale(final int characters) {
        if (characters <= 0) {
            return MAX_TEXT_SCALE;
        }
        return Math.min(MAX_TEXT_SCALE, ENGRAVING_WIDTH / (characters * CHAR_WIDTH * FONT_PIXEL));
    }

    /** Width of the engraving in blocks. */
    public static float textWidth(final int characters, final float scale) {
        return characters * CHAR_WIDTH * FONT_PIXEL * scale;
    }

    /** Height of the engraving's line in blocks. */
    public static float textHeight(final float scale) {
        return LINE_HEIGHT * FONT_PIXEL * scale;
    }

    /** Where the bottom of the text goes (blocks above the block's bottom), so the line is centred on {@link #ENGRAVING_CENTRE}. */
    public static float textBottom(final float scale) {
        return ENGRAVING_CENTRE / 16f - textHeight(scale) / 2f;
    }
}
