package de.drhadrian.oModControl.storage;

import java.util.UUID;

/**
 * One stored field of a {@link RecordType}. Every backend stores every field, so a migration never
 * loses information; the kind decides the column type (SQL) and how a YAML value is read back.
 *
 * @param name     column name in SQL and key in YAML (lower case, {@code _} between words)
 * @param kind     what kind of value it holds
 * @param nullable whether the field may be empty
 */
public record Field(String name, Kind kind, boolean nullable) {

    /** Longest text an {@link Kind#ID} field may hold (fits a MySQL utf8mb4 index). */
    public static final int MAX_ID = 191;

    public enum Kind {
        /** Short text that can be (part of) a key: ids, hashes, names. At most {@link #MAX_ID} characters. */
        ID(String.class),
        /** Longer text (lists, change logs, reasons). */
        TEXT(String.class),
        UUID(java.util.UUID.class),
        LONG(Long.class),
        INT(Integer.class),
        BOOL(Boolean.class);

        private final Class<?> javaType;

        Kind(final Class<?> javaType) {
            this.javaType = javaType;
        }

        /** The Java type values of this kind have. */
        public Class<?> javaType() {
            return this.javaType;
        }
    }

    public Field {
        if (!name.matches("[a-z][a-z0-9_]*")) {
            throw new IllegalArgumentException("Field names are lower case with _: " + name);
        }
    }

    public static Field id(final String name) {
        return new Field(name, Kind.ID, false);
    }

    public static Field text(final String name) {
        return new Field(name, Kind.TEXT, false);
    }

    public static Field uuid(final String name) {
        return new Field(name, Kind.UUID, false);
    }

    public static Field number(final String name) {
        return new Field(name, Kind.LONG, false);
    }

    public static Field integer(final String name) {
        return new Field(name, Kind.INT, false);
    }

    public static Field bool(final String name) {
        return new Field(name, Kind.BOOL, false);
    }

    /** The same field, allowed to be empty. */
    public Field optional() {
        return new Field(this.name, this.kind, true);
    }

    /**
     * Converts a value read from a backend (YAML numbers come back as Integer or Long, UUIDs and ids
     * as text) to this field's Java type. Throws when it can't be read as one.
     */
    public Object convert(final Object value) {
        return switch (this.kind) {
            case ID, TEXT -> {
                if (value instanceof final String text) {
                    yield text;
                }
                if (value instanceof Number || value instanceof Boolean) {
                    yield value.toString(); // YAML reads 12345 or true unquoted
                }
                throw new IllegalArgumentException(this.name + " is not text: " + value);
            }
            case UUID -> value instanceof final UUID id ? id : UUID.fromString(value.toString());
            case LONG -> value instanceof final Number n ? Long.valueOf(n.longValue()) : Long.valueOf(Long.parseLong(value.toString().trim()));
            case INT -> {
                final long number = value instanceof final Number n ? n.longValue() : Long.parseLong(value.toString().trim());
                if (number < Integer.MIN_VALUE || number > Integer.MAX_VALUE) {
                    throw new IllegalArgumentException(this.name + " is out of range: " + value);
                }
                yield Integer.valueOf((int) number);
            }
            case BOOL -> {
                if (value instanceof final Boolean b) {
                    yield b;
                }
                if (value instanceof final Number n) {
                    yield Boolean.valueOf(n.longValue() != 0); // SQL stores 0/1
                }
                final String text = value.toString().trim();
                if (text.equalsIgnoreCase("true")) {
                    yield Boolean.TRUE;
                }
                if (text.equalsIgnoreCase("false")) {
                    yield Boolean.FALSE;
                }
                throw new IllegalArgumentException(this.name + " is not true or false: " + value);
            }
        };
    }
}
