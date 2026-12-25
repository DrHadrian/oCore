package de.drhadrian.oGraves.config;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * Keeps an admin's config.yml up to date without losing their values or comments.
 *
 * <ul>
 *   <li>A missing file is created from the bundled one.</li>
 *   <li>A file with an older {@value #VERSION_KEY} (or none) is backed up to {@code backups/} and
 *       migrated step by step.</li>
 *   <li>Settings missing from the file are added with their bundled default and comment.</li>
 *   <li>Settings this version doesn't know are reported (often a typo) but left in the file.</li>
 *   <li>A file that can't be parsed is never written: the plugin runs on the defaults and says so.</li>
 * </ul>
 * Every change is written atomically (temp file, then move).
 */
public final class ConfigFile {

    /** The layout version of the bundled config.yml. Raise it with every change that needs a migration step. */
    public static final int CURRENT_VERSION = 2;
    public static final String VERSION_KEY = "config-version";
    private static final String NAME = "config.yml";
    /** Free-form driver options; their names are not settings of the plugin. */
    private static final String FREE_FORM = "storage.mysql.properties";
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    /** What {@link #update} did. {@code problems} are also logged as warnings. */
    public record Result(boolean readable, List<ConfigProblem> problems, List<String> added, @Nullable String backup) {

        public Result {
            problems = List.copyOf(problems);
            added = List.copyOf(added);
        }
    }

    private final File file;
    private final String bundled;
    private final Logger logger;

    /**
     * @param file    the admin's config.yml
     * @param bundled the text of the config.yml shipped in the jar
     */
    public ConfigFile(final File file, final String bundled, final Logger logger) {
        this.file = file;
        this.bundled = bundled;
        this.logger = logger;
    }

    /** Creates, migrates and completes the file as described in the class comment. */
    public Result update() {
        final List<ConfigProblem> problems = new ArrayList<>();
        final YamlConfiguration defaults = parse(this.bundled);
        if (!this.file.exists()) {
            try {
                Files.createDirectories(this.file.toPath().getParent());
                writeAtomically(this.file.toPath(), this.bundled);
                return new Result(true, problems, List.of(), null);
            } catch (final IOException e) {
                this.logger.error("Could not create " + NAME + ", using the defaults", e);
                return new Result(false, List.of(this.problem(problems, ConfigProblem.unreadable(NAME, "it can't be created"))), List.of(), null);
            }
        }

        final YamlConfiguration yaml = new YamlConfiguration();
        yaml.options().width(4096);
        try {
            yaml.loadFromString(Files.readString(this.file.toPath(), StandardCharsets.UTF_8));
        } catch (final IOException | InvalidConfigurationException e) {
            this.problem(problems, ConfigProblem.unreadable(NAME, firstLine(e.getMessage())));
            return new Result(false, problems, List.of(), null);
        }

        boolean changed = false;
        String backup = null;
        final Object rawVersion = yaml.get(VERSION_KEY);
        int version = CURRENT_VERSION;
        if (rawVersion == null) {
            version = 0;
        } else if (rawVersion instanceof Integer number && number >= 1) {
            version = number;
        } else {
            this.problem(problems, ConfigProblem.invalid(NAME, VERSION_KEY, rawVersion, "a whole number of 1 or more", CURRENT_VERSION));
        }
        if (version > CURRENT_VERSION) {
            this.problem(problems, ConfigProblem.newer(NAME, version, CURRENT_VERSION));
        } else if (version < CURRENT_VERSION) {
            try {
                backup = this.backup();
            } catch (final IOException e) {
                // Without a backup nothing is migrated: the old settings keep working where they still can.
                this.logger.error("Could not back up " + NAME + " before updating it from " + VERSION_KEY + " " + version
                    + "; it was left unchanged", e);
                this.problem(problems, ConfigProblem.invalid(NAME, VERSION_KEY, version, String.valueOf(CURRENT_VERSION), "(not migrated, no backup)"));
                return new Result(true, problems, List.of(), null);
            }
            for (int step = version; step < CURRENT_VERSION; step++) {
                this.migrate(step, yaml, defaults);
            }
            yaml.set(VERSION_KEY, CURRENT_VERSION);
            copyComments(defaults, yaml, VERSION_KEY);
            changed = true;
            this.logger.info("Updated " + NAME + " from " + VERSION_KEY + " " + version + " to " + CURRENT_VERSION
                + ". The old file is saved as " + backup + ".");
        }

        final List<String> added = new ArrayList<>();
        for (final String key : defaults.getKeys(true)) {
            final boolean leaf = !defaults.isConfigurationSection(key) || defaults.getConfigurationSection(key).getKeys(false).isEmpty();
            if (leaf && !yaml.contains(key, true) && !hasScalarParent(yaml, key)) {
                final Object value = defaults.get(key);
                if (value instanceof ConfigurationSection) {
                    yaml.createSection(key);
                } else {
                    yaml.set(key, value);
                }
                copyComments(defaults, yaml, key);
                added.add(key);
            }
        }
        if (!added.isEmpty()) {
            changed = true;
            this.logger.info("Added " + added.size() + (added.size() == 1 ? " new setting" : " new settings") + " to " + NAME
                + " with their defaults: " + String.join(", ", added));
        }

        final List<String> reported = new ArrayList<>();
        for (final String key : yaml.getKeys(true)) {
            if (key.startsWith(FREE_FORM + ".") || defaults.contains(key, true)
                || reported.stream().anyMatch(parent -> key.startsWith(parent + "."))) {
                continue;
            }
            reported.add(key);
            this.problem(problems, ConfigProblem.unknown(NAME, key));
        }

        if (changed) {
            try {
                writeAtomically(this.file.toPath(), yaml.saveToString());
            } catch (final IOException e) {
                this.logger.error("Could not save the updated " + NAME + "; the plugin uses the updated settings until the next restart", e);
            }
        }
        return new Result(true, problems, added, backup);
    }

    /**
     * Sets one value in the file and saves it (comments are kept). Reads the file fresh, so a file
     * that can't be parsed is never overwritten.
     */
    public void set(final String key, final Object value) throws IOException, InvalidConfigurationException {
        final YamlConfiguration yaml = new YamlConfiguration();
        yaml.options().width(4096);
        yaml.loadFromString(Files.readString(this.file.toPath(), StandardCharsets.UTF_8));
        yaml.set(key, value);
        writeAtomically(this.file.toPath(), yaml.saveToString());
    }

    // ------------------------------------------------------------------ migration steps

    /**
     * Migrates the layout from {@code from} to {@code from + 1}. Version 1 is the first layout: a file
     * without {@value #VERSION_KEY} (hand-made or copied from the README) is treated as version 1.
     * Every step has a test using a real old file.
     */
    private void migrate(final int from, final YamlConfiguration yaml, final YamlConfiguration defaults) {
        if (from == 1) {
            this.from1(yaml, defaults);
        }
    }

    /**
     * 1 → 2 (oGraves 1.2.0): {@code integrations.coreprotect} became {@code logging.coreprotect}, next
     * to the new {@code logging} options (those are filled in with their defaults afterwards).
     */
    private void from1(final YamlConfiguration yaml, final YamlConfiguration defaults) {
        final Object coreProtect = yaml.get("integrations.coreprotect");
        yaml.set("integrations", null);
        if (coreProtect != null) {
            yaml.set("logging.coreprotect", coreProtect);
            copyComments(defaults, yaml, "logging");
            copyComments(defaults, yaml, "logging.coreprotect");
        }
    }

    // ------------------------------------------------------------------ helpers

    private ConfigProblem problem(final List<ConfigProblem> problems, final ConfigProblem problem) {
        problems.add(problem);
        this.logger.warn(problem.message());
        return problem;
    }

    /** True if a parent of {@code key} is a plain value in the file (then the key can't be added without replacing it). */
    private static boolean hasScalarParent(final YamlConfiguration yaml, final String key) {
        int dot = key.indexOf('.');
        while (dot > 0) {
            final String parent = key.substring(0, dot);
            if (yaml.contains(parent, true) && !yaml.isConfigurationSection(parent)) {
                return true;
            }
            dot = key.indexOf('.', dot + 1);
        }
        return false;
    }

    private static void copyComments(final YamlConfiguration from, final YamlConfiguration to, final String key) {
        to.setComments(key, from.getComments(key));
        to.setInlineComments(key, from.getInlineComments(key));
    }

    private String backup() throws IOException {
        final File folder = new File(this.file.getParentFile(), "backups");
        Files.createDirectories(folder.toPath());
        final File target = new File(folder, "config-" + LocalDateTime.now().format(STAMP) + ".yml");
        Files.copy(this.file.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        return "backups/" + target.getName();
    }

    private static YamlConfiguration parse(final String text) {
        final YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.loadFromString(text);
        } catch (final InvalidConfigurationException e) {
            throw new IllegalStateException("The bundled " + NAME + " is broken", e);
        }
        return yaml;
    }

    private static String firstLine(final @Nullable String text) {
        if (text == null) {
            return "unknown error";
        }
        final int newline = text.indexOf('\n');
        return newline < 0 ? text : text.substring(0, newline);
    }

    private static void writeAtomically(final Path target, final String content) throws IOException {
        final Path temp = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".tmp");
        try {
            Files.writeString(temp, content, StandardCharsets.UTF_8);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (final AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
