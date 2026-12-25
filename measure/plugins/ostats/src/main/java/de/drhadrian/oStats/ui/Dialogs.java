package de.drhadrian.oStats.ui;

import de.drhadrian.oStats.Threads;
import de.drhadrian.oStats.text.Msg;
import de.drhadrian.oStats.text.Palette;
import de.drhadrian.oStats.text.Texts;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.dialog.DialogResponseView;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.action.DialogActionCallback;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.translation.GlobalTranslator;
import org.bukkit.entity.Player;
import org.slf4j.Logger;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * oStats' dialogs (guideline §6): Confirm on the left, Cancel on the right, Escape closes like
 * Cancel, and every button re-checks who pressed it. Dialog text is rendered for the viewer's
 * locale.
 */
public final class Dialogs {

    private static final ClickCallback.Options ONCE = ClickCallback.Options.builder()
        .uses(1)
        .lifetime(Duration.ofMinutes(10))
        .build();

    private final Logger logger;
    private final Threads threads;
    private final OpenDialogs open = new OpenDialogs();

    /** @param threads button actions run on the global thread, which owns oStats' state (Folia: callbacks come on the player's) */
    public Dialogs(final Logger logger, final Threads threads) {
        this.logger = logger;
        this.threads = threads;
    }

    /** Which players may still have one of our dialogs open (closed on world change, death, reload and shutdown). */
    public OpenDialogs open() {
        return this.open;
    }

    private static Component render(final Component component, final Locale locale) {
        return GlobalTranslator.render(component, locale);
    }

    private static Component title(final Component title, final Locale locale) {
        return render(title.color(Palette.PRIMARY).decorate(TextDecoration.BOLD), locale);
    }

    /**
     * A confirmation for something that can't be undone: Confirm in the error colour, {@code WARN}
     * when it opens. {@code onConfirm} runs for the viewer only, and must check everything again.
     */
    public void confirmDestructive(final Player player, final Component title, final Component body, final Runnable onConfirm) {
        final Locale locale = player.locale();
        final ActionButton confirm = ActionButton.builder(render(Msg.of("ostats.common.confirm-button").color(Palette.ERROR), locale))
            .width(120)
            .action(this.callback(player, p -> onConfirm.run()))
            .build();
        // Cancel also goes through a callback, only so we know the dialog is closed.
        final ActionButton cancel = ActionButton.builder(render(Msg.of("ostats.common.cancel-button"), locale)).width(120)
            .action(this.callback(player, p -> Threads.forPlayer(p, () -> p.playSound(Sounds.CLICK))))
            .build();
        this.show(player, title, List.of(DialogBody.plainMessage(render(body, locale))), confirm, cancel, Sounds.WARN);
    }

    private void show(final Player player, final Component title, final List<DialogBody> body, final ActionButton confirm,
                      final ActionButton cancel, final Sound sound) {
        final Locale locale = player.locale();
        final Dialog dialog = Dialog.create(builder -> builder.empty()
            .base(DialogBase.builder(title(title, locale))
                .canCloseWithEscape(true)
                .pause(false)
                .body(body)
                .build())
            .type(DialogType.confirmation(confirm, cancel)));
        this.open.opened(player);
        // Showing a dialog touches the player: on their own thread (Folia).
        Threads.forPlayer(player, () -> {
            player.showDialog(dialog);
            player.playSound(sound);
        });
    }

    /** Runs a button action; an unexpected error is logged with context and the player gets a short message. */
    void runSafely(final Player player, final Runnable action) {
        try {
            action.run();
        } catch (final RuntimeException e) {
            this.logger.error("Error in a dialog button for " + player.getName() + " (" + player.getUniqueId() + ")", e);
            Texts.send(player, Msg.of("ostats.common.internal-error"), Sounds.ERROR);
        }
    }

    /** Wraps a callback so it only ever runs for the player the dialog was shown to. */
    private DialogAction callback(final Player viewer, final Consumer<Player> action) {
        final UUID viewerId = viewer.getUniqueId();
        final DialogActionCallback callback = (final DialogResponseView response, final Audience audience) -> {
            if (audience instanceof final Player player && player.getUniqueId().equals(viewerId) && player.isOnline()) {
                this.open.answered(viewerId); // every button closes the dialog
                this.threads.onGlobal(() -> this.runSafely(player, () -> action.accept(player)));
            }
        };
        return DialogAction.customClick(callback, ONCE);
    }
}
