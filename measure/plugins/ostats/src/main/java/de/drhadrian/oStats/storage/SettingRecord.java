package de.drhadrian.oStats.storage;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * One personal setting of a player, e.g. {@code distance-unit} = {@code blocks}. Settings are plain
 * text so new ones (privacy switches, website settings) need no schema change.
 *
 * @param name  lowercase letters, digits, {@code .} and {@code -}, at most 64 characters
 * @param value at most {@value #MAX_VALUE} characters
 */
public record SettingRecord(UUID player, String name, String value) {

    public static final int MAX_VALUE = 255;
    private static final Pattern NAME = Pattern.compile("[a-z0-9.-]{1,64}");

    public SettingRecord {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("invalid setting name '" + name + "'");
        }
        if (value == null || value.length() > MAX_VALUE) {
            throw new IllegalArgumentException("invalid value for setting " + name);
        }
    }
}
