package de.drhadrian.oGraves.health;

import de.drhadrian.oGraves.storage.StorageType;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * The libraries the storage backends need, plus the optional plugins in use (CoreProtect). The SQLite
 * and MySQL drivers come with Paper and HikariCP is downloaded by Paper (plugin.yml {@code libraries}).
 * Only what the active storage type needs is required; the rest is only used by {@code storage migrate}.
 * A missing optional plugin is no problem.
 */
public final class DependenciesCheck implements HealthCheck {

    /** One library: display name, a class it contains, and the storage type that needs it. */
    public record Library(String name, String className, StorageType neededBy) {
    }

    public static final List<Library> LIBRARIES = List.of(
        new Library("SQLite", "org.sqlite.JDBC", StorageType.SQLITE),
        new Library("MySQL", "com.mysql.cj.jdbc.Driver", StorageType.MYSQL),
        new Library("HikariCP", "com.zaxxer.hikari.HikariDataSource", StorageType.MYSQL));

    private final String namespace;
    private final ClassLoader loader;
    private final Supplier<StorageType> activeType;
    private final List<Library> libraries;
    private final Supplier<List<String>> plugins;

    /** @param plugins the optional plugins that are installed, with their version (e.g. "CoreProtect 24.1") */
    public DependenciesCheck(final String namespace, final ClassLoader loader, final Supplier<StorageType> activeType,
                             final Supplier<List<String>> plugins) {
        this(namespace, loader, activeType, LIBRARIES, plugins);
    }

    DependenciesCheck(final String namespace, final ClassLoader loader, final Supplier<StorageType> activeType, final List<Library> libraries) {
        this(namespace, loader, activeType, libraries, List::of);
    }

    DependenciesCheck(final String namespace, final ClassLoader loader, final Supplier<StorageType> activeType, final List<Library> libraries,
                      final Supplier<List<String>> plugins) {
        this.namespace = namespace;
        this.loader = loader;
        this.activeType = activeType;
        this.libraries = libraries;
        this.plugins = plugins;
    }

    @Override
    public String id() {
        return "dependencies";
    }

    @Override
    public Result run() {
        final StorageType active = this.activeType.get();
        final List<String> present = new ArrayList<>();
        final List<String> missingRequired = new ArrayList<>();
        final List<String> missingOptional = new ArrayList<>();
        for (final Library library : this.libraries) {
            final Class<?> found = this.find(library.className());
            if (found != null) {
                final String version = found.getPackage() == null ? null : found.getPackage().getImplementationVersion();
                present.add(version == null ? library.name() : library.name() + " " + version);
            } else if (library.neededBy() == active) {
                missingRequired.add(library.name());
            } else {
                missingOptional.add(library.name());
            }
        }
        present.addAll(this.plugins.get());
        final Component value = present.isEmpty()
            ? Component.translatable(this.namespace + ".status.dependencies-none")
            : Component.text(String.join(", ", present));
        if (!missingRequired.isEmpty()) {
            return Result.fail(value, Component.translatable(this.namespace + ".status.dependencies-missing",
                Argument.string("names", String.join(", ", missingRequired)), Argument.string("type", active.displayName())));
        }
        if (!missingOptional.isEmpty()) {
            return Result.warn(value, Component.translatable(this.namespace + ".status.dependencies-optional",
                Argument.string("names", String.join(", ", missingOptional))));
        }
        return Result.ok(value);
    }

    private @Nullable Class<?> find(final String className) {
        try {
            return Class.forName(className, false, this.loader);
        } catch (final ClassNotFoundException | LinkageError e) {
            return null;
        }
    }
}
