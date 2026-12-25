package de.drhadrian.oStats.stats;

/**
 * The stat names oStats stores. Times are in milliseconds. Names follow
 * {@link de.drhadrian.oStats.storage.StatKey}; once released, a name never changes (it is stored and
 * will be part of the web API).
 */
public final class StatKeys {

    /** Time online while active. */
    public static final String PLAYTIME_ACTIVE = "playtime.active";
    /** Time online while AFK. */
    public static final String PLAYTIME_AFK = "playtime.afk";
    /** Days the player was online at least once. */
    public static final String DAYS_PLAYED = "days.played";
    /** Days in a row, as of the last day played (shown as 0 once a day was missed). */
    public static final String STREAK = "days.streak";
    /** The longest streak so far. */
    public static final String BEST_STREAK = "days.best-streak";

    /** oShops, as a seller: trades sold (each trade: the shop's amount for its price). */
    public static final String SHOP_SALES = "shops.sales";
    /** oShops, as a seller: items sold. */
    public static final String SHOP_ITEMS_SOLD = "shops.items-sold";
    /** oShops, as a seller: different players who bought from the player's shops. */
    public static final String SHOP_CUSTOMERS = "shops.customers";
    /** oShops: shops the player owns now. */
    public static final String SHOP_OWNED = "shops.owned";
    /** oShops, as a buyer: trades bought. */
    public static final String SHOP_PURCHASES = "shops.purchases";
    /** oShops, as a buyer: items bought. */
    public static final String SHOP_ITEMS_BOUGHT = "shops.items-bought";
    /**
     * oShops: per seller, trades bought by one customer ({@code customer.<buyer uuid>}); counts the
     * different customers. Not shown anywhere.
     */
    public static final String CUSTOMER = "customer.";

    private StatKeys() {
    }
}
