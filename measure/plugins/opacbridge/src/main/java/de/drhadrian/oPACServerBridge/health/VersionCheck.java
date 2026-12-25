package de.drhadrian.oPACServerBridge.health;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;

import java.util.List;
import java.util.function.Supplier;

/** Plugin and server version; warns on Minecraft versions this release wasn't tested with. */
public final class VersionCheck implements HealthCheck {

    /** Minecraft versions this release was tested on. Update with every release. */
    public static final List<String> TESTED = List.of("26.3");

    private final String namespace;
    private final String pluginVersion;
    private final Supplier<String> serverName;
    private final Supplier<String> minecraftVersion;

    public VersionCheck(final String namespace, final String pluginVersion, final Supplier<String> serverName,
                        final Supplier<String> minecraftVersion) {
        this.namespace = namespace;
        this.pluginVersion = pluginVersion;
        this.serverName = serverName;
        this.minecraftVersion = minecraftVersion;
    }

    @Override
    public String id() {
        return "version";
    }

    @Override
    public Result run() {
        final String minecraft = this.minecraftVersion.get();
        final Component value = Component.translatable(this.namespace + ".status.version-value",
            Argument.string("version", this.pluginVersion), Argument.string("server", this.serverName.get() + " " + minecraft));
        if (TESTED.contains(minecraft)) {
            return Result.ok(value);
        }
        return Result.warn(value, Component.translatable(this.namespace + ".status.version-untested",
            Argument.string("versions", String.join(", ", TESTED))));
    }
}
