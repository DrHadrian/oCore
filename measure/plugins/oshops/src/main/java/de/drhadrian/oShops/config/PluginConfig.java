package de.drhadrian.oShops.config;

import de.drhadrian.oShops.shop.ItemTypes;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.inventory.ItemType;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;

/**
 * Snapshot of config.yml values. Rebuilt on reload.
 */
public record PluginConfig(
    /** Language for stored text (item names, container titles, offline notifications). */
    java.util.Locale defaultLocale,
    /** Display name in the chat prefix ({@code Shops »}); plain text. */
    String prefixName,
    boolean breakRequiresEmpty,
    boolean chestRecipe,
    boolean barrelRecipe,
    List<ItemType> currencies,
    int maxAmountPerTrade,
    int maxPrice,
    int maxTradesPerPurchase,
    int maxShopsDefault,
    double maxDistance,
    boolean notifySales,
    boolean notifyLowStock,
    int lowStockThreshold,
    boolean notifyOutOfStock,
    boolean notifyFull,
    boolean spin,
    int spinPeriodTicks,
    float itemScale,
    float viewRange,
    /** {@code logging.coreprotect}: log purchases and shop pickups to CoreProtect when it is installed. */
    boolean logCoreProtect,
    /** {@code logging.files}: one line per action in {@code logs/YYYY-MM-DD.log}. */
    boolean logFiles,
    /** {@code logging.history}: store every sale in the sales log ({@code /shop sales}, shop history). */
    boolean logHistory,
    /** {@code logging.keep-days}: delete log files and sales older than this; 0 keeps them forever. */
    int keepDays,
    /** Invalid values found while loading, for the status check. Empty when everything was valid. */
    List<ConfigProblem> problems
) {

    /** Defaults, also used when a configured value is invalid. Keep in sync with config.yml. */
    private static final List<String> DEFAULT_CURRENCIES = List.of("diamond", "emerald", "iron_ingot", "gold_ingot",
        "netherite_ingot", "diamond_block", "emerald_block");

    /**
     * Reads and validates config.yml. Invalid values are reported (key, bad value, default used)
     * and replaced by their default; see {@link #problems()}.
     */
    public static PluginConfig load(final FileConfiguration c, final Logger logger) {
        final ConfigReader r = new ConfigReader(c, logger, "config.yml");
        final List<ItemType> currencies = new ArrayList<>();
        for (final String name : r.stringList("currencies", DEFAULT_CURRENCIES)) {
            final ItemType type = ItemTypes.parse(name);
            if (type == null) {
                r.problem("currencies", name, "an item name", "(entry skipped)");
                continue;
            }
            if (!currencies.contains(type)) {
                currencies.add(type);
            }
        }
        if (currencies.isEmpty()) {
            r.problem("currencies", "[]", "at least one valid item", "[diamond]");
            currencies.add(ItemType.DIAMOND);
        }
        final String rawLocale = r.string("default-locale", "de").trim();
        java.util.Locale defaultLocale = java.util.Locale.GERMAN;
        if (rawLocale.matches("[A-Za-z]{2,3}([_-][A-Za-z]{2})?")) {
            defaultLocale = java.util.Locale.forLanguageTag(rawLocale.replace('_', '-'));
        } else {
            r.problem("default-locale", rawLocale, "a language code like de, en or de_DE", "de");
        }
        String prefixName = r.string("prefix-name", "Shops").trim();
        if (prefixName.isEmpty() || prefixName.length() > 32) {
            r.problem("prefix-name", prefixName, "1 to 32 characters", "'Shops'");
            prefixName = "Shops";
        }
        final PluginConfig config = new PluginConfig(
            defaultLocale,
            prefixName,
            r.bool("breaking.require-empty", false),
            r.bool("recipes.chest", true),
            r.bool("recipes.barrel", true),
            List.copyOf(currencies),
            r.integer("limits.max-amount-per-trade", 64, 2, 1024),
            r.integer("limits.max-price", 64, 2, 1024),
            r.integer("limits.max-trades-per-purchase", 64, 1, 1024),
            r.integer("limits.max-shops", -1, v -> v >= -1, "-1 (no limit) or a whole number of 0 or more"),
            r.decimal("limits.max-distance", 8.0, 1.0, 64.0),
            r.bool("notifications.sales", true),
            r.bool("notifications.low-stock", true),
            r.integer("notifications.low-stock-threshold", 3, 0, 1_000_000),
            r.bool("notifications.out-of-stock", true),
            r.bool("notifications.shop-full", true),
            r.bool("display.spin", true),
            r.integer("display.spin-period-ticks", 40, 5, 400),
            (float) r.decimal("display.item-scale", 0.5, 0.1, 4.0),
            (float) r.decimal("display.view-range", 0.5, 0.05, 4.0),
            r.bool("logging.coreprotect", true),
            r.bool("logging.files", true),
            r.bool("logging.history", true),
            r.integer("logging.keep-days", 0, 0, 36_500),
            List.of()
        );
        return config.withProblems(r.problems());
    }

    private PluginConfig withProblems(final List<ConfigProblem> found) {
        return new PluginConfig(this.defaultLocale, this.prefixName, this.breakRequiresEmpty, this.chestRecipe, this.barrelRecipe, this.currencies,
            this.maxAmountPerTrade, this.maxPrice, this.maxTradesPerPurchase, this.maxShopsDefault, this.maxDistance,
            this.notifySales, this.notifyLowStock, this.lowStockThreshold, this.notifyOutOfStock, this.notifyFull,
            this.spin, this.spinPeriodTicks, this.itemScale, this.viewRange, this.logCoreProtect,
            this.logFiles, this.logHistory, this.keepDays, List.copyOf(found));
    }
}
