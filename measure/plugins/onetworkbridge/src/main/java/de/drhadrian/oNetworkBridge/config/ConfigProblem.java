package de.drhadrian.oNetworkBridge.config;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;

/**
 * Something wrong in config.yml, kept for the config health check. {@link #message()} is the
 * English log line; {@link #describe()} is the short form shown in {@code /bridge status}.
 */
public record ConfigProblem(Kind kind, String file, String key, String value, String expected, String fallback) {

    public enum Kind {
        /** A value of the wrong type or out of range; the default is used. */
        INVALID,
        /** A setting this version doesn't know (often a typo); it is ignored. */
        UNKNOWN,
        /** The whole file can't be parsed; every setting uses its default. */
        UNREADABLE,
        /** The file is from a newer plugin version; settings it doesn't know are ignored. */
        NEWER
    }

    public static ConfigProblem invalid(final String file, final String key, final Object value, final String expected, final Object fallback) {
        return new ConfigProblem(Kind.INVALID, file, key, String.valueOf(value), expected, String.valueOf(fallback));
    }

    public static ConfigProblem unknown(final String file, final String key) {
        return new ConfigProblem(Kind.UNKNOWN, file, key, "", "", "");
    }

    public static ConfigProblem unreadable(final String file, final String reason) {
        return new ConfigProblem(Kind.UNREADABLE, file, "", reason, "", "");
    }

    public static ConfigProblem newer(final String file, final int found, final int supported) {
        return new ConfigProblem(Kind.NEWER, file, ConfigFile.VERSION_KEY, String.valueOf(found), String.valueOf(supported), "");
    }

    /** The English log line. */
    public String message() {
        return switch (this.kind) {
            case INVALID -> this.file + ": " + this.key + " is '" + this.value + "', but must be " + this.expected
                + ". Using the default " + this.fallback + ".";
            case UNKNOWN -> this.file + ": " + this.key + " is not a setting of this version and is ignored (a typo?).";
            case UNREADABLE -> this.file + " can't be read (" + this.value + "). Every setting uses its default until the file "
                + "is fixed and the plugin is reloaded; the file was not changed.";
            case NEWER -> this.file + " is from a newer version of the plugin (" + ConfigFile.VERSION_KEY + " " + this.value
                + ", this version knows up to " + this.expected + "). Settings this version doesn't know are ignored.";
        };
    }

    /** Short form for the status line, e.g. "limits.max-price = -5, using 64". Uncoloured, so it takes the line's colour. */
    public Component describe() {
        return switch (this.kind) {
            case INVALID -> Component.translatable("onetworkbridge.status.config-invalid", Argument.string("setting", this.key),
                Argument.string("value", this.value), Argument.string("default", this.fallback));
            case UNKNOWN -> Component.translatable("onetworkbridge.status.config-unknown", Argument.string("setting", this.key));
            case UNREADABLE -> Component.translatable("onetworkbridge.status.config-unreadable", Argument.string("file", this.file));
            case NEWER -> Component.translatable("onetworkbridge.status.config-newer", Argument.string("version", this.value));
        };
    }

    @Override
    public String toString() {
        return this.message();
    }
}
