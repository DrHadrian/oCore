package de.drhadrian.oModControl.ui;

import de.drhadrian.oModControl.Threads;
import de.drhadrian.oModControl.text.Msg;
import de.drhadrian.oModControl.text.Palette;
import de.drhadrian.oModControl.text.Texts;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.dialog.DialogResponseView;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.action.DialogActionCallback;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.translation.GlobalTranslator;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * oModControl's dialogs (guideline §6): Confirm on the left, Cancel on the right, Escape closes like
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

    /** @param threads button actions run on the global thread, which owns oModControl's state (Folia: callbacks come on the player's) */
    public Dialogs(final Logger logger, final Threads threads) {
        this.logger = logger;
        this.threads = threads;
    }

    /** Which players may still have one of our dialogs open (closed on world change, death, reload and shutdown). */
    public OpenDialogs open() {
        return this.open;
    }

    /** Renders a component for a viewer's locale (dialog inputs are built by their callers). */
    public static Component render(final Component component, final Locale locale) {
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
        final ActionButton confirm = ActionButton.builder(render(Msg.of("omodcontrol.common.confirm-button").color(Palette.ERROR), locale))
            .width(120)
            .action(this.callback(player, p -> onConfirm.run()))
            .build();
        // Cancel also goes through a callback, only so we know the dialog is closed.
        final ActionButton cancel = ActionButton.builder(render(Msg.of("omodcontrol.common.cancel-button"), locale)).width(120)
            .action(this.callback(player, p -> Threads.forPlayer(p, () -> p.playSound(Sounds.CLICK))))
            .build();
        this.show(player, title, List.of(DialogBody.plainMessage(render(body, locale))), confirm, cancel, Sounds.WARN);
    }

    /** Width of menu buttons and text. */
    static final int MENU_WIDTH = 300;

    /**
     * One menu button: its label, an optional tooltip, and what a click does (on the global thread,
     * for the viewer only; it must check everything again).
     */
    public record Button(Component label, @Nullable Component tooltip, Consumer<Player> action) {
    }

    /**
     * A menu (guideline §6): text, then one button per row; the exit button (Back or Close) comes
     * last and runs on Escape too.
     *
     * @param sound played when it opens; null when it reopens after an action that played its own sound
     */
    public void menu(final Player player, final Component title, final List<Component> body, final List<Button> buttons, final Button exit,
                     final @Nullable Sound sound) {
        final Locale locale = player.locale();
        final List<ActionButton> actions = new ArrayList<>();
        for (final Button button : buttons) {
            actions.add(this.button(player, button, locale));
        }
        final List<DialogBody> text = body.stream().map(line -> (DialogBody) DialogBody.plainMessage(render(line, locale), MENU_WIDTH)).toList();
        final Dialog dialog = Dialog.create(builder -> builder.empty()
            .base(DialogBase.builder(title(title, locale))
                .canCloseWithEscape(true)
                .pause(false)
                .body(text)
                .build())
            .type(DialogType.multiAction(actions, this.button(player, exit, locale), 1)));
        this.open.opened(player);
        // Showing a dialog touches the player: on their own thread (Folia).
        Threads.forPlayer(player, () -> {
            player.showDialog(dialog);
            if (sound != null) {
                player.playSound(sound);
            }
        });
    }

    /**
     * A form (guideline §6): text and inputs, Confirm on the left and Cancel on the right; Escape
     * closes like Cancel. {@code onConfirm} gets the entered values on the global thread, for the
     * viewer only, and must check everything again (and clamp numbers).
     *
     * @param inputs already rendered for the viewer ({@link #render})
     */
    public void form(final Player player, final Component title, final List<Component> body, final List<DialogInput> inputs,
                     final Component confirmLabel, final BiConsumer<Player, DialogResponseView> onConfirm) {
        final Locale locale = player.locale();
        final UUID viewerId = player.getUniqueId();
        final DialogActionCallback callback = (final DialogResponseView response, final Audience audience) -> {
            if (audience instanceof final Player clicker && clicker.getUniqueId().equals(viewerId) && clicker.isOnline()) {
                this.open.answered(viewerId);
                this.threads.onGlobal(() -> this.runSafely(clicker, () -> onConfirm.accept(clicker, response)));
            }
        };
        final ActionButton confirm = ActionButton.builder(render(confirmLabel, locale)).width(120)
            .action(DialogAction.customClick(callback, ONCE))
            .build();
        final ActionButton cancel = ActionButton.builder(render(Msg.of("omodcontrol.common.cancel-button"), locale)).width(120)
            .action(this.callback(player, p -> Threads.forPlayer(p, () -> p.playSound(Sounds.CLICK))))
            .build();
        final List<DialogBody> text = body.stream().map(line -> (DialogBody) DialogBody.plainMessage(render(line, locale), MENU_WIDTH)).toList();
        final Dialog dialog = Dialog.create(builder -> builder.empty()
            .base(DialogBase.builder(title(title, locale))
                .canCloseWithEscape(true)
                .pause(false)
                .body(text)
                .inputs(inputs)
                .build())
            .type(DialogType.confirmation(confirm, cancel)));
        this.open.opened(player);
        Threads.forPlayer(player, () -> {
            player.showDialog(dialog);
            player.playSound(Sounds.OPEN);
        });
    }

    private ActionButton button(final Player player, final Button button, final Locale locale) {
        return ActionButton.builder(render(button.label(), locale))
            .tooltip(button.tooltip() == null ? null : render(button.tooltip(), locale))
            .width(MENU_WIDTH)
            .action(this.callback(player, button.action()))
            .build();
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
            Texts.send(player, Msg.of("omodcontrol.common.internal-error"), Sounds.ERROR);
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
