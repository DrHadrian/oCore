package de.drhadrian.oShops.api;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * What oShops offers other plugins, registered in Bukkit's services manager while oShops is
 * enabled: {@code Bukkit.getServicesManager().load(OShopsApi.class)}. Sales are announced with
 * {@link ShopPurchaseEvent}. Every method may be called from any thread.
 *
 * <p>Other plugins compile against a copy of this package (it must stay identical) and check
 * {@link #version()} before using it.
 */
public interface OShopsApi {

    /** Raised on every change of the {@code api} package. */
    int VERSION = 1;

    /** The API version of the installed oShops; equal to {@link #VERSION} of the copy it was built with. */
    int version();

    /** How many shops each player owns right now (owners with at least one shop). */
    Map<UUID, Integer> shopsPerOwner();

    /**
     * Part of the sales log, oldest first ({@code offset} counts from the oldest sale). An empty
     * list means the end. Completes on the global thread (Paper: the main thread); fails when the
     * storage can't be read.
     */
    CompletableFuture<List<Sale>> sales(int offset, int limit);
}
