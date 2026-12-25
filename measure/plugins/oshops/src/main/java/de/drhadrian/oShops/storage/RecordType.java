package de.drhadrian.oShops.storage;

import org.jspecify.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.List;
import java.util.function.Function;

/**
 * One kind of stored data, as seen by the storage migration: how records are identified and what
 * their content checksum is. Every backend can count, read (ordered by {@link #key}) and import
 * every type in {@link #ALL}, so a new data type is migrated once it is listed here.
 */
public final class RecordType<R> {

    public static final RecordType<ShopRecord> SHOPS = new RecordType<>("shops", r -> r.id().toString(), r -> join(
        r.id(), r.owner(), r.ownerName(), r.type(), r.world(), r.x(), r.y(), r.z(), r.extX(), r.extY(), r.extZ(),
        b64(r.item()), r.amount(), b64(r.currency()), r.price(), r.createdAt(), r.frozen()));

    public static final RecordType<PackedShopRecord> PACKED_SHOPS = new RecordType<>("packed shops", r -> r.id().toString(), r -> join(
        r.id(), r.owner(), r.ownerName(), r.type(), b64(r.item()), r.amount(), b64(r.currency()), r.price(), r.createdAt(),
        r.frozen(), b64(r.contents()), r.packedAt(), r.packedBy()));

    public static final RecordType<TransactionRecord> TRANSACTIONS = new RecordType<>("transactions", r -> Long.toString(r.id()), r -> join(
        r.id(), r.shopId(), r.time(), r.buyer(), r.buyerName(), r.owner(), b64(r.item()), r.itemAmount(), b64(r.currency()),
        r.priceTotal(), r.trades(), r.world(), r.x(), r.y(), r.z()));

    public static final RecordType<NotificationRecord> NOTIFICATIONS = new RecordType<>("notifications", r -> Long.toString(r.id()), r -> join(
        r.id(), r.player(), r.message(), r.createdAt()));

    /** Every data type, in migration order. */
    public static final List<RecordType<?>> ALL = List.of(SHOPS, PACKED_SHOPS, TRANSACTIONS, NOTIFICATIONS);

    private final String name;
    private final Function<R, String> key;
    private final Function<R, String> fingerprint;

    private RecordType(final String name, final Function<R, String> key, final Function<R, String> fingerprint) {
        this.name = name;
        this.key = key;
        this.fingerprint = fingerprint;
    }

    /** Plain English name for logs and messages. */
    public String name() {
        return this.name;
    }

    /** The record's identity (shop id or log id). */
    public String key(final R record) {
        return this.key.apply(record);
    }

    /** SHA-256 over every field of the record. */
    public byte[] checksum(final R record) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(this.fingerprint.apply(record).getBytes(StandardCharsets.UTF_8));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }

    @Override
    public String toString() {
        return this.name;
    }

    private static String b64(final byte @Nullable [] bytes) {
        return bytes == null ? "-" : Base64.getEncoder().encodeToString(bytes);
    }

    /** Joins fields with a separator that can't be confused with field content (length-prefixed). */
    private static String join(final @Nullable Object... fields) {
        final StringBuilder out = new StringBuilder();
        for (final Object field : fields) {
            final String text = field == null ? "\u0000" : field.toString();
            out.append(text.length()).append(':').append(text).append('|');
        }
        return out.toString();
    }
}
