package de.drhadrian.oPACServerBridge.storage;

import de.drhadrian.oPACServerBridge.claims.ChangeSet;
import de.drhadrian.oPACServerBridge.claims.ChunkPos;
import de.drhadrian.oPACServerBridge.claims.ClaimGroup;
import de.drhadrian.oPACServerBridge.claims.ClaimStorage;
import de.drhadrian.oPACServerBridge.claims.ClaimStore;
import de.drhadrian.oPACServerBridge.log.HistoryEntry;
import de.drhadrian.oPACServerBridge.log.HistoryQuery;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Stores everything in one {@code claims.yml}. The whole file is rewritten (atomically) on every save, from a
 * private mirror of the data, so saving never touches the live store.
 *
 * <pre>
 * version: 1
 * owners:
 *   &lt;uuid&gt;: {name, color, title}
 * claims:
 *   d0:
 *     dimension: minecraft:overworld
 *     owners:
 *       &lt;uuid&gt;: ["x,z", "x,z"]
 * </pre>
 *
 * An old {@code claims.txt} (the format of earlier versions) is imported once if no claims.yml exists.
 * The claim history goes to {@code history.tsv} next to it ({@link HistoryFile}).
 */
public final class YamlBackend implements ClaimBackend {
    private final Path file;
    private final Path legacyFile;
    private final ClaimStore mirror = new ClaimStore();
    private final HistoryFile history;
    private boolean retireLegacy;

    public YamlBackend(Path file, Path legacyFile) {
        this.file = file;
        this.legacyFile = legacyFile;
        this.history = new HistoryFile(file.resolveSibling("history.tsv"));
    }

    @Override
    public String type() {
        return "yaml";
    }

    @Override
    public String describe() {
        return "YAML file " + file.getFileName();
    }

    @Override
    public synchronized boolean load(ClaimStore into, Consumer<String> warn) throws IOException {
        boolean writeBack = false;
        List<String> warnings = new ArrayList<>();
        if (Files.exists(file)) {
            parse(Files.readString(file, java.nio.charset.StandardCharsets.UTF_8), warnings);
        } else if (Files.exists(legacyFile)) {
            ClaimStorage.parse(ClaimStorage.read(legacyFile), mirror, warnings::add);
            retireLegacy = true;
            writeBack = true;
            warn.accept("Importing the old " + legacyFile.getFileName() + " into " + file.getFileName());
        }
        if (!warnings.isEmpty()) {
            Path backup = file.resolveSibling(file.getFileName() + ".damaged-" + System.currentTimeMillis());
            if (Files.exists(file)) {
                Files.copy(file, backup, StandardCopyOption.REPLACE_EXISTING);
            }
            warn.accept(warnings.size() + " damaged entr" + (warnings.size() == 1 ? "y" : "ies") + " in "
                    + file.getFileName() + " were skipped; the original was copied to " + backup.getFileName()
                    + ". First problem: " + warnings.get(0));
        }
        into.apply(mirror.fullChangeSet());
        into.clearDirty();
        mirror.clearDirty();
        return writeBack;
    }

    @Override
    public synchronized void save(ChangeSet changes) throws IOException {
        mirror.apply(changes);
        mirror.clearDirty();
        write();
    }

    @Override
    public synchronized void replaceAll(ChangeSet everything) throws IOException {
        // Only migrations replace everything; they back the old content up first (backup(), in backups/).
        for (String dimension : mirror.dimensions()) {
            for (ClaimGroup group : mirror.groupsFor(dimension)) {
                for (long packed : group.chunks()) {
                    mirror.unclaim(dimension, ChunkPos.x(packed), ChunkPos.z(packed));
                }
            }
        }
        mirror.apply(everything);
        mirror.clearDirty();
        write();
    }

    // ------------------------------------------------------------------ history (history.tsv, see HistoryFile)

    @Override
    public synchronized void appendHistory(List<HistoryEntry> entries) throws IOException {
        this.history.append(entries);
    }

    @Override
    public synchronized List<HistoryEntry> history(HistoryQuery query, int offset, int limit) throws IOException {
        return this.history.find(query, offset, limit);
    }

    @Override
    public synchronized List<HistoryEntry> allHistory() throws IOException {
        return this.history.readAll();
    }

    @Override
    public synchronized void replaceHistory(List<HistoryEntry> entries) throws IOException {
        this.history.replace(entries);
    }

    @Override
    public synchronized int deleteHistoryBefore(long epochMillis) throws IOException {
        return this.history.deleteBefore(epochMillis);
    }

    /**
     * Copies claims.yml, history.tsv and an old claims.txt not yet imported (those that exist) into
     * {@code backups/yaml-<reason>-<time>/}.
     */
    @Override
    public synchronized String backup(String reason) throws IOException {
        List<Path> present = new ArrayList<>();
        for (Path p : List.of(file, history.path(), legacyFile)) {
            if (Files.exists(p)) {
                present.add(p);
            }
        }
        if (present.isEmpty()) {
            return "nothing to back up";
        }
        Path target = Backups.freshName(Backups.folder(file), "yaml-" + reason, "");
        Files.createDirectories(target);
        for (Path p : present) {
            Files.copy(p, target.resolve(p.getFileName().toString()), StandardCopyOption.COPY_ATTRIBUTES);
        }
        return target.toString();
    }

    @Override
    public void ping() throws IOException {
        java.nio.file.Path dir = file.toAbsolutePath().getParent();
        if (dir != null && !Files.isWritable(dir)) {
            throw new IOException("The data folder is not writable");
        }
    }

    @Override
    public void close() {
    }

    // ------------------------------------------------------------------ file format

    private void write() throws IOException {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("version", 1);
        for (UUID id : mirror.allOwnerIds()) {
            ClaimStore.Owner owner = mirror.owner(id);
            String base = "owners." + id;
            yaml.set(base + ".name", ClaimStorage.sanitize(owner.name, ClaimStorage.MAX_NAME));
            yaml.set(base + ".color", String.format("#%06X", owner.color & 0xFFFFFF));
            yaml.set(base + ".title", ClaimStorage.sanitize(owner.claimName, ClaimStorage.MAX_CLAIM_NAME));
        }
        int index = 0;
        for (String dimension : mirror.dimensions()) {
            String base = "claims.d" + index++;
            yaml.set(base + ".dimension", dimension);
            for (ClaimGroup group : mirror.groupsFor(dimension)) {
                long[] chunks = group.chunks();
                List<String> list = new ArrayList<>(chunks.length);
                for (long packed : chunks) {
                    list.add(ChunkPos.x(packed) + "," + ChunkPos.z(packed));
                }
                yaml.set(base + ".owners." + group.owner(), list);
            }
        }
        ClaimStorage.write(file, yaml.saveToString());
        if (retireLegacy) {
            retireLegacy = false;
            if (Files.exists(legacyFile)) {
                Files.move(legacyFile, legacyFile.resolveSibling(legacyFile.getFileName() + ".migrated"),
                        StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    private void parse(String text, List<String> warnings) throws IOException {
        YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.loadFromString(text);
        } catch (InvalidConfigurationException e) {
            throw new IOException(file.getFileName() + " is not valid YAML: " + e.getMessage(), e);
        }
        ConfigurationSection owners = yaml.getConfigurationSection("owners");
        if (owners != null) {
            for (String key : owners.getKeys(false)) {
                try {
                    String name = owners.getString(key + ".name");
                    String color = owners.getString(key + ".color");
                    String hex = color == null ? "" : color.startsWith("#") ? color.substring(1) : color;
                    ClaimStore.Owner owner = new ClaimStore.Owner(name == null ? "Unknown" : name,
                            Integer.parseInt(hex, 16) & 0xFFFFFF);
                    String title = owners.getString(key + ".title");
                    owner.claimName = title == null ? "" : title;
                    mirror.putOwner(UUID.fromString(key), owner);
                } catch (RuntimeException e) {
                    warnings.add("owner '" + key + "': skipped (" + e.getClass().getSimpleName() + ")");
                }
            }
        }
        ConfigurationSection dims = yaml.getConfigurationSection("claims");
        if (dims != null) {
            for (String d : dims.getKeys(false)) {
                String dimension = dims.getString(d + ".dimension");
                ConfigurationSection byOwner = dims.getConfigurationSection(d + ".owners");
                if (dimension == null || dimension.isBlank() || byOwner == null) {
                    warnings.add("claims." + d + ": skipped (missing dimension or owners)");
                    continue;
                }
                for (String ownerKey : byOwner.getKeys(false)) {
                    UUID owner;
                    try {
                        owner = UUID.fromString(ownerKey);
                    } catch (IllegalArgumentException e) {
                        warnings.add("claims." + d + ": skipped owner '" + ownerKey + "' (not a UUID)");
                        continue;
                    }
                    for (String pair : byOwner.getStringList(ownerKey)) {
                        try {
                            int comma = pair.indexOf(',');
                            mirror.claim(dimension, Integer.parseInt(pair.substring(0, comma).trim()),
                                    Integer.parseInt(pair.substring(comma + 1).trim()), owner);
                        } catch (RuntimeException e) {
                            warnings.add("claims." + d + ": skipped chunk '" + pair + "'");
                        }
                    }
                }
            }
        }
        mirror.ensureOwnersForClaims();
    }
}
