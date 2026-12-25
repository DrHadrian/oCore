package de.drhadrian.oGraves.ui;

import de.drhadrian.oGraves.Threads;
import de.drhadrian.oGraves.grave.Grave;
import de.drhadrian.oGraves.grave.GraveService;
import de.drhadrian.oGraves.text.Msg;
import de.drhadrian.oGraves.text.Palette;
import de.drhadrian.oGraves.text.Texts;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.dialog.DialogResponseView;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.action.DialogActionCallback;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.input.SingleOptionDialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.translation.Argument;
import net.kyori.adventure.translation.GlobalTranslator;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.BiConsumer;

/**
 * Native Minecraft dialogs (Paper Dialog API): the player picker for sharing a grave and the
 * confirmation before destructive staff actions. Confirm/primary button left, Cancel right; Escape
 * does the same as Cancel. Everything is rendered for the viewer's language.
 *
 * <p>Threads (Folia): dialogs are shown on the viewer's thread, and button callbacks (which can come
 * on any thread) are handed to the clicking player's thread first. Same as oShops.
 */
@SuppressWarnings("UnstableApiUsage")
public final class GraveDialogs {

    /** Most players offered in the share picker (the rest can be named in the command). */
    public static final int MAX_CHOICES = 50;
    private static final ClickCallback.Options ONCE = ClickCallback.Options.builder()
        .uses(1)
        .lifetime(Duration.ofMinutes(10))
        .build();

    private final GraveService service;
    private final Threads threads;
    private final OpenDialogs open = new OpenDialogs();

    public GraveDialogs(final GraveService service) {
        this.service = service;
        this.threads = service.threads();
    }

    /** Which players may still have one of our dialogs open. */
    public OpenDialogs open() {
        return this.open;
    }

    private static Component render(final Component component, final Locale locale) {
        return GlobalTranslator.render(component, locale);
    }

    private static Component title(final Component title, final Locale locale) {
        return render(title.color(Palette.PRIMARY).decorate(TextDecoration.BOLD), locale);
    }

    // ------------------------------------------------------------------ sharing

    /**
     * Lets the owner pick an online player to trust for this grave. The choice is checked again
     * when the button is pressed (still online, grave still theirs and active).
     */
    public void sharePicker(final Player owner, final Grave grave) {
        final List<Player> candidates = new ArrayList<>();
        for (final Player online : Bukkit.getOnlinePlayers()) {
            if (!online.getUniqueId().equals(owner.getUniqueId()) && !grave.isTrusted(online.getUniqueId()) && owner.canSee(online)) {
                candidates.add(online);
            }
        }
        if (candidates.isEmpty()) {
            Texts.send(owner, Msg.of("ograves.trust.nobody-online"), Sounds.ERROR);
            return;
        }
        candidates.sort((a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        final Locale locale = owner.locale();
        final List<SingleOptionDialogInput.OptionEntry> entries = new ArrayList<>();
        for (int i = 0; i < candidates.size() && i < MAX_CHOICES; i++) {
            final Player candidate = candidates.get(i);
            entries.add(SingleOptionDialogInput.OptionEntry.create(candidate.getUniqueId().toString(),
                Component.text(candidate.getName()), i == 0));
        }
        final List<DialogBody> body = List.of(DialogBody.plainMessage(render(Msg.of("ograves.dialog.share.body",
            Argument.component("location", this.service.texts().location(grave))), locale)));
        final List<DialogInput> inputs = List.of(DialogInput.singleOption("player",
            render(Msg.of("ograves.dialog.share.player"), locale), entries).width(300).build());
        final UUID graveId = grave.id();
        final ActionButton share = ActionButton.builder(render(Msg.of("ograves.dialog.share.confirm"), locale))
            .width(120)
            .action(this.callback(owner, (p, response) -> {
                final Grave current = this.service.registry().byId(graveId);
                final String raw = response.getText("player");
                final Player chosen = raw == null ? null : playerOf(raw);
                if (current == null) {
                    Texts.send(p, Msg.of("ograves.grave.gone"), Sounds.ERROR);
                } else if (chosen == null) {
                    Texts.send(p, Msg.of("ograves.trust.left"), Sounds.ERROR);
                } else {
                    this.service.trust(p, current, chosen.getUniqueId(), chosen.getName());
                }
            }))
            .build();
        this.show(owner, Msg.of("ograves.dialog.share.title"), body, inputs, share, Sounds.OPEN);
    }

    private static @Nullable Player playerOf(final String rawId) {
        try {
            return Bukkit.getPlayer(UUID.fromString(rawId));
        } catch (final IllegalArgumentException e) {
            return null; // not a UUID: never offered by us
        }
    }

    // ------------------------------------------------------------------ confirmations

    /**
     * Asks before something destructive (only for data that gets deleted or replaced). Title in
     * primary, Confirm in the error colour on the left, Cancel on the right; WARN plays instead of
     * OPEN. Escape and Cancel do nothing.
     */
    public void confirmDestructive(final Player player, final Component title, final Component body, final Runnable onConfirm) {
        final Locale locale = player.locale();
        final ActionButton confirm = ActionButton.builder(render(Msg.of("ograves.common.confirm-button").color(Palette.ERROR), locale))
            .width(120)
            .action(this.callback(player, (p, response) -> onConfirm.run()))
            .build();
        this.show(player, title, List.of(DialogBody.plainMessage(render(body, locale))), List.of(), confirm, Sounds.WARN);
    }

    // ------------------------------------------------------------------ helpers

    private void show(final Player player, final Component title, final List<DialogBody> body, final List<DialogInput> inputs,
                      final ActionButton confirm, final net.kyori.adventure.sound.Sound sound) {
        final Locale locale = player.locale();
        // Cancel also goes through a callback, only so we know the dialog is closed.
        final ActionButton cancel = ActionButton.builder(render(Msg.of("ograves.common.cancel-button"), locale)).width(120)
            .action(this.callback(player, (p, response) -> Threads.forPlayer(p, () -> p.playSound(Sounds.CLICK))))
            .build();
        final Dialog dialog = Dialog.create(builder -> builder.empty()
            .base(DialogBase.builder(title(title, locale))
                .canCloseWithEscape(true)
                .pause(false)
                .body(body)
                .inputs(inputs)
                .build())
            .type(DialogType.confirmation(confirm, cancel)));
        this.open.opened(player);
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
            this.service.logger().error("Error in a dialog button for " + player.getName() + " (" + player.getUniqueId() + ")", e);
            Texts.send(player, Msg.of("ograves.common.internal-error"), Sounds.ERROR);
        }
    }

    /** Wraps a callback so it only ever runs for the player the dialog was shown to. */
    private DialogAction callback(final Player viewer, final BiConsumer<Player, DialogResponseView> action) {
        final UUID viewerId = viewer.getUniqueId();
        final DialogActionCallback callback = (final DialogResponseView response, final Audience audience) -> {
            if (audience instanceof final Player player && player.getUniqueId().equals(viewerId) && player.isOnline()) {
                this.open.answered(viewerId); // every button closes the dialog
                this.threads.onPlayer(player, () -> this.runSafely(player, () -> action.accept(player, response)));
            }
        };
        return DialogAction.customClick(callback, ONCE);
    }
}
