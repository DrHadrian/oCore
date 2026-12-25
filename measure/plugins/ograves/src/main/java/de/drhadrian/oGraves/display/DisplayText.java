package de.drhadrian.oGraves.display;

import net.kyori.adventure.text.Component;
import org.bukkit.entity.TextDisplay;

/**
 * Changes the text of a {@link TextDisplay} so that players really see the change.
 *
 * <p>Our texts are translatable components whose values are MiniMessage arguments
 * ({@code Argument.string}/{@code Argument.component}). Those are virtual components: until a
 * player's packet is rendered they stand as empty text. The server compares the old and the new
 * text in that unrendered form before it sends entity data, so a text that only changes in its
 * arguments (a new owner, a new stock count, less time left) counts as unchanged and is never sent.
 * Setting an empty text first makes the next value always count as a change.
 */
public final class DisplayText {

    private DisplayText() {
    }

    /** Sets {@code text} on {@code display}; players see it even if only its arguments changed. */
    public static void set(final TextDisplay display, final Component text) {
        display.text(Component.empty());
        display.text(text);
    }
}
