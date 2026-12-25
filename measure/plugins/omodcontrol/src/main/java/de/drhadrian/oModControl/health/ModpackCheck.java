package de.drhadrian.oModControl.health;

import de.drhadrian.oModControl.pack.PackService;
import de.drhadrian.oModControl.pack.PackSettings;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;

/** The modpack: its version and size, and what keeps it from being built or published. */
public final class ModpackCheck implements HealthCheck {

    private final String namespace;
    private final PackService packs;

    public ModpackCheck(final String namespace, final PackService packs) {
        this.namespace = namespace;
        this.packs = packs;
    }

    @Override
    public String id() {
        return "modpack";
    }

    @Override
    public Result run() {
        final int count = this.packs.files().size();
        if (count == 0) {
            return Result.ok(Component.translatable(this.namespace + ".status.modpack-empty"));
        }
        final Component value = Component.translatable(this.namespace + ".status.modpack-value", Argument.string("version", this.packs.version()),
            Argument.string("count", String.valueOf(count)));
        final PackSettings settings = this.packs.settings();
        if (settings.fabricLoader().isEmpty()) {
            return Result.warn(value, Component.translatable(this.namespace + ".status.modpack-no-loader"));
        }
        if (!settings.modrinthProject().isEmpty() && settings.token().isEmpty()) {
            return Result.warn(value, Component.translatable(this.namespace + ".status.modpack-no-token"));
        }
        if (!this.packs.lastProblem().isEmpty()) {
            return Result.warn(value, Component.translatable(this.namespace + ".status.modpack-problem",
                Argument.string("problem", this.packs.lastProblem())));
        }
        return Result.ok(value);
    }
}
