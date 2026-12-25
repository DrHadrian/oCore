package de.drhadrian.oShops.storage;

import java.util.UUID;

/**
 * One purchase in the sales log. {@code id} orders the log; it is 0 for a new record and assigned
 * by the storage when the record is added.
 */
public record TransactionRecord(
    long id, UUID shopId, long time, UUID buyer, String buyerName, UUID owner,
    byte[] item, int itemAmount, byte[] currency, int priceTotal, int trades,
    UUID world, int x, int y, int z
) {

    public TransactionRecord withId(final long newId) {
        return new TransactionRecord(newId, this.shopId, this.time, this.buyer, this.buyerName, this.owner,
            this.item, this.itemAmount, this.currency, this.priceTotal, this.trades, this.world, this.x, this.y, this.z);
    }
}
