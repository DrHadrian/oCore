package de.drhadrian.oShops.storage;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Shops that were picked up and wait to be placed again (written through {@link ShopRepository#pack}). */
public interface PackedShopRepository {

    CompletableFuture<List<PackedShopRecord>> findAll();

    CompletableFuture<Void> delete(UUID packedId);

    CompletableFuture<Long> count();
}
