package de.drhadrian.oGraves.health;

import de.drhadrian.oGraves.grave.Grave;
import de.drhadrian.oGraves.grave.GraveService;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;

/** How many active and expired graves are loaded. */
public final class GravesCheck implements HealthCheck {

    private final String namespace;
    private final GraveService service;

    public GravesCheck(final String namespace, final GraveService service) {
        this.namespace = namespace;
        this.service = service;
    }

    @Override
    public String id() {
        return "graves";
    }

    @Override
    public Result run() {
        final long active = this.service.registry().all().stream().filter(Grave::isActive).count();
        final long expired = this.service.registry().all().size() - active;
        final Component value = Component.translatable(this.namespace + ".status.graves-value",
            Argument.string("active", String.valueOf(active)), Argument.string("expired", String.valueOf(expired)));
        if (this.service.storage().locked()) {
            return Result.fail(value, Component.translatable(this.namespace + ".status.graves-locked"));
        }
        return Result.ok(value);
    }
}
