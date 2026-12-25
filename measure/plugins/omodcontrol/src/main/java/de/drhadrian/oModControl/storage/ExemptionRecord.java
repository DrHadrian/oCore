package de.drhadrian.oModControl.storage;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * A player who may join without the mod check refusing them, until a time.
 *
 * @param player  the player
 * @param name    their name
 * @param until   until when (epoch ms)
 * @param by      who gave it (null for the console)
 * @param byName  their name ({@code #oModControl} for the console)
 * @param reason  why (player-written, at most {@value #MAX_REASON} characters), or ""
 * @param created when it was given (epoch ms)
 */
public record ExemptionRecord(UUID player, String name, long until, @Nullable UUID by, String byName, String reason, long created) {

    public static final int MAX_REASON = 100;

    public ExemptionRecord {
        if (reason.length() > MAX_REASON) {
            reason = reason.substring(0, MAX_REASON);
        }
    }

    public boolean active(final long now) {
        return this.until > now;
    }
}
