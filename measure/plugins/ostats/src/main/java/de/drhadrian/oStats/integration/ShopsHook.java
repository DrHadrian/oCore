package de.drhadrian.oStats.integration;

import de.drhadrian.oShops.api.OShopsApi;
import de.drhadrian.oShops.api.Sale;
import de.drhadrian.oShops.api.ShopPurchaseEvent;
import de.drhadrian.oStats.Threads;
import de.drhadrian.oStats.stats.ShopStats;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * The only classes that touch oShops (its {@code api} package). Only used when oShops is enabled,
 * so its classes are never loaded without it; oStats compiles against a copy of the package
 * ({@code src/oshops-api}), at runtime oShops' own classes are used.
 */
public final class ShopsHook implements Listener, ShopStats.Source {

    private final OShopsApi api;
    private volatile @Nullable ShopStats stats;
    private volatile @Nullable Threads threads;

    private ShopsHook(final OShopsApi api) {
        this.api = api;
    }

    /**
     * The hook when oShops offers a compatible API (logged otherwise), else null. Call only when
     * oShops is enabled.
     */
    public static @Nullable ShopsHook connect(final Logger logger) {
        try {
            final OShopsApi api = Bukkit.getServicesManager().load(OShopsApi.class);
            if (api == null) {
                logger.warn("oShops is installed but offers no API (an older version?). Shop stats are off; update oShops to 1.1 or newer.");
                return null;
            }
            if (api.version() != OShopsApi.VERSION) {
                logger.warn("oShops offers API version " + api.version() + ", but this oStats needs version " + OShopsApi.VERSION
                    + ". Shop stats are off; update the older of the two plugins.");
                return null;
            }
            return new ShopsHook(api);
        } catch (final RuntimeException | LinkageError e) {
            logger.warn("Could not connect to oShops (an incompatible version?), shop stats are off: " + e);
            return null;
        }
    }

    /** Where the sales go; they are counted on the global thread, which owns oStats' state. */
    public void stats(final ShopStats shopStats, final Threads threads) {
        this.threads = threads;
        this.stats = shopStats;
    }

    /** The item id oStats stores, like {@code diamond}; null for nothing. */
    static @Nullable String id(final @Nullable ItemStack item) {
        return item == null || item.getType().isAir() ? null : item.getType().getKey().getKey();
    }

    /** Comes on the buyer's thread (Folia: their region's): read here, counted on the global thread. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onPurchase(final ShopPurchaseEvent event) {
        final ShopStats target = this.stats;
        final Threads where = this.threads;
        if (target == null || where == null) {
            return;
        }
        final ShopStats.Sale sale = new ShopStats.Sale(event.time(), event.owner(), event.buyer().getUniqueId(), id(event.item()),
            event.items(), id(event.currency()), event.price(), event.trades());
        where.onGlobal(() -> target.sale(sale));
    }

    @Override
    public Map<java.util.UUID, Integer> shopsPerOwner() {
        return this.api.shopsPerOwner();
    }

    @Override
    public CompletableFuture<List<ShopStats.Sale>> sales(final int offset, final int limit) {
        return this.api.sales(offset, limit).thenApply(sales -> {
            final List<ShopStats.Sale> out = new ArrayList<>(sales.size());
            for (final Sale sale : sales) {
                out.add(new ShopStats.Sale(sale.time(), sale.owner(), sale.buyer(), id(sale.item()), sale.items(), id(sale.currency()),
                    sale.price(), sale.trades()));
            }
            return out;
        });
    }
}
