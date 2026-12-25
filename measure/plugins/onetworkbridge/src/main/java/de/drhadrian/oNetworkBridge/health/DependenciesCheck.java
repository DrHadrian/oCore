package de.drhadrian.oNetworkBridge.health;

import net.kyori.adventure.text.Component;

/**
 * oNetworkBridge needs no other plugin and no library beyond what Paper and Folia ship; its partner
 * is oNetwork on the Velocity proxy (shown by the proxy channel check).
 */
public final class DependenciesCheck implements HealthCheck {

    private final String namespace;

    public DependenciesCheck(final String namespace) {
        this.namespace = namespace;
    }

    @Override
    public String id() {
        return "dependencies";
    }

    @Override
    public Result run() {
        return Result.ok(Component.translatable(this.namespace + ".status.dependencies-none"));
    }
}
