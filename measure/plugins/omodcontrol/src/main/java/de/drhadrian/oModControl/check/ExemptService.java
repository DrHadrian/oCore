package de.drhadrian.oModControl.check;

import de.drhadrian.oModControl.log.ActionLog;
import de.drhadrian.oModControl.log.Actor;
import de.drhadrian.oModControl.log.LogLine;
import de.drhadrian.oModControl.storage.ExemptionRecord;
import de.drhadrian.oModControl.storage.RecordType;
import de.drhadrian.oModControl.storage.StorageException;
import de.drhadrian.oModControl.storage.StorageManager;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.time.Instant;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * Exemptions from the mod check, for sorting out a support case: an exempt player's mods are still
 * checked and recorded, but they aren't refused until the exemption ends. Changed on the global
 * thread; every change is logged.
 */
public final class ExemptService {

    private final CheckService checks;
    private final StorageManager storage;
    private final ActionLog log;
    private final LongSupplier clock;
    private final Logger logger;

    public ExemptService(final CheckService checks, final StorageManager storage, final ActionLog log, final LongSupplier clock, final Logger logger) {
        this.checks = checks;
        this.storage = storage;
        this.log = log;
        this.clock = clock;
        this.logger = logger;
    }

    /** True when exemptions can be changed right now (the storage takes writes). */
    public boolean writable() {
        return this.storage.writable();
    }

    /** Exempts a player for {@code minutes}; replaces an earlier exemption. Null when the storage doesn't take writes. */
    public @Nullable ExemptionRecord exempt(final Actor actor, final UUID player, final String name, final int minutes, final String reason) {
        if (!this.storage.writable()) {
            return null;
        }
        final long now = this.clock.getAsLong();
        final ExemptionRecord exemption = new ExemptionRecord(player, name, now + minutes * 60_000L, actor.id(), actor.name(),
            LogLine.playerText(reason.strip()), now);
        this.checks.exemption(player, exemption);
        this.storage.table(RecordType.EXEMPTIONS).put(exemption).exceptionally(error -> {
            this.logger.error("Could not save the exemption of " + name + " (" + StorageException.reason(error) + "); it lasts until the next restart.");
            return null;
        });
        this.log.log("EXEMPT_ADDED", actor, new Actor(name, player), LogLine.details("minutes", Integer.toString(minutes), "until",
            Instant.ofEpochMilli(exemption.until()).toString(), "reason", exemption.reason().isEmpty() ? null : exemption.reason()));
        return exemption;
    }

    /** Ends a player's exemption. Returns the ended one, or null when there was none (or no writes are possible). */
    public @Nullable ExemptionRecord end(final Actor actor, final UUID player) {
        if (!this.storage.writable()) {
            return null;
        }
        final ExemptionRecord current = this.checks.exemption(player);
        if (current == null) {
            return null;
        }
        this.checks.exemption(player, null);
        this.storage.table(RecordType.EXEMPTIONS).remove(player).exceptionally(error -> {
            this.logger.error("Could not delete the exemption of " + current.name() + ": " + StorageException.reason(error));
            return null;
        });
        this.log.log("EXEMPT_REMOVED", actor, new Actor(current.name(), player), LogLine.details());
        return current;
    }
}
