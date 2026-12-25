package de.drhadrian.oStats.stats;

import de.drhadrian.oStats.command.KnownPlayer;
import de.drhadrian.oStats.storage.PlayerRecord;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Every player oStats has data about, by UUID and by name (case-insensitive), for player arguments
 * and their suggestions. When two players have used the same name, the one seen last wins.
 * Thread-safe: command suggestions may be computed off the game threads.
 */
public final class KnownPlayers {

    private final Map<UUID, String> names = new HashMap<>();
    private final Map<String, UUID> byName = new HashMap<>();
    /** Players updated or removed since {@link #startLoading()}; null when no load runs. */
    private @Nullable Set<UUID> changedWhileLoading;

    public synchronized void replaceAll(final Collection<PlayerRecord> records) {
        this.names.clear();
        this.byName.clear();
        this.changedWhileLoading = null;
        records.stream()
            .sorted(java.util.Comparator.comparingLong(PlayerRecord::lastSeen))
            .forEach(r -> this.put(r.id(), r.name()));
    }

    /**
     * Forgets everyone (another storage was opened); {@link #finishLoading} then adds what was read
     * from the new one. Players updated or removed in between keep what they got then: their write
     * may have been queued after the read. Returns the token for {@link #finishLoading}.
     */
    public synchronized Set<UUID> startLoading() {
        this.names.clear();
        this.byName.clear();
        final Set<UUID> token = new HashSet<>();
        this.changedWhileLoading = token;
        return token;
    }

    /** Adds what was read since {@link #startLoading()}; does nothing if another load or {@link #replaceAll} came in between. */
    public synchronized void finishLoading(final Set<UUID> token, final Collection<PlayerRecord> records) {
        if (this.changedWhileLoading != token) {
            return;
        }
        this.changedWhileLoading = null;
        records.stream()
            .filter(r -> !token.contains(r.id()))
            .sorted(java.util.Comparator.comparingLong(PlayerRecord::lastSeen))
            .forEach(r -> {
                final UUID holder = this.byName.get(lower(r.name()));
                if (holder != null && token.contains(holder)) {
                    this.names.put(r.id(), r.name()); // the name belongs to who was seen with it just now
                } else {
                    this.put(r.id(), r.name());
                }
            });
    }

    /** The player is called {@code name} now. */
    public synchronized void update(final UUID id, final String name) {
        if (this.changedWhileLoading != null) {
            this.changedWhileLoading.add(id);
        }
        this.put(id, name);
    }

    private void put(final UUID id, final String name) {
        final String old = this.names.put(id, name);
        if (old != null && id.equals(this.byName.get(lower(old)))) {
            this.byName.remove(lower(old));
        }
        this.byName.put(lower(name), id);
    }

    /** The player was removed: their name isn't suggested any more. */
    public synchronized void remove(final UUID id) {
        if (this.changedWhileLoading != null) {
            this.changedWhileLoading.add(id);
        }
        final String old = this.names.remove(id);
        if (old != null && id.equals(this.byName.get(lower(old)))) {
            this.byName.remove(lower(old));
        }
    }

    public synchronized Optional<KnownPlayer> byName(final String name) {
        final UUID id = this.byName.get(lower(name));
        return id == null ? Optional.empty() : Optional.of(new KnownPlayer(id, this.names.get(id)));
    }

    public synchronized Optional<String> name(final UUID id) {
        return Optional.ofNullable(this.names.get(id));
    }

    public synchronized List<String> names() {
        return List.copyOf(this.names.values());
    }

    public synchronized int size() {
        return this.names.size();
    }

    private static String lower(final String name) {
        return name.toLowerCase(Locale.ROOT);
    }
}
