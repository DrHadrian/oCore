package de.drhadrian.oPACServerBridge.text;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.Tag;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.minimessage.translation.MiniMessageTranslationStore;
import net.kyori.adventure.translation.GlobalTranslator;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Loads {@code lang/*.yml} into a {@link MiniMessageTranslationStore} registered with the
 * {@link GlobalTranslator}, so translatable messages ({@link Msg}) render in each viewer's client
 * language (German client: {@code de}, anything else falls back to English).
 *
 * <p>Admin-edited files survive updates: keys missing from a file are added from the bundled copy
 * and the file is saved (atomically). A value that is not text, doesn't parse or uses an unknown
 * tag is replaced by the bundled default. Both are recorded in {@link #problems()} for the
 * language-files health check. Shared class: keep it identical in all plugins.
 */
public final class Lang {

    /** What went wrong with a language file. */
    public enum Kind {
        /** Keys missing from the file were added from the bundled copy. */
        ADDED,
        /** Keys this version no longer uses were removed (after a backup). */
        REMOVED,
        /** Values that are not text, don't parse or use unknown tags; the default is used. */
        INVALID,
        /** The file can't be parsed; the bundled messages are used and the file is left alone. */
        UNREADABLE,
        /** The file was ignored (bad file name, or another file has the same language). */
        SKIPPED,
        /** The file needed an update but couldn't be backed up or saved. */
        NOT_SAVED
    }

    /** {@code count} problems of one kind in one file (e.g. de.yml, ADDED, 3). */
    public record FileProblem(String file, Kind kind, int count) {
    }

    /** Languages shipped in the jar; English is the source of truth. */
    public static final List<String> BUNDLED = List.of("en", "de");

    /** An opening or closing tag; group 1 is the tag name (arguments after ':' are ignored). */
    private static final Pattern TAG = Pattern.compile("(?<!\\\\)</?!?([a-z0-9_#-]+)(?::[^>]*)?>", Pattern.CASE_INSENSITIVE);
    private static final Pattern FILE_NAME = Pattern.compile("([a-z]{2,3})(?:[_-]([a-z]{2}))?\\.yml", Pattern.CASE_INSENSITIVE);

    private final Plugin plugin;
    private final String namespace;
    private @Nullable MiniMessageTranslationStore store;
    private Map<String, Map<Kind, Integer>> pending = new LinkedHashMap<>();
    private MiniMessage miniMessage = MiniMessage.miniMessage();
    // Replaced as a whole on load (global thread) and read by the status checks, which may run on any thread.
    private volatile List<String> problems = List.of();
    private volatile List<FileProblem> fileProblems = List.of();
    private volatile List<Locale> locales = List.of();

    /** @param namespace the plugin's namespace; only keys below {@code <namespace>.} are registered */
    public Lang(final Plugin plugin, final String namespace) {
        this.plugin = plugin;
        this.namespace = namespace;
    }

    /** (Re)loads every language file and replaces the registered store. */
    public void load(final String prefixName) {
        this.unload();
        final TagResolver tags = TagResolver.resolver(TagResolver.standard(), Palette.tags(prefixName));
        this.miniMessage = MiniMessage.builder().tags(tags).build();
        final MiniMessageTranslationStore fresh = MiniMessageTranslationStore.create(Key.key(this.namespace, "lang"), this.miniMessage);
        fresh.defaultLocale(Locale.ENGLISH);

        final List<String> found = new ArrayList<>();
        this.pending = new LinkedHashMap<>();
        final List<Locale> loaded = new ArrayList<>();
        final File folder = new File(this.plugin.getDataFolder(), "lang");
        for (final String language : BUNDLED) {
            if (!new File(folder, language + ".yml").exists()) {
                this.plugin.saveResource("lang/" + language + ".yml", false);
            }
        }
        final YamlConfiguration english = this.bundled("en");
        final File[] files = folder.listFiles((dir, name) -> name.toLowerCase(Locale.ROOT).endsWith(".yml"));
        final File[] sorted = files == null ? new File[0] : files;
        Arrays.sort(sorted);
        for (final File file : sorted) {
            final Matcher name = FILE_NAME.matcher(file.getName());
            if (!name.matches()) {
                this.problem(found, file.getName(), Kind.SKIPPED, 1, "lang/" + file.getName() + ": the file name is not a language code (like en.yml or pt_BR.yml), skipped");
                continue;
            }
            final Locale locale = name.group(2) == null
                ? Locale.of(name.group(1).toLowerCase(Locale.ROOT))
                : Locale.of(name.group(1).toLowerCase(Locale.ROOT), name.group(2).toUpperCase(Locale.ROOT));
            if (loaded.contains(locale)) {
                this.problem(found, file.getName(), Kind.SKIPPED, 1, "lang/" + file.getName() + ": another file already provides " + locale + ", skipped");
                continue;
            }
            final String code = locale.getCountry().isEmpty() ? locale.getLanguage() : locale.getLanguage() + "_" + locale.getCountry();
            final YamlConfiguration defaults = BUNDLED.contains(code) ? this.bundled(code) : english;
            this.loadFile(file, locale, defaults, english, fresh, found);
            loaded.add(locale);
        }
        if (!loaded.contains(Locale.ENGLISH)) {
            // en.yml couldn't be used: English must still work, so register the bundled copy.
            this.registerAll(english, english, english, Locale.ENGLISH, "lang/en.yml", fresh, found);
            loaded.add(Locale.ENGLISH);
        }

        GlobalTranslator.translator().addSource(fresh);
        this.store = fresh;
        this.problems = List.copyOf(found);
        this.fileProblems = this.pending.entrySet().stream()
            .flatMap(file -> file.getValue().entrySet().stream().map(kind -> new FileProblem(file.getKey(), kind.getKey(), kind.getValue())))
            .toList();
        this.locales = List.copyOf(loaded);
    }

    private void loadFile(final File file, final Locale locale, final YamlConfiguration defaults, final YamlConfiguration english,
                          final MiniMessageTranslationStore target, final List<String> found) {
        final String label = "lang/" + file.getName();
        final YamlConfiguration admin = new YamlConfiguration();
        admin.options().width(4096);
        try {
            admin.loadFromString(Files.readString(file.toPath(), StandardCharsets.UTF_8));
        } catch (final IOException | InvalidConfigurationException e) {
            // Never overwrite a file we couldn't read: the admin's text would be lost.
            this.problem(found, file.getName(), Kind.UNREADABLE, 1, label + " can't be read (" + firstLine(e.getMessage()) + "), using the bundled messages");
            this.registerAll(defaults, defaults, english, locale, label, target, found);
            return;
        }
        // Keys this version no longer uses (e.g. the old flat keys before 1.0) are removed, after a backup.
        final java.util.Set<String> known = new java.util.HashSet<>(leafKeys(defaults));
        final List<String> obsolete = new ArrayList<>();
        for (final String key : leafKeys(admin)) {
            if (!known.contains(key)) {
                obsolete.add(key);
            }
        }
        String backup = null;
        if (!obsolete.isEmpty()) {
            try {
                backup = this.backup(file);
            } catch (final IOException e) {
                this.problem(found, file.getName(), Kind.NOT_SAVED, 1, label + ": " + obsolete.size() + " keys are no longer used, but the file couldn't be backed up ("
                    + e.getMessage() + "), so they were left in it");
                obsolete.clear();
            }
            for (final String key : obsolete) {
                admin.set(key, null);
            }
            removeEmptySections(admin);
        }
        final List<String> missing = new ArrayList<>();
        for (final String key : leafKeys(defaults)) {
            if (!admin.contains(key, true)) {
                admin.set(key, defaults.get(key));
                missing.add(key);
            }
        }
        if (!missing.isEmpty() || !obsolete.isEmpty()) {
            try {
                writeAtomically(file.toPath(), admin.saveToString());
                if (!missing.isEmpty()) {
                    this.problem(found, file.getName(), Kind.ADDED, missing.size(), label + ": added " + missing.size() + " missing " + (missing.size() == 1 ? "key" : "keys")
                        + " from the bundled file: " + String.join(", ", missing));
                }
                if (!obsolete.isEmpty()) {
                    this.problem(found, file.getName(), Kind.REMOVED, obsolete.size(), label + ": removed " + obsolete.size() + " " + (obsolete.size() == 1 ? "key" : "keys")
                        + " this version no longer uses; the old file is saved as " + backup);
                }
            } catch (final IOException e) {
                this.problem(found, file.getName(), Kind.NOT_SAVED, 1, label + ": the file couldn't be updated (" + e.getMessage()
                    + "); the bundled defaults are used for missing keys");
            }
        }
        this.registerAll(admin, defaults, english, locale, label, target, found);
    }

    private void registerAll(final YamlConfiguration values, final YamlConfiguration defaults, final YamlConfiguration english,
                             final Locale locale, final String label, final MiniMessageTranslationStore target, final List<String> found) {
        final String prefix = this.namespace + ".";
        for (final String key : leafKeys(english)) {
            if (!key.startsWith(prefix)) {
                continue;
            }
            final String fallback = defaults.isString(key) ? defaults.getString(key) : english.getString(key);
            if (fallback == null) {
                continue;
            }
            final Object raw = values.get(key);
            String value = raw instanceof String s ? s : fallback;
            if (raw != null && !(raw instanceof String)) {
                this.problem(found, fileName(label), Kind.INVALID, 1, label + ": " + key + " is not text, using the default");
            } else if (raw != null) {
                final String reason = this.invalidReason(value, fallback);
                if (reason != null) {
                    this.problem(found, fileName(label), Kind.INVALID, 1, label + ": " + key + " " + reason + ", using the default");
                    value = fallback;
                }
            }
            target.register(key, locale, value);
        }
    }

    /** Why a value can't be used, or null if it's fine. Arguments are the tags the default uses. */
    private @Nullable String invalidReason(final String value, final String fallback) {
        final Set<String> arguments = new HashSet<>();
        final Matcher defaultTags = TAG.matcher(fallback);
        while (defaultTags.find()) {
            final String tag = defaultTags.group(1).toLowerCase(Locale.ROOT);
            if (!this.miniMessage.tags().has(tag)) {
                arguments.add(tag);
            }
        }
        final Matcher tags = TAG.matcher(value);
        while (tags.find()) {
            final String tag = tags.group(1).toLowerCase(Locale.ROOT);
            if (!this.miniMessage.tags().has(tag) && !arguments.contains(tag)) {
                return "uses the unknown tag <" + tag + ">";
            }
        }
        final TagResolver.Builder placeholders = TagResolver.builder();
        for (final String argument : arguments) {
            placeholders.tag(argument, Tag.selfClosingInserting(Component.empty()));
        }
        try {
            this.miniMessage.deserialize(value, placeholders.build());
            return null;
        } catch (final RuntimeException e) {
            return "doesn't parse (" + firstLine(e.getMessage()) + ")";
        }
    }

    private void problem(final List<String> found, final String file, final Kind kind, final int count, final String message) {
        found.add(message);
        this.pending.computeIfAbsent(file, f -> new EnumMap<>(Kind.class)).merge(kind, count, Integer::sum);
        this.plugin.getSLF4JLogger().warn(message);
    }

    private static String fileName(final String label) {
        return label.substring(label.lastIndexOf('/') + 1);
    }

    /** Removes the store from the global translator (on reload and disable). */
    public void unload() {
        if (this.store != null) {
            GlobalTranslator.translator().removeSource(this.store);
            this.store = null;
        }
    }

    /** Renders a component for one locale, e.g. before storing it on an item or in a dialog. */
    public Component render(final Component component, final Locale locale) {
        return GlobalTranslator.render(component, locale);
    }

    /** The MiniMessage instance with the standard and palette tags. */
    public MiniMessage miniMessage() {
        return this.miniMessage;
    }

    /** Problems found by the last load: missing keys added, invalid values replaced, unreadable files. */
    public List<String> problems() {
        return this.problems;
    }

    /** The problems of the last load counted per file and kind, for the language-files health check. */
    public List<FileProblem> fileProblems() {
        return this.fileProblems;
    }

    /** Locales registered by the last load. */
    public List<Locale> locales() {
        return this.locales;
    }

    private YamlConfiguration bundled(final String language) {
        final YamlConfiguration yaml = new YamlConfiguration();
        try (InputStream in = this.plugin.getResource("lang/" + language + ".yml")) {
            if (in != null) {
                yaml.loadFromString(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        } catch (final IOException | InvalidConfigurationException e) {
            throw new IllegalStateException("Bundled lang/" + language + ".yml is broken", e);
        }
        return yaml;
    }

    private static List<String> leafKeys(final YamlConfiguration yaml) {
        final Map<String, Boolean> keys = new LinkedHashMap<>();
        for (final String key : yaml.getKeys(true)) {
            if (!yaml.isConfigurationSection(key)) {
                keys.put(key, true);
            }
        }
        return List.copyOf(keys.keySet());
    }

    private static String firstLine(final @Nullable String text) {
        if (text == null) {
            return "unknown error";
        }
        final int newline = text.indexOf('\n');
        return newline < 0 ? text : text.substring(0, newline);
    }

    /** Copies a lang file to lang/backups/ before it is cleaned up. Returns the backup's path relative to the plugin folder. */
    private String backup(final File file) throws IOException {
        final File folder = new File(file.getParentFile(), "backups");
        java.nio.file.Files.createDirectories(folder.toPath());
        final String stamp = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        final File target = new File(folder, file.getName().replace(".yml", "") + "-" + stamp + ".yml");
        Files.copy(file.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        return "lang/backups/" + target.getName();
    }

    private static void removeEmptySections(final YamlConfiguration yaml) {
        boolean removed = true;
        while (removed) {
            removed = false;
            for (final String key : yaml.getKeys(true)) {
                if (yaml.isConfigurationSection(key) && yaml.getConfigurationSection(key).getKeys(false).isEmpty()) {
                    yaml.set(key, null);
                    removed = true;
                    break;
                }
            }
        }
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
