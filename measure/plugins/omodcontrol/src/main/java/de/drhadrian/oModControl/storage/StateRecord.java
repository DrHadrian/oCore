package de.drhadrian.oModControl.storage;

/**
 * A setting the plugin changes itself while it runs (e.g. the rule version, the target Minecraft
 * version set by a command). Unlike config.yml these are data: they are migrated with everything
 * else.
 *
 * @param name  what it is, lower case with dots ({@code rules.version})
 * @param value its value as text
 */
public record StateRecord(String name, String value) {

    /** Longest value that is stored. */
    public static final int MAX_VALUE = 4_000;

    public StateRecord {
        if (name.isBlank() || name.length() > Field.MAX_ID) {
            throw new IllegalArgumentException("State names are 1 to " + Field.MAX_ID + " characters: " + name);
        }
        if (value.length() > MAX_VALUE) {
            throw new IllegalArgumentException("State values are at most " + MAX_VALUE + " characters: " + name);
        }
    }
}
