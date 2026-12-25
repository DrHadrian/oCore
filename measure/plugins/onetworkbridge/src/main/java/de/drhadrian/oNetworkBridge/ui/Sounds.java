package de.drhadrian.oNetworkBridge.ui;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;

import java.util.List;

/**
 * The subtle UI sound palette shared by every plugin of the ecosystem. Play with
 * {@code player.playSound(Sounds.X)} so only that player hears it, at most one per action.
 * Shared class: keep it identical in all plugins.
 */
public final class Sounds {

    /** An action succeeded (bought, created, saved). */
    public static final Sound SUCCESS = sound("block.note_block.bell", 0.4f, 1.5f);
    /** An action was denied or failed, including command errors. */
    public static final Sound ERROR = sound("block.note_block.bass", 0.5f, 0.7f);
    /** Warning messages, and before a destructive confirmation. */
    public static final Sound WARN = sound("block.note_block.pling", 0.4f, 0.8f);
    /** Buttons in GUIs and dialogs whose result plays no other sound. */
    public static final Sound CLICK = sound("ui.button.click", 0.3f, 1.2f);
    /** A dialog or GUI opens. */
    public static final Sound OPEN = sound("block.note_block.chime", 0.3f, 1.2f);
    /** The player received something (items, payment, invite). */
    public static final Sound RECEIVE = sound("block.note_block.pling", 0.4f, 1.6f);
    /** A player reached a milestone. */
    public static final Sound MILESTONE = sound("entity.player.levelup", 0.3f, 1.2f);
    /** The whole server reached a community goal: a soft, swelling beacon sound for everyone online. */
    public static final Sound COMMUNITY_GOAL = sound("block.beacon.activate", 0.25f, 1.2f);

    /** A very quiet tick when the selection moves onto another option (radial menus); never for anything else. */
    public static final Sound HOVER = sound("ui.button.click", 0.12f, 1.9f);
    /** A short, dry tick once per second during the last 10 seconds of a restart countdown (heard by everyone on the server). */
    public static final Sound COUNTDOWN = sound("block.note_block.hat", 0.35f, 1.0f);

    /** Every sound above. */
    public static final List<Sound> ALL = List.of(SUCCESS, ERROR, WARN, CLICK, OPEN, RECEIVE, MILESTONE, COMMUNITY_GOAL, HOVER, COUNTDOWN);

    private Sounds() {
    }

    private static Sound sound(final String key, final float volume, final float pitch) {
        return Sound.sound(Key.key(key), Sound.Source.MASTER, volume, pitch);
    }
}
