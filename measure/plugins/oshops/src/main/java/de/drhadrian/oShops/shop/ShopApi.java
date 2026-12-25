package de.drhadrian.oShops.shop;

import de.drhadrian.oShops.api.OShopsApi;
import de.drhadrian.oShops.api.Sale;
import de.drhadrian.oShops.storage.RecordType;
import de.drhadrian.oShops.storage.StorageException;
import de.drhadrian.oShops.storage.StorageManager;
import de.drhadrian.oShops.storage.TransactionRecord;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/** oShops' side of {@link OShopsApi}: answers from the loaded shops and the sales log. */
public final class ShopApi implements OShopsApi {

    /** Most sales one call returns. */
    public static final int MAX_LIMIT = 1_000;

    private final ShopRegistry registry;
    private final StorageManager storage;
    private final Executor globalThread;

    public ShopApi(final ShopRegistry registry, final StorageManager storage, final Executor globalThread) {
        this.registry = registry;
        this.storage = storage;
        this.globalThread = globalThread;
    }

    @Override
    public int version() {
        return VERSION;
    }

    @Override
    public Map<UUID, Integer> shopsPerOwner() {
        final Map<UUID, Integer> out = new HashMap<>();
        for (final Shop shop : this.registry.all()) {
            out.merge(shop.owner(), 1, Integer::sum);
        }
        return Map.copyOf(out);
    }

    @Override
    public CompletableFuture<List<Sale>> sales(final int offset, final int limit) {
        if (offset < 0 || limit < 1) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("offset must be at least 0 and limit at least 1"));
        }
        if (this.storage.locked()) {
            return CompletableFuture.failedFuture(new StorageException(this.storage.lockReason()));
        }
        final CompletableFuture<List<TransactionRecord>> rows = this.storage.backend().read(RecordType.TRANSACTIONS, offset,
            Math.min(limit, MAX_LIMIT));
        final CompletableFuture<List<Sale>> result = new CompletableFuture<>();
        // Items are read on the global thread.
        rows.whenComplete((list, error) -> this.globalThread.execute(() -> {
            if (error != null) {
                result.completeExceptionally(error);
                return;
            }
            try {
                final List<Sale> out = new ArrayList<>(list.size());
                for (final TransactionRecord row : list) {
                    out.add(new Sale(row.id(), row.time(), row.shopId(), row.owner(), row.buyer(), row.buyerName(), item(row.item()),
                        row.itemAmount(), item(row.currency()), row.priceTotal(), row.trades()));
                }
                result.complete(List.copyOf(out));
            } catch (final RuntimeException e) {
                result.completeExceptionally(e);
            }
        }));
        return result;
    }

    private static @Nullable ItemStack item(final byte @Nullable [] bytes) {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        try {
            return ItemStack.deserializeBytes(bytes).asOne();
        } catch (final RuntimeException e) {
            return null; // e.g. an item a removed datapack added
        }
    }
}
