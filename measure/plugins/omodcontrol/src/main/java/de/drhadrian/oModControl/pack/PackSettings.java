package de.drhadrian.oModControl.pack;

import de.drhadrian.oModControl.config.ConfigReader;

/**
 * The {@code pack} section of config.yml. The token is never logged or shown.
 *
 * @param name             the modpack's name
 * @param summary          a short description, or ""
 * @param fabricLoader     the Fabric Loader version the pack names; "" until set (building needs it)
 * @param companionProject the Modrinth project of the oModControl client mod, added to the pack as required; "" for none
 * @param modrinthProject  the Modrinth project new pack versions are uploaded to; "" for none
 * @param token            a Modrinth personal access token with the VERSION_CREATE scope; "" for none
 * @param status           {@code listed} or {@code unlisted}: how uploaded versions appear on Modrinth
 */
public record PackSettings(String name, String summary, String fabricLoader, String companionProject, String modrinthProject, String token,
                           String status) {

    public static final PackSettings DEFAULTS = new PackSettings("Server modpack", "", "", "", "", "", "listed");

    /** True when versions can be uploaded (a project and a token are set). */
    public boolean canPublish() {
        return !this.modrinthProject.isEmpty() && !this.token.isEmpty();
    }

    @Override
    public String toString() {
        return "PackSettings[name=" + this.name + ", loader=" + this.fabricLoader + ", companion=" + this.companionProject + ", project="
            + this.modrinthProject + ", token=" + (this.token.isEmpty() ? "none" : "set") + ", status=" + this.status + "]";
    }

    public static PackSettings load(final ConfigReader r) {
        String name = r.string("pack.name", DEFAULTS.name()).strip();
        if (name.isEmpty() || name.length() > 64) {
            r.problem("pack.name", name, "1 to 64 characters", DEFAULTS.name());
            name = DEFAULTS.name();
        }
        String summary = r.string("pack.summary", DEFAULTS.summary()).strip();
        if (summary.length() > 256) {
            r.problem("pack.summary", summary.substring(0, 40) + "…", "at most 256 characters", "\"\"");
            summary = "";
        }
        String loader = r.string("pack.fabric-loader", DEFAULTS.fabricLoader()).strip();
        if (!loader.isEmpty() && !loader.matches("[0-9A-Za-z._+-]{1,32}")) {
            r.problem("pack.fabric-loader", loader, "a Fabric Loader version like 0.17.2, or \"\"", "\"\"");
            loader = "";
        }
        String companion = r.string("pack.companion-project", DEFAULTS.companionProject()).strip();
        if (!companion.isEmpty() && !companion.matches("[A-Za-z0-9_-]{1,64}")) {
            r.problem("pack.companion-project", companion, "a Modrinth project id or URL name, or \"\"", "\"\"");
            companion = "";
        }
        String project = r.string("pack.modrinth.project", DEFAULTS.modrinthProject()).strip();
        if (!project.isEmpty() && !project.matches("[A-Za-z0-9_-]{1,64}")) {
            r.problem("pack.modrinth.project", project, "a Modrinth project id or URL name, or \"\"", "\"\"");
            project = "";
        }
        // Read without ConfigReader's validation: a problem report would print the value.
        final Object rawToken = r.raw("pack.modrinth.token");
        String token = rawToken instanceof final String s ? s.strip() : "";
        if (rawToken != null && !(rawToken instanceof String) || !token.matches("[\\x21-\\x7e]{0,512}")) {
            r.problem("pack.modrinth.token", "(hidden)", "the token as text", "\"\"");
            token = "";
        }
        String status = r.string("pack.modrinth.status", DEFAULTS.status()).strip();
        if (!status.equals("listed") && !status.equals("unlisted")) {
            r.problem("pack.modrinth.status", status, "listed or unlisted", DEFAULTS.status());
            status = DEFAULTS.status();
        }
        return new PackSettings(name, summary, loader, companion, project, token, status);
    }
}
