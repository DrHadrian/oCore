package de.drhadrian.oStats.stats;

import de.drhadrian.oStats.storage.StatDelta;
import de.drhadrian.oStats.storage.StatKey;
import de.drhadrian.oStats.storage.StorageBackend;
import de.drhadrian.oStats.storage.StorageException;
import de.drhadrian.oStats.storage.StorageManager;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;

/**
 * The shop stats, counted from oShops without depending on it (the hook translates its event and API
 * into {@link Sale} and {@link Source}). Global thread only.
 *
 * <ul>
 *   <li>A sale counts for the seller (sales, items sold, earned per currency, the customer) and the
 *       buyer (purchases, items bought, spent per currency), on the day it happened.</li>
 *   <li>Customers: per seller, {@code customer.<buyer>} counts the trades of each buyer; the number of
 *       customers is recounted from those (never added up), so it can't drift.</li>
 *   <li>Shops owned: taken from oShops regularly; only changes are written.</li>
 *   <li>History: on the first start with oShops, its sales log is imported once (all time only, no
 *       week/month, milestones granted silently): every sale before the hook started; later ones come
 *       as live sales. It's skipped when the storage already has shop stats (e.g. after a storage
 *       migration), so nothing is ever counted twice.</li>
 * </ul>
 */
public final class ShopStats {

    /** Storage meta key: set once the sales log was imported (or skipped). */
    public static final String META_KEY = "oshops_import";
    /** Sales read per page of the import. */
    static final int PAGE = 1_000;

    /** One sale. {@code item} and {@code currency}: item ids like {@code diamond}; null when unknown. */
    public record Sale(long time, UUID owner, UUID buyer, @Nullable String item, int items, @Nullable String currency, int price, int trades) {
    }

    /** What oShops offers. */
    public interface Source {
        /** Shops per owner right now (global thread). */
        Map<UUID, Integer> shopsPerOwner();

        /** Part of the sales log, oldest first; an empty list at the end. */
        CompletableFuture<List<Sale>> sales(int offset, int limit);
    }

    private final TrackingService tracking;
    private final Source source;
    private final Executor mainThread;
    private final LongSupplier clock;
    private final Logger logger;
    /** Sales before this belong to the import, later ones are live. */
    private final long since;
    /** Seller and buyer pairs known to be counted as customers already (saves recounting). */
    private final Set<String> knownPairs = new HashSet<>();
    private final Set<UUID> recounting = new HashSet<>();
    private final Map<UUID, Boolean> recountAgain = new HashMap<>();
    /** The stored number of shops per owner; null until read. */
    private @Nullable Map<UUID, Long> owned;
    private int generation;
    private boolean importing;

    public ShopStats(final TrackingService tracking, final Source source, final Executor mainThread, final LongSupplier clock, final Logger logger) {
        this.tracking = tracking;
        this.source = source;
        this.mainThread = mainThread;
        this.clock = clock;
        this.logger = logger;
        this.since = clock.getAsLong();
    }

    private StorageManager storage() {
        return this.tracking.storage();
    }

    /** Whether the import of the sales log runs right now (for the status). */
    public boolean importing() {
        return this.importing;
    }

    // ================================================================== starting

    /**
     * Reads what is needed from the storage and imports the sales log if that never happened. Call
     * before the first live sale can arrive (the storage answers in order, so the check sees no live
     * sale), and again after the storage changed.
     */
    public void start() {
        final int gen = ++this.generation;
        this.knownPairs.clear();
        this.owned = null;
        if (this.storage().locked()) {
            return;
        }
        this.storage().stats().valuesOf(StatKeys.SHOP_OWNED).whenComplete((values, error) -> this.mainThread.execute(() -> {
            if (gen != this.generation) {
                return;
            }
            if (error != null) {
                this.logger.error("Could not read the shops owned: " + StorageException.reason(error), error);
                return;
            }
            this.owned = new HashMap<>(values);
            this.pollOwned();
        }));
        if (!this.storage().writable()) {
            return;
        }
        final StorageBackend backend = this.storage().backend();
        final CompletableFuture<java.util.Optional<String>> done = backend.meta(META_KEY);
        final CompletableFuture<Map<UUID, Long>> sales = this.storage().stats().valuesOf(StatKeys.SHOP_SALES);
        final CompletableFuture<Map<UUID, Long>> purchases = this.storage().stats().valuesOf(StatKeys.SHOP_PURCHASES);
        CompletableFuture.allOf(done, sales, purchases).whenComplete((v, error) -> this.mainThread.execute(() -> {
            if (gen != this.generation) {
                return;
            }
            if (error != null) {
                this.logger.error("Could not check whether the oShops sales were imported: " + StorageException.reason(error), error);
                return;
            }
            if (done.join().isPresent()) {
                return;
            }
            if (!sales.join().isEmpty() || !purchases.join().isEmpty()) {
                backend.setMeta(META_KEY, "skipped " + Instant.ofEpochMilli(this.clock.getAsLong()) + ": the storage already had shop stats");
                return;
            }
            this.importing = true;
            this.logger.info("Importing the oShops sales log…");
            this.importPage(gen, 0, new Totals());
        }));
    }

    // ================================================================== live sales

    /** A sale that just happened. */
    public void sale(final Sale sale) {
        if (sale.time() < this.since) {
            return; // part of the import
        }
        final int day = this.tracking.days().dayOf(sale.time());
        final Totals totals = new Totals();
        totals.add(sale, day, true);
        totals.write(this.tracking, false);
        if (this.knownPairs.add(pair(sale.owner(), sale.buyer()))) {
            this.recount(sale.owner(), false);
        }
    }

    private static String pair(final UUID seller, final UUID buyer) {
        return seller + "/" + buyer;
    }

    /**
     * The seller's number of customers, recounted from the stored {@code customer.<buyer>} values
     * (read after everything written so far). One recount per seller at a time.
     */
    private void recount(final UUID seller, final boolean silent) {
        if (!this.tracking.enabled(StatKeys.SHOP_CUSTOMERS) || this.storage().locked()) {
            return;
        }
        if (!this.recounting.add(seller)) {
            this.recountAgain.merge(seller, silent, (a, b) -> a && b);
            return;
        }
        final int gen = this.generation;
        this.storage().stats().totals(seller).whenComplete((values, error) -> this.mainThread.execute(() -> {
            this.recounting.remove(seller);
            if (gen != this.generation) {
                this.recountAgain.remove(seller);
                return;
            }
            if (error != null) {
                this.logger.error("Could not count the customers of " + seller + ": " + StorageException.reason(error), error);
            } else {
                long customers = 0;
                for (final Map.Entry<String, Long> entry : values.entrySet()) {
                    if (entry.getKey().startsWith(StatKeys.CUSTOMER) && entry.getValue() > 0) {
                        customers++;
                    }
                }
                this.tracking.setValue(seller, StatKeys.SHOP_CUSTOMERS, customers, silent);
            }
            final Boolean again = this.recountAgain.remove(seller);
            if (again != null) {
                this.recount(seller, again);
            }
        }));
    }

    // ================================================================== shops owned

    /** Takes the shops per owner from oShops and writes what changed (the regular task). */
    public void pollOwned() {
        final Map<UUID, Long> stored = this.owned;
        if (stored == null || !this.storage().writable() || !this.tracking.enabled(StatKeys.SHOP_OWNED)) {
            return;
        }
        final Map<UUID, Integer> now = this.source.shopsPerOwner();
        final Set<UUID> everyone = new LinkedHashSet<>(stored.keySet());
        everyone.addAll(now.keySet());
        for (final UUID id : everyone) {
            final long count = now.getOrDefault(id, 0);
            if (count != stored.getOrDefault(id, 0L) && this.tracking.setValue(id, StatKeys.SHOP_OWNED, count, false)) {
                if (count == 0) {
                    stored.remove(id);
                } else {
                    stored.put(id, count);
                }
            }
        }
    }

    // ================================================================== import

    /** What a set of sales adds up to, per player. */
    private static final class Totals {
        final Map<UUID, Map<String, Long>> byPlayer = new HashMap<>();
        final Map<UUID, Integer> days = new HashMap<>();
        final Set<UUID> sellers = new HashSet<>();
        int day;
        boolean daily;
        int count;

        void add(final Sale sale, final int day, final boolean daily) {
            this.day = day;
            this.daily = daily;
            this.count++;
            final Map<String, Long> seller = this.byPlayer.computeIfAbsent(sale.owner(), k -> new HashMap<>());
            seller.merge(StatKeys.SHOP_SALES, (long) sale.trades(), Long::sum);
            seller.merge(StatKeys.SHOP_ITEMS_SOLD, (long) sale.items(), Long::sum);
            seller.merge(StatKeys.CUSTOMER + sale.buyer(), (long) sale.trades(), Long::sum);
            if (validId(sale.currency())) {
                seller.merge(ListType.EARNED.prefix() + sale.currency(), (long) sale.price(), Long::sum);
            }
            final Map<String, Long> buyer = this.byPlayer.computeIfAbsent(sale.buyer(), k -> new HashMap<>());
            buyer.merge(StatKeys.SHOP_PURCHASES, (long) sale.trades(), Long::sum);
            buyer.merge(StatKeys.SHOP_ITEMS_BOUGHT, (long) sale.items(), Long::sum);
            if (validId(sale.currency())) {
                buyer.merge(ListType.SPENT.prefix() + sale.currency(), (long) sale.price(), Long::sum);
            }
            this.sellers.add(sale.owner());
        }

        /** Writes everything; only the curated stats with history get the day (the lists and customers have none). */
        void write(final TrackingService tracking, final boolean silent) {
            this.byPlayer.forEach((id, stats) -> {
                final List<StatDelta> deltas = new ArrayList<>();
                stats.forEach((stat, amount) -> {
                    if (amount > 0) {
                        deltas.add(new StatDelta(id, stat, this.daily ? this.day : 0, amount, this.daily && StatCatalog.daily(stat)));
                    }
                });
                tracking.count(id, deltas, silent);
            });
        }
    }

    /** Item ids from oShops become part of a stat name: only valid ones are used. */
    private static boolean validId(final @Nullable String id) {
        return id != null && !id.isEmpty() && StatKey.valid(ListType.EARNED.prefix() + id) && StatKey.valid(ListType.SPENT.prefix() + id);
    }

    private void importPage(final int gen, final int offset, final Totals totals) {
        final CompletableFuture<List<Sale>> page;
        try {
            page = this.source.sales(offset, PAGE);
        } catch (final RuntimeException e) {
            this.importFailed(e);
            return;
        }
        page.whenComplete((sales, error) -> this.mainThread.execute(() -> {
            if (gen != this.generation) {
                this.importing = false;
                return;
            }
            if (error != null) {
                this.importFailed(error);
                return;
            }
            for (final Sale sale : sales) {
                if (sale.time() < this.since && sale.trades() > 0) {
                    totals.add(sale, 0, false);
                }
            }
            if (!sales.isEmpty()) {
                this.importPage(gen, offset + sales.size(), totals);
                return;
            }
            this.finishImport(totals);
        }));
    }

    private void importFailed(final Throwable error) {
        this.importing = false;
        this.logger.error("Could not import the oShops sales log: " + StorageException.reason(error)
            + ". Nothing was imported; it is tried again on the next start.", error);
    }

    private void finishImport(final Totals totals) {
        this.importing = false;
        if (!this.storage().writable()) {
            this.logger.warn("The oShops sales log wasn't imported: the storage can't take writes. It is tried again on the next start.");
            return;
        }
        totals.write(this.tracking, true);
        // Queued after the stats: once it is stored, they are too.
        this.storage().backend().setMeta(META_KEY, Instant.ofEpochMilli(this.clock.getAsLong()) + ": " + totals.count + " sales");
        for (final UUID seller : totals.sellers) {
            this.recount(seller, true);
        }
        this.logger.info("Imported " + totals.count + " sales from the oShops sales log.");
    }
}
