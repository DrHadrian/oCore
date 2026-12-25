package de.drhadrian.oPACServerBridge.storage;

import de.drhadrian.oPACServerBridge.Main;
import de.drhadrian.oPACServerBridge.claims.ChangeSet;
import de.drhadrian.oPACServerBridge.claims.ClaimStore;
import de.drhadrian.oPACServerBridge.log.ClaimLog;
import de.drhadrian.oPACServerBridge.log.HistoryEntry;
import de.drhadrian.oPACServerBridge.command.Reply;
import de.drhadrian.oPACServerBridge.text.Msg;
import de.drhadrian.oPACServerBridge.text.Palette;
import de.drhadrian.oPACServerBridge.ui.Dialogs;
import de.drhadrian.oPACServerBridge.ui.Sounds;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Orchestrates {@code storage migrate} and {@code storage switch}. While a migration or switch runs, claims are
 * frozen (requests are refused with a "busy" note) so the copied data cannot change underneath.
 *
 * <p>Threads: called on the global thread (which owns the claims); database and file work runs async and its
 * result comes back to the global thread.
 */
public final class StorageService {
    private final Main plugin;
    private final AtomicBoolean running = new AtomicBoolean();

    public StorageService(Main plugin) {
        this.plugin = plugin;
    }

    public boolean isRunning() {
        return running.get();
    }

    // ------------------------------------------------------------------ migrate

    /** Copies all claims from one storage type to another; the active storage is never overwritten. */
    public void migrate(CommandSender sender, String from, String to, boolean confirmed) {
        if (from.equals(to)) {
            Reply.error(sender, "opacbridge.storage.same-type");
            return;
        }
        if (to.equals(plugin.backend().type())) {
            Reply.error(sender, "opacbridge.storage.to-active");
            return;
        }
        ClaimBackend target;
        ClaimBackend source = null;
        try {
            target = create(to);
        } catch (IllegalArgumentException e) {
            Reply.error(sender, "opacbridge.storage.not-configured", Argument.string("type", StorageConfig.displayName(to)));
            return;
        }
        if (!from.equals(plugin.backend().type())) {
            try {
                source = create(from);
            } catch (IllegalArgumentException e) {
                target.close();
                Reply.error(sender, "opacbridge.storage.not-configured", Argument.string("type", StorageConfig.displayName(from)));
                return;
            }
        }
        if (!running.compareAndSet(false, true)) {
            target.close();
            Reply.error(sender, "opacbridge.storage.already-running");
            return;
        }
        ClaimBackend finalTarget = target;
        ClaimBackend finalSource = source;
        String activeType = plugin.backend().type();
        plugin.threads().async().execute(() -> {
            int existing;
            try {
                existing = StorageMigrator.countClaims(finalTarget, plugin.getSLF4JLogger()::warn);
            } catch (IOException | RuntimeException e) {
                finish(sender, finalTarget, finalSource, failed(e, activeType), false);
                return;
            }
            int count = existing;
            plugin.threads().global().execute(() -> afterCount(sender, from, to, confirmed, count,
                    finalTarget, finalSource));
        });
    }

    private void afterCount(CommandSender sender, String from, String to, boolean confirmed, int existing,
                            ClaimBackend target, ClaimBackend source) {
        if (existing > 0 && !confirmed) {
            running.set(false);
            target.close();
            if (source != null) {
                source.close();
            }
            Component fromName = Component.text(StorageConfig.displayName(from));
            Component toName = Component.text(StorageConfig.displayName(to));
            if (sender instanceof Player player) {
                Dialogs.confirmDestructive(plugin, player, Msg.of("opacbridge.storage.confirm-title"),
                        Msg.of("opacbridge.storage.confirm-body", Argument.component("to", toName),
                                Argument.string("count", Integer.toString(existing)), Argument.component("from", fromName)),
                        de.drhadrian.oPACServerBridge.command.Permissions.STORAGE,
                        () -> migrate(sender, from, to, true)); // global thread: everything is checked again
            } else {
                Reply.warn(sender, "opacbridge.storage.confirm-console", Argument.component("to", toName),
                        Argument.string("count", Integer.toString(existing)),
                        Argument.component("command", Component.text("/claims storage migrate " + from + " " + to + " confirm",
                                Palette.PRIMARY)));
            }
            return;
        }

        // Freeze claims, flush what is pending and snapshot the live state on the global thread.
        plugin.setFrozen(true);
        plugin.openDialogs().closeAll();
        plugin.flushFailedChanges();
        ChangeSet snapshot = source == null ? plugin.store().fullChangeSet() : null;
        ClaimBackend active = plugin.backend();
        String activeType = active.type();
        String actor = ClaimLog.actorName(sender);
        java.util.UUID actorId = ClaimLog.actorId(sender);
        Reply.plain(sender, "opacbridge.storage.started", Argument.string("from", StorageConfig.displayName(from)),
                Argument.string("to", StorageConfig.displayName(to)));
        plugin.threads().async().execute(() -> {
            Component result;
            boolean success = false;
            try {
                ChangeSet data = snapshot != null ? snapshot
                        : StorageMigrator.read(source, plugin.getSLF4JLogger()::warn);
                // the claim history goes along (from the active storage when copying the claims in use)
                List<HistoryEntry> history = (source != null ? source : active).allHistory();
                StorageMigrator.Result migrated = StorageMigrator.migrate(data, history, target,
                        plugin.getSLF4JLogger()::warn);
                plugin.getSLF4JLogger().info("Storage migration {} -> {} finished: {} claims, {} owners and {} history "
                        + "entries copied and verified. Old target data: {}.", StorageConfig.displayName(from),
                        StorageConfig.displayName(to), migrated.claims(), migrated.owners(), migrated.history(),
                        migrated.backup());
                result = Msg.of("opacbridge.storage.finished",
                        Argument.string("count", Integer.toString(migrated.claims())),
                        Argument.component("switch", switchButton(to)));
                success = true;
                plugin.claimLog().record(ClaimLog.simple(HistoryEntry.STORAGE_MIGRATED, actor, actorId, null, null,
                        from + " -> " + to + ", " + migrated.claims() + " claims, " + migrated.history()
                                + " history entries"));
            } catch (IOException | RuntimeException e) {
                result = failed(e, activeType);
            }
            finish(sender, target, source, result, success);
        });
    }

    /** @param activeType the storage that stays in use (read on the global thread before going async) */
    private Component failed(Exception e, String activeType) {
        plugin.getSLF4JLogger().error("Storage migration failed", e);
        String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        return Msg.of("opacbridge.storage.failed", Argument.string("reason", reason),
                Argument.string("from", StorageConfig.displayName(activeType)));
    }

    /** Async: closes the backends there, then unfreezes on the global thread. */
    private void finish(CommandSender sender, ClaimBackend target, ClaimBackend source, Component message,
                        boolean success) {
        target.close();
        if (source != null) {
            source.close();
        }
        plugin.threads().global().execute(() -> {
            plugin.setFrozen(false);
            running.set(false);
            Reply.send(sender, message, success ? Sounds.SUCCESS : Sounds.ERROR);
        });
    }

    private Component switchButton(String to) {
        String command = "/claims storage switch " + to;
        return Component.translatable("opacbridge.storage.switch-now", Argument.string("to", StorageConfig.displayName(to)))
                .color(Palette.PRIMARY)
                .clickEvent(ClickEvent.runCommand(command))
                .hoverEvent(HoverEvent.showText(Msg.of("opacbridge.storage.click-to-switch")));
    }

    // ------------------------------------------------------------------ switch

    /**
     * Makes {@code type} the active storage, but only if it holds exactly the claims in use (so nothing is lost
     * or resurrected). Rewrites {@code storage.type} in config.yml.
     */
    public void switchTo(CommandSender sender, String type) {
        if (type.equals(plugin.backend().type())) {
            Reply.error(sender, "opacbridge.storage.same-type");
            return;
        }
        ClaimBackend next;
        try {
            next = create(type);
        } catch (IllegalArgumentException e) {
            Reply.error(sender, "opacbridge.storage.not-configured", Argument.string("type", StorageConfig.displayName(type)));
            return;
        }
        if (!running.compareAndSet(false, true)) {
            next.close();
            Reply.error(sender, "opacbridge.storage.already-running");
            return;
        }
        plugin.setFrozen(true);
        plugin.openDialogs().closeAll();
        plugin.flushFailedChanges();
        ChangeSet pending = plugin.store().drainChanges();
        ChangeSet current = plugin.store().fullChangeSet();
        ClaimBackend old = plugin.backend();
        List<HistoryEntry> pendingHistory = plugin.claimLog().drain();
        String actor = ClaimLog.actorName(sender);
        java.util.UUID actorId = ClaimLog.actorId(sender);
        plugin.threads().async().execute(() -> {
            Component message;
            boolean ok = false;
            boolean restore = false;
            boolean historyWritten = false;
            try {
                // A save that started before the freeze may still be writing older changes: let it finish first,
                // so it cannot overwrite the newer pending ones.
                plugin.awaitWrite();
                old.save(pending);
                old.appendHistory(pendingHistory);
                historyWritten = true;
                ClaimStore scratch = new ClaimStore();
                next.load(scratch, plugin.getSLF4JLogger()::warn);
                if (StorageMigrator.checksum(scratch.fullChangeSet()).equals(StorageMigrator.checksum(current))) {
                    // the claims match: bring the history up to date too (it may have grown since the migration)
                    List<HistoryEntry> history = old.allHistory();
                    next.replaceHistory(history);
                    int copied = next.allHistory().size();
                    if (copied != history.size()) {
                        throw new IOException("the claim history could not be copied (" + copied + " of "
                                + history.size() + " entries)");
                    }
                    ok = true;
                    message = Msg.of("opacbridge.storage.switched", Argument.string("type", StorageConfig.displayName(type)));
                    plugin.claimLog().record(ClaimLog.simple(HistoryEntry.STORAGE_SWITCHED, actor, actorId, null,
                            null, old.type() + " -> " + type));
                } else {
                    message = Msg.of("opacbridge.storage.differs", Argument.string("type", StorageConfig.displayName(type)),
                            Argument.component("command", Component.text("/claims storage migrate "
                                    + old.type() + " " + type, Palette.PRIMARY)));
                }
            } catch (IOException | RuntimeException e) {
                plugin.getSLF4JLogger().error("Storage switch failed", e);
                message = Msg.of("opacbridge.storage.failed", Argument.string("reason",
                        String.valueOf(e.getMessage())), Argument.string("from", StorageConfig.displayName(old.type())));
                restore = true;
            }
            boolean success = ok;
            boolean putBack = restore;
            boolean historyBack = !historyWritten;
            Component result = message;
            if (historyBack) {
                plugin.claimLog().requeue(pendingHistory); // not written anywhere yet: keep it for the next save
            }
            plugin.threads().global().execute(() -> {
                if (putBack) {
                    plugin.restoreChanges(pending); // the claim store belongs to the global thread
                }
                if (success) {
                    plugin.adoptBackend(next, type);
                } else {
                    next.close();
                }
                plugin.setFrozen(false);
                running.set(false);
                Reply.send(sender, result, success ? Sounds.SUCCESS
                        : Sounds.ERROR);
            });
        });
    }

    private ClaimBackend create(String type) {
        return Backends.create(type, plugin.config().storage(), plugin.getDataFolder().toPath(),
                plugin.getClass().getClassLoader());
    }

    /** Rewrites {@code type:} inside the {@code storage:} section of config.yml, keeping all comments. */
    public static void writeStorageType(Path configFile, String type) throws IOException {
        String text = Files.readString(configFile);
        java.util.regex.Matcher section = java.util.regex.Pattern.compile("(?m)^storage:\\s*$").matcher(text);
        if (!section.find()) {
            throw new IOException("config.yml has no storage section");
        }
        java.util.regex.Matcher line = java.util.regex.Pattern.compile("(?m)^([ \\t]+type:[ \\t]*)\\S+")
                .matcher(text);
        if (!line.find(section.end())) {
            throw new IOException("config.yml has no storage.type entry");
        }
        String updated = text.substring(0, line.start()) + line.group(1) + type + text.substring(line.end());
        Files.writeString(configFile, updated);
    }
}
