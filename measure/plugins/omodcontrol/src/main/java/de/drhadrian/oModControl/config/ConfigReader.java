package de.drhadrian.oModControl.config;

import org.bukkit.configuration.ConfigurationSection;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * Reads config values with validation. A missing key silently uses the default; a value of the
 * wrong type or outside the allowed range logs a warning naming the key, the bad value and the
 * default that is used instead, and is remembered in {@link #problems()} for the status check.
 */
public final class ConfigReader {

    private final ConfigurationSection config;
    private final Logger logger;
    private final String file;
    private final List<ConfigProblem> problems = new ArrayList<>();

    public ConfigReader(final ConfigurationSection config, final Logger logger, final String file) {
        this.config = config;
        this.logger = logger;
        this.file = file;
    }

    /** Problems found so far, in reading order. */
    public List<ConfigProblem> problems() {
        return List.copyOf(this.problems);
    }

    /** Records a problem found by the caller (for checks that don't fit the typed readers). */
    public void problem(final String key, final Object value, final String expected, final Object def) {
        final ConfigProblem problem = ConfigProblem.invalid(this.file, key, value, expected, def);
        this.problems.add(problem);
        this.logger.warn(problem.message());
    }

    public boolean bool(final String key, final boolean def) {
        final Object raw = this.config.get(key);
        if (raw == null) {
            return def;
        }
        if (raw instanceof Boolean b) {
            return b;
        }
        this.problem(key, raw, "true or false", def);
        return def;
    }

    public int integer(final String key, final int def, final int min, final int max) {
        return this.integer(key, def, v -> v >= min && v <= max, "a whole number from " + min + " to " + max);
    }

    public int integer(final String key, final int def, final Predicate<Integer> valid, final String expected) {
        final Object raw = this.config.get(key);
        if (raw == null) {
            return def;
        }
        if ((raw instanceof Integer || raw instanceof Long || raw instanceof Short || raw instanceof Byte)) {
            final long value = ((Number) raw).longValue();
            if (value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE && valid.test((int) value)) {
                return (int) value;
            }
        }
        this.problem(key, raw, expected, def);
        return def;
    }

    public double decimal(final String key, final double def, final double min, final double max) {
        final Object raw = this.config.get(key);
        if (raw == null) {
            return def;
        }
        if (raw instanceof Number n) {
            final double value = n.doubleValue();
            if (Double.isFinite(value) && value >= min && value <= max) {
                return value;
            }
        }
        this.problem(key, raw, "a number from " + min + " to " + max, def);
        return def;
    }

    /** The value as it is in the file (null when missing), for settings that are checked by the caller. */
    public @Nullable Object raw(final String key) {
        return this.config.get(key);
    }

    /** A string; numbers and booleans are accepted as their text, lists and sections are not. */
    public String string(final String key, final String def) {
        final Object raw = this.config.get(key);
        if (raw == null) {
            return def;
        }
        if (raw instanceof String || raw instanceof Number || raw instanceof Boolean) {
            return String.valueOf(raw);
        }
        this.problem(key, raw, "text", "'" + def + "'");
        return def;
    }

    /** A list of strings; a single string counts as a one-element list. */
    public List<String> stringList(final String key, final List<String> def) {
        final Object raw = this.config.get(key);
        if (raw == null) {
            return def;
        }
        if (raw instanceof String s) {
            return List.of(s);
        }
        if (raw instanceof List<?> list) {
            final List<String> out = new ArrayList<>();
            for (final Object entry : list) {
                if (entry instanceof String || entry instanceof Number) {
                    out.add(String.valueOf(entry));
                } else {
                    this.problem(key, entry, "a list of names", "(entry skipped)");
                }
            }
            return out;
        }
        this.problem(key, raw, "a list of names", def);
        return def;
    }
}
