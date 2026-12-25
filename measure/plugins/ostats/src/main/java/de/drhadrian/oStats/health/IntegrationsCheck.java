package de.drhadrian.oStats.health;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * The optional plugins oStats works with: PlaceholderAPI (placeholders) and oShops (shop stats).
 * Warns when oShops is installed but couldn't be connected (an API version that doesn't fit).
 */
public final class IntegrationsCheck implements HealthCheck {

    private final String namespace;
    private final BooleanSupplier placeholders;
    private final BooleanSupplier shopsInstalled;
    private final BooleanSupplier shopsConnected;
    private final BooleanSupplier importing;

    /**
     * @param placeholders   the placeholders are registered with PlaceholderAPI
     * @param shopsInstalled oShops is enabled on the server
     * @param shopsConnected the shop stats count
     * @param importing      the oShops sales log is being imported
     */
    public IntegrationsCheck(final String namespace, final BooleanSupplier placeholders, final BooleanSupplier shopsInstalled,
                             final BooleanSupplier shopsConnected, final BooleanSupplier importing) {
        this.namespace = namespace;
        this.placeholders = placeholders;
        this.shopsInstalled = shopsInstalled;
        this.shopsConnected = shopsConnected;
        this.importing = importing;
    }

    @Override
    public String id() {
        return "integrations";
    }

    @Override
    public Result run() {
        final List<Component> parts = new ArrayList<>();
        if (this.placeholders.getAsBoolean()) {
            parts.add(Component.text("PlaceholderAPI"));
        }
        if (this.shopsConnected.getAsBoolean()) {
            parts.add(this.importing.getAsBoolean() ? Component.translatable(this.namespace + ".status.integrations-importing")
                : Component.text("oShops"));
        }
        final Component value = parts.isEmpty() ? Component.translatable(this.namespace + ".status.integrations-none")
            : Component.join(JoinConfiguration.separator(Component.text(", ")), parts);
        if (this.shopsInstalled.getAsBoolean() && !this.shopsConnected.getAsBoolean()) {
            return Result.warn(value, Component.translatable(this.namespace + ".status.integrations-oshops"));
        }
        return Result.ok(value);
    }
}
