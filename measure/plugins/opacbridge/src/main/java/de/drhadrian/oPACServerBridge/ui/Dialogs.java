package de.drhadrian.oPACServerBridge.ui;

import de.drhadrian.oPACServerBridge.Main;
import de.drhadrian.oPACServerBridge.Threads;
import de.drhadrian.oPACServerBridge.command.Permissions;
import de.drhadrian.oPACServerBridge.command.Reply;
import de.drhadrian.oPACServerBridge.text.Msg;
import de.drhadrian.oPACServerBridge.text.Palette;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.translation.GlobalTranslator;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.UUID;

/** Dialog helpers following the shared rules: confirm on the left, cancel on the right, Escape cancels. */
public final class Dialogs {
    private Dialogs() {
    }

    /**
     * Confirmation for a destructive action. Plays WARN on open; the confirm button plays nothing itself (the
     * action reports its own outcome sound), cancel plays CLICK. Safe from any thread: the dialog is shown on the
     * player's own thread (Folia).
     *
     * <p>Confirm comes back on any thread: the player's {@code permission} is checked again on their own thread, then
     * {@code onConfirm} runs on the global thread, which owns the claims (it must re-check everything else itself).
     */
    public static void confirmDestructive(Main plugin, Player player, Component title, Component body,
                                          String permission, Runnable onConfirm) {
        Threads.forPlayer(player, () -> {
            Dialog dialog = build(plugin, player, title, body, permission, onConfirm);
            player.playSound(Sounds.WARN);
            player.showDialog(dialog);
            plugin.openDialogs().opened(player);
        });
    }

    /** Builds the dialog in the player's language (on their thread). */
    private static Dialog build(Main plugin, Player player, Component title, Component body, String permission,
                                Runnable onConfirm) {
        UUID id = player.getUniqueId();
        var options = ClickCallback.Options.builder().uses(1).lifetime(java.time.Duration.ofMinutes(2)).build();
        Component confirmLabel = render(player, Msg.of("opacbridge.common.confirm-button").color(Palette.ERROR));
        Component cancelLabel = render(player, Msg.of("opacbridge.common.cancel-button"));
        return Dialog.create(factory -> factory.empty()
                .base(DialogBase.builder(render(player, title.color(Palette.PRIMARY).decorate(TextDecoration.BOLD)))
                        .body(List.of(DialogBody.plainMessage(render(player, body))))
                        .canCloseWithEscape(true)
                        .build())
                .type(DialogType.confirmation(
                        ActionButton.create(confirmLabel, null, 150, DialogAction.customClick(
                                (view, audience) -> confirmed(plugin, player, permission, onConfirm), options)),
                        ActionButton.create(cancelLabel, null, 150, DialogAction.customClick(
                                (view, audience) -> {
                                    plugin.openDialogs().answered(id);
                                    Threads.forPlayer(player, () -> player.playSound(Sounds.CLICK));
                                }, options)))));
    }

    /** Any thread: re-check the permission on the player's thread, then run the action on the global thread. */
    private static void confirmed(Main plugin, Player player, String permission, Runnable onConfirm) {
        plugin.openDialogs().answered(player.getUniqueId());
        plugin.threads().onPlayer(player, () -> {
            if (!Permissions.has(player, permission)) {
                Reply.error(player, "opacbridge.common.no-permission");
                return;
            }
            plugin.threads().onGlobal(onConfirm);
        });
    }

    private static Component render(Player player, Component component) {
        return GlobalTranslator.render(component, player.locale());
    }
}
