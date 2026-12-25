package de.drhadrian.oStats.health;

import de.drhadrian.oStats.stats.KnownPlayers;
import de.drhadrian.oStats.storage.StorageSettings;
import de.drhadrian.oStats.storage.StorageType;
import de.drhadrian.oStats.storage.yaml.YamlBackend;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;

import org.jspecify.annotations.Nullable;

import java.util.function.Supplier;

/**
 * How many players oStats has data about. On YAML storage with many players it suggests SQLite or
 * MySQL, because the YAML files are rewritten on every save.
 */
public final class PlayersCheck implements HealthCheck {

    private final String namespace;
    private final KnownPlayers known;
    private final Supplier<@Nullable StorageSettings> settings;

    public PlayersCheck(final String namespace, final KnownPlayers known, final Supplier<@Nullable StorageSettings> settings) {
        this.namespace = namespace;
        this.known = known;
        this.settings = settings;
    }

    @Override
    public String id() {
        return "players";
    }

    @Override
    public Result run() {
        final int count = this.known.size();
        final Component value = Component.text(count);
        final StorageSettings current = this.settings.get();
        if (current != null && current.type() == StorageType.YAML && count > YamlBackend.RECOMMENDED_MAX_PLAYERS) {
            return Result.warn(value, Component.translatable(this.namespace + ".status.players-yaml",
                Argument.string("max", String.valueOf(YamlBackend.RECOMMENDED_MAX_PLAYERS))));
        }
        return Result.ok(value);
    }
}
