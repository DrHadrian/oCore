package de.drhadrian.oGraves.health;

import de.drhadrian.oGraves.grave.Grave;
import de.drhadrian.oGraves.grave.GraveService;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;

import java.util.ArrayList;
import java.util.List;

/**
 * Graves that can't work as they are: in worlds that no longer exist, with a missing or changed
 * tombstone (seen when their chunk loaded), with items that can't be read, or stored with an
 * unknown style or state. Read-only.
 */
public final class IntegrityCheck implements HealthCheck {

    private final String namespace;
    private final GraveService service;

    public IntegrityCheck(final String namespace, final GraveService service) {
        this.namespace = namespace;
        this.service = service;
    }

    @Override
    public String id() {
        return "integrity";
    }

    @Override
    public Result run() {
        int missingWorld = 0;
        int unreadable = 0;
        for (final Grave grave : this.service.registry().all()) {
            if (grave.base().bukkitWorld() == null) {
                missingWorld++;
            }
            if (grave.unreadable()) {
                unreadable++;
            }
        }
        final int broken = this.service.brokenGraves().size();
        final int skipped = this.service.skippedRows();
        final List<Component> parts = new ArrayList<>();
        this.add(parts, missingWorld, "missing-world");
        this.add(parts, broken, "missing-block");
        this.add(parts, unreadable, "unreadable");
        this.add(parts, skipped, "unknown");
        final int total = missingWorld + broken + unreadable + skipped;
        if (total == 0) {
            return Result.ok(Component.translatable(this.namespace + ".status.no-problems"));
        }
        final Component value = Component.translatable(this.namespace + (total == 1 ? ".status.problems-one" : ".status.problems"),
            Argument.string("count", String.valueOf(total)));
        return Result.warn(value, Reasons.join(parts, " · "));
    }

    private void add(final List<Component> parts, final int count, final String kind) {
        if (count > 0) {
            parts.add(Component.translatable(this.namespace + ".status.integrity-" + kind, Argument.string("count", String.valueOf(count))));
        }
    }
}
