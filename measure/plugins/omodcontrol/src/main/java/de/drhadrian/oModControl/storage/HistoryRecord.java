package de.drhadrian.oModControl.storage;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * One logged action, for {@code /mods history}.
 *
 * @param id         unique id of the entry
 * @param at         when (epoch ms)
 * @param action     what, upper case with underscores ({@code RULE_SET})
 * @param actorName  who did it: a player's name, or {@code #oModControl} when no player was behind it
 * @param actorId    the player's UUID, or null for {@code #oModControl}
 * @param targetName whom it was about (a player), or ""
 * @param targetId   their UUID, or null
 * @param details    the rest, as {@code key=value} pairs in the log line format
 */
public record HistoryRecord(UUID id, long at, String action, String actorName, @Nullable UUID actorId, String targetName,
                            @Nullable UUID targetId, String details) {

    /** Longest details text that is stored. */
    public static final int MAX_DETAILS = 2_000;

    public HistoryRecord {
        if (details.length() > MAX_DETAILS) {
            details = details.substring(0, MAX_DETAILS);
        }
    }
}
