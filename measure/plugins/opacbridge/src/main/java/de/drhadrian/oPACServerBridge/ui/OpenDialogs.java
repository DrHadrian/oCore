package de.drhadrian.oPACServerBridge.ui;

import de.drhadrian.oPACServerBridge.Threads;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Remembers which players may still have one of our dialogs open, so they can be closed on death,
 * world change, reload and shutdown. Escape doesn't notify the server, so an entry older than the
 * dialog callbacks' lifetime is assumed closed (and never closes somebody else's dialog later).
 */
public final class OpenDialogs {

    static final long LIFETIME_MILLIS = Duration.ofMinutes(10).toMillis();

    private final Map<UUID, Long> openedAt = new ConcurrentHashMap<>(); // touched from several threads (Folia)
    private final LongSupplier clock;

    public OpenDialogs() {
        this(System::currentTimeMillis);
    }

    OpenDialogs(final LongSupplier clock) {
        this.clock = clock;
    }

    public void opened(final Player player) {
        this.openedAt.put(player.getUniqueId(), this.clock.getAsLong());
    }

    /** A button was pressed: the client closed the dialog itself. */
    public void answered(final UUID playerId) {
        this.openedAt.remove(playerId);
    }

    /** Closes our dialog for this player if one may still be open. */
    public void closeFor(final Player player) {
        final Long opened = this.openedAt.remove(player.getUniqueId());
        if (opened != null && this.clock.getAsLong() - opened < LIFETIME_MILLIS && player.isOnline()) {
            Threads.forPlayer(player, player::closeDialog); // touches the player: on their own thread (Folia)
        }
    }

    /** The player left: forget them without sending anything. */
    public void forget(final UUID playerId) {
        this.openedAt.remove(playerId);
    }

    public void closeAll() {
        for (final UUID id : List.copyOf(this.openedAt.keySet())) {
            final Player player = Bukkit.getPlayer(id);
            if (player != null) {
                this.closeFor(player);
            }
        }
        this.openedAt.clear();
    }

    public boolean isOpen(final UUID playerId) {
        return this.openedAt.containsKey(playerId);
    }
}
