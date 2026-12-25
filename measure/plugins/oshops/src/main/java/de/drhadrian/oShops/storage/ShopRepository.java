package de.drhadrian.oShops.storage;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Placed shops. All methods are asynchronous and backend-agnostic. */
public interface ShopRepository {

    /** Every readable shop; unreadable entries are skipped with a warning. */
    CompletableFuture<List<ShopRecord>> findAll();

    /** Inserts or replaces the shop with this id. */
    CompletableFuture<Void> save(ShopRecord shop);

    CompletableFuture<Void> delete(UUID shopId);

    CompletableFuture<Long> count();

    /** Picks a shop up in one step: stores the packed shop and deletes the placed shop with the same id. */
    CompletableFuture<Void> pack(PackedShopRecord packed);

    /** Places a packed shop in one step: stores the shop and deletes the packed shop with the same id. */
    CompletableFuture<Void> unpack(ShopRecord placed);
}
