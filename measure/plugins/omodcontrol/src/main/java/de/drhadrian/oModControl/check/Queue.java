package de.drhadrian.oModControl.check;

import de.drhadrian.oModControl.storage.FileRecord;
import de.drhadrian.oModControl.storage.RuleRecord;
import de.drhadrian.oModControl.storage.SightingRecord;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * The approval queue: mods and packs players were seen with that no rule covers yet, most used
 * first. Worked out from the sightings with the same subjects the checker uses: a Modrinth file
 * counts as its project, anything else as its exact file, a mod without a file as its mod id.
 * Files that weren't looked up yet and modified copies of Modrinth files aren't listed.
 */
public final class Queue {

    /** Sightings older than this are deleted, so players who stopped using a mod drop out. */
    public static final long SIGHTING_DAYS = 90;

    private Queue() {
    }

    /** What sightings are about: a mod, a resource pack or a shader pack. */
    public enum Kind {
        MOD, RESOURCE_PACK, SHADER_PACK;

        static Kind of(final String stored) {
            return switch (stored) {
                case "resource_pack" -> RESOURCE_PACK;
                case "shader_pack" -> SHADER_PACK;
                default -> MOD;
            };
        }

        /** Lang key suffix. */
        public String key() {
            return this.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
        }
    }

    /**
     * One thing waiting for a decision.
     *
     * @param subject  what a rule for it is about ({@code project:...}, {@code file:...} or {@code mod:...})
     * @param name     name to show (the project's title, the file name or the mod id)
     * @param kind     mod or pack
     * @param players  how many players were seen with it
     * @param lastSeen when it was last seen (epoch ms)
     * @param version  a reported version, for staff
     * @param fileName a reported file name, for staff
     */
    public record Item(String subject, String name, Kind kind, int players, long lastSeen, String version, String fileName) {
    }

    /**
     * Builds the queue.
     *
     * @param files            what is known about a file hash (null: not looked up yet)
     * @param names            project titles by id
     * @param modrinthVersions {@code modId@version} of Modrinth files (modified copies of them aren't listed)
     */
    public static List<Item> build(final List<SightingRecord> sightings, final RuleSet rules, final Function<String, @Nullable FileRecord> files,
                                   final Map<String, String> names, final Map<String, String> modrinthVersions) {
        final Map<String, Builder> bySubject = new LinkedHashMap<>();
        for (final SightingRecord s : sightings) {
            final Kind kind = Kind.of(s.kind());
            final String subject;
            final String name;
            if (s.subject().startsWith(RuleRecord.FILE)) {
                final String hash = s.subject().substring(RuleRecord.FILE.length());
                if (rules.file(hash) != null || kind == Kind.MOD && rules.mod(s.modId()) != null) {
                    continue;
                }
                final FileRecord file = files.apply(hash);
                if (file == null) {
                    continue; // not looked up yet
                }
                if (file.onModrinth() && file.project() != null) {
                    if (rules.project(file.project()) != null) {
                        continue;
                    }
                    subject = RuleRecord.PROJECT + file.project();
                    name = names.getOrDefault(file.project(), s.modId().isEmpty() ? s.fileName() : s.modId());
                } else {
                    if (kind == Kind.MOD && modrinthVersions.containsKey(s.modId() + "@" + s.version())) {
                        continue; // a modified copy: refused anyway, nothing to decide
                    }
                    subject = s.subject();
                    name = s.fileName().isEmpty() ? s.modId() : s.fileName();
                }
            } else if (s.subject().startsWith(RuleRecord.MOD)) {
                if (rules.get(s.subject()) != null) {
                    continue;
                }
                subject = s.subject();
                name = s.modId();
            } else {
                continue;
            }
            bySubject.computeIfAbsent(subject, k -> new Builder(subject, name, kind)).add(s);
        }
        final List<Item> out = new ArrayList<>();
        for (final Builder b : bySubject.values()) {
            out.add(b.build());
        }
        out.sort(Comparator.comparingInt(Item::players).reversed().thenComparing(Comparator.comparingLong(Item::lastSeen).reversed())
            .thenComparing(Item::subject));
        return out;
    }

    private static final class Builder {
        private final String subject;
        private final String name;
        private final Kind kind;
        private final Set<UUID> players = new HashSet<>();
        private long lastSeen;
        private String version = "";
        private String fileName = "";

        Builder(final String subject, final String name, final Kind kind) {
            this.subject = subject;
            this.name = name;
            this.kind = kind;
        }

        void add(final SightingRecord s) {
            this.players.add(s.player());
            if (s.last() >= this.lastSeen) {
                this.lastSeen = s.last();
                this.version = s.version();
                this.fileName = s.fileName();
            }
        }

        Item build() {
            return new Item(this.subject, this.name.isBlank() ? this.subject : this.name, this.kind, this.players.size(), this.lastSeen, this.version,
                this.fileName);
        }
    }
}
