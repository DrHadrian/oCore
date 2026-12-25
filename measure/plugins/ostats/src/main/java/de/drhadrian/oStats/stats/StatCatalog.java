package de.drhadrian.oStats.stats;

import org.bukkit.Material;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Every stat oStats shows, with its page, unit, config switch and how it is counted. The order here
 * is the order on the profile. Stat names never change once released (they are stored and will be
 * part of the web API); names shown to players come from {@code ostats.stat.<name>}.
 */
public final class StatCatalog {

    /** How a stat is counted. */
    public enum Kind {
        /** Counted by oStats itself (playtime, days, streaks). */
        TRACKED,
        /** A vanilla counter, read from the player and stored as growth. */
        COUNTER,
        /** A vanilla value whose highest value so far is kept (longest life). */
        MAX,
        /** Counted by oStats from events (death causes, biomes and dimensions visited). */
        EVENT
    }

    /** Which way is better, for the compare arrows and the order of leaderboards. */
    public enum Better {
        /** More is better (most stats). */
        MORE,
        /** Less is better: deaths, damage taken, death causes. Their boards rank the fewest first. */
        LESS,
        /** Neither (AFK time, jumps): the arrow only says more or less. */
        NEUTRAL
    }

    /** Stats where less is better. */
    private static final Set<String> LESS_IS_BETTER = Set.of("combat.deaths", "combat.damage-taken");
    /** Stats where neither is better. */
    private static final Set<String> NEUTRAL = Set.of(StatKeys.PLAYTIME_AFK, "travel.jumps", StatKeys.SHOP_PURCHASES,
        StatKeys.SHOP_ITEMS_BOUGHT);

    /**
     * @param key      stored stat name
     * @param setting  config switch under {@code stats.} (several stats can share one)
     * @param daily    has week/month history
     */
    public record Definition(String key, StatCategory category, StatUnit unit, Kind kind, Material icon, String setting, boolean daily) {
    }

    /** Death cause groups, stored as {@code combat.deaths-by.<cause>}. */
    public static final List<String> DEATH_CAUSES = List.of("player", "mob", "fall", "fire", "drowning", "explosion", "void",
        "starvation", "suffocation", "freezing", "magic", "lightning", "other");

    public static final String DEATHS_BY = "combat.deaths-by.";
    public static final String DEATH_CAUSES_SETTING = "combat.death-causes";
    public static final String BIOME = "explore.biome.";
    public static final String DIMENSION = "explore.dimension.";
    /** Dimensions counted in "x of 3" (custom worlds count too, but aren't listed as missing). */
    public static final List<String> DIMENSIONS = List.of("normal", "nether", "the_end");

    private static final Map<String, Definition> BY_KEY = new LinkedHashMap<>();

    static {
        // Playtime (counted by oStats)
        tracked(StatKeys.PLAYTIME_ACTIVE, StatCategory.PLAYTIME, StatUnit.DURATION, Material.CLOCK, true);
        tracked(StatKeys.PLAYTIME_AFK, StatCategory.PLAYTIME, StatUnit.DURATION, Material.LIGHT_GRAY_BED, true);
        tracked(StatKeys.DAYS_PLAYED, StatCategory.PLAYTIME, StatUnit.COUNT, Material.SUNFLOWER, true);
        tracked(StatKeys.STREAK, StatCategory.PLAYTIME, StatUnit.COUNT, Material.CAMPFIRE, false);
        tracked(StatKeys.BEST_STREAK, StatCategory.PLAYTIME, StatUnit.COUNT, Material.SOUL_CAMPFIRE, false);
        // Combat
        counter("combat.deaths", StatCategory.COMBAT, StatUnit.COUNT, Material.SKELETON_SKULL);
        counter("combat.mob-kills", StatCategory.COMBAT, StatUnit.COUNT, Material.ZOMBIE_HEAD);
        counter("combat.player-kills", StatCategory.COMBAT, StatUnit.COUNT, Material.PLAYER_HEAD);
        counter("combat.damage-dealt", StatCategory.COMBAT, StatUnit.DAMAGE, Material.IRON_SWORD);
        counter("combat.damage-taken", StatCategory.COMBAT, StatUnit.DAMAGE, Material.SHIELD);
        add(new Definition("combat.longest-life", StatCategory.COMBAT, StatUnit.DURATION, Kind.MAX, Material.TOTEM_OF_UNDYING,
            "combat.longest-life", false));
        for (final String cause : DEATH_CAUSES) {
            add(new Definition(DEATHS_BY + cause, StatCategory.COMBAT, StatUnit.COUNT, Kind.EVENT, Material.WITHER_ROSE,
                DEATH_CAUSES_SETTING, false));
        }
        // Mining and building
        counter("mining.blocks", StatCategory.MINING, StatUnit.COUNT, Material.STONE);
        counter("mining.diamonds", StatCategory.MINING, StatUnit.COUNT, Material.DIAMOND_ORE);
        counter("mining.ancient-debris", StatCategory.MINING, StatUnit.COUNT, Material.ANCIENT_DEBRIS);
        counter("mining.crafted", StatCategory.MINING, StatUnit.COUNT, Material.CRAFTING_TABLE);
        counter("mining.placed", StatCategory.MINING, StatUnit.COUNT, Material.BRICKS);
        // Travel
        counter("travel.total", StatCategory.TRAVEL, StatUnit.DISTANCE, Material.FILLED_MAP);
        counter("travel.walk", StatCategory.TRAVEL, StatUnit.DISTANCE, Material.LEATHER_BOOTS);
        counter("travel.sprint", StatCategory.TRAVEL, StatUnit.DISTANCE, Material.GOLDEN_BOOTS);
        counter("travel.swim", StatCategory.TRAVEL, StatUnit.DISTANCE, Material.WATER_BUCKET);
        counter("travel.boat", StatCategory.TRAVEL, StatUnit.DISTANCE, Material.OAK_BOAT);
        counter("travel.horse", StatCategory.TRAVEL, StatUnit.DISTANCE, Material.SADDLE);
        counter("travel.elytra", StatCategory.TRAVEL, StatUnit.DISTANCE, Material.ELYTRA);
        counter("travel.minecart", StatCategory.TRAVEL, StatUnit.DISTANCE, Material.MINECART);
        counter("travel.jumps", StatCategory.TRAVEL, StatUnit.COUNT, Material.RABBIT_FOOT);
        // Life on the SMP
        counter("life.fish", StatCategory.LIFE, StatUnit.COUNT, Material.COD);
        counter("life.trades", StatCategory.LIFE, StatUnit.COUNT, Material.EMERALD);
        counter("life.animals-bred", StatCategory.LIFE, StatUnit.COUNT, Material.WHEAT);
        counter("life.sleeps", StatCategory.LIFE, StatUnit.COUNT, Material.RED_BED);
        counter("life.raids-won", StatCategory.LIFE, StatUnit.COUNT, Material.CROSSBOW);
        counter("life.enchants", StatCategory.LIFE, StatUnit.COUNT, Material.ENCHANTING_TABLE);
        // Exploring
        add(new Definition("explore.biomes", StatCategory.EXPLORING, StatUnit.COUNT, Kind.EVENT, Material.GRASS_BLOCK, "explore.biomes", false));
        add(new Definition("explore.dimensions", StatCategory.EXPLORING, StatUnit.COUNT, Kind.EVENT, Material.END_PORTAL_FRAME,
            "explore.dimensions", false));
        add(new Definition("explore.advancements", StatCategory.EXPLORING, StatUnit.COUNT, Kind.COUNTER, Material.KNOWLEDGE_BOOK,
            "explore.advancements", true));
        // Shops (counted from oShops)
        shop(StatKeys.SHOP_SALES, Material.EMERALD, true);
        shop(StatKeys.SHOP_ITEMS_SOLD, Material.CHEST, true);
        shop(StatKeys.SHOP_CUSTOMERS, Material.NAME_TAG, false);
        shop(StatKeys.SHOP_OWNED, Material.BARREL, false);
        shop(StatKeys.SHOP_PURCHASES, Material.GOLD_INGOT, true);
        shop(StatKeys.SHOP_ITEMS_BOUGHT, Material.HOPPER, true);
    }

    private static void shop(final String key, final Material icon, final boolean daily) {
        add(new Definition(key, StatCategory.SHOPS, StatUnit.COUNT, Kind.EVENT, icon, key, daily));
    }

    private StatCatalog() {
    }

    private static void add(final Definition definition) {
        BY_KEY.put(definition.key(), definition);
    }

    private static void tracked(final String key, final StatCategory category, final StatUnit unit, final Material icon, final boolean daily) {
        add(new Definition(key, category, unit, Kind.TRACKED, icon, key, daily));
    }

    private static void counter(final String key, final StatCategory category, final StatUnit unit, final Material icon) {
        add(new Definition(key, category, unit, Kind.COUNTER, icon, key, true));
    }

    /** Every stat with its own definition, in display order (death causes included, list entries not). */
    public static List<Definition> all() {
        return List.copyOf(BY_KEY.values());
    }

    public static @Nullable Definition get(final String key) {
        return BY_KEY.get(key);
    }

    /** The stats of one page, in display order. */
    public static List<Definition> of(final StatCategory category) {
        final List<Definition> out = new ArrayList<>();
        for (final Definition definition : BY_KEY.values()) {
            if (definition.category() == category) {
                out.add(definition);
            }
        }
        return out;
    }

    /** Every config switch under {@code stats.}, in config order: one per stat or group, then the lists. */
    public static Set<String> settings() {
        final Set<String> out = new LinkedHashSet<>();
        BY_KEY.values().forEach(d -> out.add(d.setting()));
        for (final ListType type : ListType.values()) {
            out.add(type.setting());
        }
        return Collections.unmodifiableSet(out);
    }

    /**
     * The config switch a stored stat belongs to: its definition's, a list's, or the biome and
     * dimension switches for single biomes and dimensions. Null for names oStats doesn't know.
     */
    public static @Nullable String settingOf(final String key) {
        final Definition definition = BY_KEY.get(key);
        if (definition != null) {
            return definition.setting();
        }
        if (key.startsWith(BIOME)) {
            return "explore.biomes";
        }
        if (key.startsWith(DIMENSION)) {
            return "explore.dimensions";
        }
        if (key.startsWith(StatKeys.CUSTOMER)) {
            return StatKeys.SHOP_CUSTOMERS;
        }
        for (final ListType type : ListType.values()) {
            if (key.startsWith(type.prefix())) {
                return type.setting();
            }
        }
        return null;
    }

    /** Whether a stored stat has week/month history. */
    public static boolean daily(final String key) {
        final Definition definition = BY_KEY.get(key);
        return definition != null && definition.daily();
    }

    public static Better better(final String key) {
        if (LESS_IS_BETTER.contains(key) || key.startsWith(DEATHS_BY)) {
            return Better.LESS;
        }
        return NEUTRAL.contains(key) ? Better.NEUTRAL : Better.MORE;
    }

    /**
     * Every stat with a leaderboard, in display order: the stats on the category pages (one board
     * each; the death causes are shown as one item there and get none). Whether a board is shown
     * also depends on its config switch.
     */
    public static List<Definition> boards() {
        final List<Definition> out = new ArrayList<>();
        for (final Definition definition : BY_KEY.values()) {
            if (!definition.key().startsWith(DEATHS_BY)) {
                out.add(definition);
            }
        }
        return out;
    }

    /** Whether the stat has a leaderboard. */
    public static boolean hasBoard(final String key) {
        final Definition definition = BY_KEY.get(key);
        return definition != null && !key.startsWith(DEATHS_BY);
    }

    /** Whether the highest value is kept instead of adding up. */
    public static boolean max(final String key) {
        final Definition definition = BY_KEY.get(key);
        return definition != null && definition.kind() == Kind.MAX;
    }
}
