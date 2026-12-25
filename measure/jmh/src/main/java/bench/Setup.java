package bench;

import de.drhadrian.oStats.text.Lang;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.translation.MiniMessageTranslationStore;
import net.kyori.adventure.translation.GlobalTranslator;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.slf4j.helpers.NOPLogger;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/** The real oStats language files and classes, without a server. */
final class Setup {

    private Setup() {
    }

    static String resource(final String name) {
        try (InputStream in = Lang.class.getResourceAsStream("/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** As much of a plugin as Lang needs. */
    static Plugin plugin(final File dataFolder) {
        return (Plugin) Proxy.newProxyInstance(Setup.class.getClassLoader(), new Class<?>[]{Plugin.class}, (proxy, method, args) ->
            switch (method.getName()) {
                case "getDataFolder" -> dataFolder;
                case "getResource" -> Lang.class.getResourceAsStream("/" + args[0]);
                case "getSLF4JLogger" -> NOPLogger.NOP_LOGGER;
                case "saveResource" -> {
                    final Path target = dataFolder.toPath().resolve((String) args[0]);
                    Files.createDirectories(target.getParent());
                    Files.writeString(target, resource((String) args[0]));
                    yield null;
                }
                default -> throw new UnsupportedOperationException(method.toString());
            });
    }

    static File tempFolder() {
        try {
            return Files.createTempDirectory("measure").toFile();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static YamlConfiguration yaml(final String text) {
        final YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.loadFromString(text);
        } catch (final Exception e) {
            throw new IllegalStateException(e);
        }
        return yaml;
    }

    /** Stores like the ones the other six plugins register: same size as ours, other keys. */
    static void otherPlugins(final int count) {
        for (int i = 0; i < count; i++) {
            final MiniMessageTranslationStore store = MiniMessageTranslationStore.create(Key.key("other" + i, "lang"), MiniMessage.miniMessage());
            store.defaultLocale(Locale.ENGLISH);
            for (final String language : List.of("en", "de")) {
                final YamlConfiguration yaml = yaml(resource("lang/" + language + ".yml"));
                for (final String key : yaml.getKeys(true)) {
                    if (yaml.isString(key)) {
                        store.register("other" + i + key.substring("ostats".length()), Locale.of(language), yaml.getString(key));
                    }
                }
            }
            GlobalTranslator.translator().addSource(store);
        }
    }
}
