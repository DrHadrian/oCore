package de.drhadrian.oModControl.protocol;

import org.jspecify.annotations.Nullable;

import java.util.HexFormat;
import java.util.Locale;

/**
 * One thing a client reports: a loaded mod, an active resource pack or an active shader pack.
 *
 * @param kind     what it is
 * @param id       mod id (Fabric) or the pack's file name
 * @param version  the mod's version as it declares it, or "" for packs
 * @param fileName the jar or pack file name, or "" for mods without a file of their own
 * @param sha512   lower-case hex SHA-512 of the file (128 characters), or null for mods without a
 *                 file of their own (built in, or nested in another mod's jar)
 * @param parent   for a mod nested in another mod's jar: that mod's id, otherwise ""
 */
public record Entry(Kind kind, String id, String version, String fileName, @Nullable String sha512, String parent) {

    public enum Kind {
        MOD, RESOURCE_PACK, SHADER_PACK;

        static Kind of(final int code) throws ProtocolException {
            final Kind[] all = values();
            if (code < 0 || code >= all.length) {
                throw new ProtocolException("unknown entry kind " + code);
            }
            return all[code];
        }
    }

    /** Length of a SHA-512 in bytes. */
    public static final int HASH_BYTES = 64;

    public Entry {
        if (sha512 != null) {
            sha512 = sha512.toLowerCase(Locale.ROOT);
            if (!sha512.matches("[0-9a-f]{128}")) {
                throw new IllegalArgumentException("not a SHA-512: " + sha512);
            }
        }
    }

    /** The hash as bytes, or null. */
    public byte @Nullable [] hashBytes() {
        return this.sha512 == null ? null : HexFormat.of().parseHex(this.sha512);
    }

    /** True for a mod that came inside another mod's jar (its parent's hash covers it). */
    public boolean nested() {
        return !this.parent.isEmpty();
    }
}
