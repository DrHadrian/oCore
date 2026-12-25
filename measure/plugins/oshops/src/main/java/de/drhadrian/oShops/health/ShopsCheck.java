package de.drhadrian.oShops.health;

import de.drhadrian.oShops.shop.ShopService;
import de.drhadrian.oShops.storage.StorageManager;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;

/** How many placed and packed shops are loaded. */
public final class ShopsCheck implements HealthCheck {

    private final String namespace;
    private final ShopService service;
    private final StorageManager storage;

    public ShopsCheck(final String namespace, final ShopService service, final StorageManager storage) {
        this.namespace = namespace;
        this.service = service;
        this.storage = storage;
    }

    @Override
    public String id() {
        return "shops";
    }

    @Override
    public Result run() {
        final Component value = Component.translatable(this.namespace + ".status.shops-value",
            Argument.string("shops", String.valueOf(this.service.registry().all().size())),
            Argument.string("packed", String.valueOf(this.service.packedShops().size())));
        if (this.storage.locked()) {
            return Result.fail(value, Component.translatable(this.namespace + ".status.shops-locked"));
        }
        return Result.ok(value);
    }
}
