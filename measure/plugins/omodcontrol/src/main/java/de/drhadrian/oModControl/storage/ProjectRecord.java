package de.drhadrian.oModControl.storage;

/**
 * A Modrinth project's names, for messages and lists.
 *
 * @param id      Modrinth project id
 * @param slug    the project's URL name ({@code sodium})
 * @param title   its title ({@code Sodium})
 * @param type    {@code mod}, {@code resourcepack}, {@code shader}, ...
 * @param checked when Modrinth was asked (epoch ms)
 */
public record ProjectRecord(String id, String slug, String title, String type, long checked) {

    public static final int MAX_TEXT = 128;

    public ProjectRecord {
        slug = slug.length() > MAX_TEXT ? slug.substring(0, MAX_TEXT) : slug;
        title = title.length() > MAX_TEXT ? title.substring(0, MAX_TEXT) : title;
        type = type.length() > 32 ? type.substring(0, 32) : type;
    }
}
