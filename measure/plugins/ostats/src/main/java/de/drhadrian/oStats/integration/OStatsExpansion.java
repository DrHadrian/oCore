package de.drhadrian.oStats.integration;

import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Locale;

/**
 * The {@code %ostats_...%} placeholders for PlaceholderAPI. Only this class touches PlaceholderAPI;
 * it is loaded only when PlaceholderAPI is installed. The values come from {@link Placeholders}.
 */
public final class OStatsExpansion extends PlaceholderExpansion {

    private final Placeholders placeholders;
    private final String version;
    private final String authors;

    public OStatsExpansion(final Placeholders placeholders, final String version, final String authors) {
        this.placeholders = placeholders;
        this.version = version;
        this.authors = authors;
    }

    @Override
    public String getIdentifier() {
        return "ostats";
    }

    @Override
    public String getAuthor() {
        return this.authors;
    }

    @Override
    public String getVersion() {
        return this.version;
    }

    /** Part of the plugin: stays registered over a PlaceholderAPI reload. */
    @Override
    public boolean persist() {
        return true;
    }

    @Override
    public @Nullable String onRequest(final @Nullable OfflinePlayer player, final String params) {
        final Player online = player == null ? null : player.getPlayer();
        final Locale locale = online == null ? Locale.ENGLISH : online.locale();
        return this.placeholders.resolve(player == null ? null : player.getUniqueId(), locale, params);
    }
}
