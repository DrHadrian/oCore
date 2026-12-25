package de.drhadrian.oModControl.storage;

/**
 * The pack's contents before a change, for {@code /mods rollback}.
 *
 * @param packVersion the pack version these contents had
 * @param created     when the change that replaced them was made (epoch ms)
 * @param files       the contents, as JSON (see {@code PackService})
 */
public record PackSnapshotRecord(String packVersion, long created, String files) {
}
