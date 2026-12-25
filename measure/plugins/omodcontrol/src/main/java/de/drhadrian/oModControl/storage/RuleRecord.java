package de.drhadrian.oModControl.storage;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * A staff decision about a mod or pack.
 *
 * @param subject      what it is about: {@code project:<modrinth id>} (every file of a Modrinth
 *                     project), {@code file:<sha512>} (one exact file) or {@code mod:<mod id>} (a mod
 *                     id, for files that aren't on Modrinth and mods inside other jars)
 * @param name         name shown to staff and players
 * @param decision     {@code required}, {@code recommended}, {@code allowed} or {@code blocked}
 * @param minVersion   Modrinth version id of the oldest allowed version, or null
 * @param minPublished when that version was published (epoch ms), 0 without a minimum
 * @param graceUntil   until when older versions are still let in (epoch ms), 0 for none
 * @param by           who decided (null for the console or the plugin itself)
 * @param byName       their name ({@code #oModControl} for the plugin, {@code CONSOLE})
 * @param changed      when (epoch ms)
 */
public record RuleRecord(String subject, String name, String decision, @Nullable String minVersion, long minPublished, long graceUntil,
                         @Nullable UUID by, String byName, long changed) {

    public static final String PROJECT = "project:";
    public static final String FILE = "file:";
    public static final String MOD = "mod:";
    /** Longest name that is stored (longer names are cut). */
    public static final int MAX_NAME = 128;

    public RuleRecord {
        if (!(subject.startsWith(PROJECT) || subject.startsWith(FILE) || subject.startsWith(MOD)) || subject.indexOf(':') == subject.length() - 1) {
            throw new IllegalArgumentException("not a rule subject: " + subject);
        }
        if (name.length() > MAX_NAME) {
            name = name.substring(0, MAX_NAME);
        }
    }

    /** The subject without its prefix (project id, hash or mod id). */
    public String target() {
        return this.subject.substring(this.subject.indexOf(':') + 1);
    }
}
