package de.drhadrian.oModControl.check;

import de.drhadrian.oModControl.config.ConfigReader;

/**
 * The {@code check} and {@code modrinth} sections of config.yml.
 *
 * @param unlistedMods   what happens with mods no rule covers yet
 * @param unlistedPacks  what happens with resource and shader packs no rule covers yet
 * @param timeoutSeconds how long a login waits for the client mod's answer before it counts as missing
 * @param lookupSeconds  how long a login waits for Modrinth before unknown files are let in and checked next time
 * @param reportOnly     check and record everyone, but never refuse anyone (for the first days)
 * @param gameVersion    the Minecraft version downloads are for
 * @param loader         the mod loader downloads are for
 * @param packUrl        where players get the server's modpack (shown when the client mod is missing), or ""
 * @param contact        how Modrinth can reach the admins (sent in the User-Agent), or ""
 */
public record CheckSettings(Unlisted unlistedMods, Unlisted unlistedPacks, int timeoutSeconds, int lookupSeconds, boolean reportOnly,
                            String gameVersion, String loader, String packUrl, String contact) {

    public static final CheckSettings DEFAULTS = new CheckSettings(Unlisted.BLOCK, Unlisted.ALLOW, 5, 3, true, "26.3", "fabric", "", "");

    public static CheckSettings load(final ConfigReader r) {
        final Unlisted mods = unlisted(r, "check.unlisted-mods", DEFAULTS.unlistedMods());
        final Unlisted packs = unlisted(r, "check.unlisted-packs", DEFAULTS.unlistedPacks());
        final int timeout = r.integer("check.timeout-seconds", DEFAULTS.timeoutSeconds(), 1, 30);
        final int lookup = r.integer("check.lookup-seconds", DEFAULTS.lookupSeconds(), 1, 20);
        final boolean reportOnly = r.bool("check.report-only", DEFAULTS.reportOnly());
        String gameVersion = r.string("check.game-version", DEFAULTS.gameVersion()).trim();
        if (!gameVersion.matches("[0-9A-Za-z._+-]{1,32}")) {
            r.problem("check.game-version", gameVersion, "a Minecraft version like 26.3", DEFAULTS.gameVersion());
            gameVersion = DEFAULTS.gameVersion();
        }
        String loader = r.string("check.loader", DEFAULTS.loader()).trim();
        if (!"fabric".equals(loader)) {
            r.problem("check.loader", loader, "fabric (the only loader the client mod supports)", DEFAULTS.loader());
            loader = DEFAULTS.loader();
        }
        String packUrl = r.string("check.pack-url", DEFAULTS.packUrl()).trim();
        if (!packUrl.isEmpty() && (!packUrl.matches("https://[^\\s]+") || packUrl.length() > 512)) {
            r.problem("check.pack-url", packUrl, "an https:// link (at most 512 characters) or \"\"", "\"\"");
            packUrl = DEFAULTS.packUrl();
        }
        String contact = r.string("modrinth.contact", DEFAULTS.contact()).trim();
        if (contact.length() > 100) {
            r.problem("modrinth.contact", contact, "at most 100 characters", "\"\"");
            contact = DEFAULTS.contact();
        }
        return new CheckSettings(mods, packs, timeout, lookup, reportOnly, gameVersion, loader, packUrl, contact);
    }

    private static Unlisted unlisted(final ConfigReader r, final String key, final Unlisted def) {
        final String raw = r.string(key, def.configName());
        final Unlisted value = Unlisted.parse(raw);
        if (value == null) {
            r.problem(key, raw, "block or allow", def.configName());
            return def;
        }
        return value;
    }
}
