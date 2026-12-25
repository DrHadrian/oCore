package de.drhadrian.oModControl.storage;

import java.util.UUID;

/**
 * A player was seen with a mod or pack. Used for the approval queue (how many players use
 * something nobody decided on yet) and for trusting client bundles by consensus.
 *
 * @param subject    {@code file:<sha512>}, or {@code mod:<mod id>} for mods without a file of their own
 * @param player     the player
 * @param playerName their name when last seen
 * @param kind       {@code mod}, {@code resource_pack} or {@code shader_pack}
 * @param modId      the reported mod id (or pack name)
 * @param version    the reported version
 * @param fileName   the reported file name
 * @param first      first seen (epoch ms)
 * @param last       last seen (epoch ms)
 */
public record SightingRecord(String subject, UUID player, String playerName, String kind, String modId, String version, String fileName,
                             long first, long last) {

    public static final int MAX_TEXT = 128;

    public SightingRecord {
        modId = cut(modId);
        version = cut(version);
        fileName = cut(fileName);
    }

    private static String cut(final String text) {
        return text.length() > MAX_TEXT ? text.substring(0, MAX_TEXT) : text;
    }
}
