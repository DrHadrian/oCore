package de.drhadrian.oShops.health;

import de.drhadrian.oShops.shop.Shop;
import de.drhadrian.oShops.shop.ShopService;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.block.Block;

import java.util.ArrayList;
import java.util.List;

/**
 * Shops that can't work as they are: in worlds that no longer exist, without their block (in loaded
 * chunks this thread owns; repaired by the next maintenance run), with an item that couldn't be read,
 * or stored with an unknown type. Read-only, runs on the thread that started the check.
 */
public final class IntegrityCheck implements HealthCheck {

    private final String namespace;
    private final ShopService service;

    public IntegrityCheck(final String namespace, final ShopService service) {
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
        int missingBlock = 0;
        for (final Shop shop : this.service.registry().all()) {
            if (shop.anchor().bukkitWorld() == null) {
                missingWorld++;
            } else if (shop.anchor().ownedHere()) {
                // Only blocks this thread may read (Folia: the region the check runs on; the rest is
                // checked every few seconds on its own region by the display maintenance).
                final Block block = shop.anchor().block();
                if (block == null || block.getType() != shop.type().material()) {
                    missingBlock++;
                }
            }
        }
        final int unreadable = this.service.unreadableShops().size();
        final int skipped = this.service.skippedShops();
        final List<Component> parts = new ArrayList<>();
        this.add(parts, missingWorld, "missing-world");
        this.add(parts, missingBlock, "missing-block");
        this.add(parts, unreadable, "unreadable");
        this.add(parts, skipped, "unknown-type");
        final int total = missingWorld + missingBlock + unreadable + skipped;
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
