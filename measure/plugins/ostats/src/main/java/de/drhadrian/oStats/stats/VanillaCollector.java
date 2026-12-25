package de.drhadrian.oStats.stats;

import de.drhadrian.oStats.storage.StatKey;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.Statistic;
import org.bukkit.advancement.Advancement;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

/**
 * Reads a player's vanilla statistics into oStats' stat names, in one pass: the curated stats, the
 * full lists (only values above zero) and the number of advancements done. Only on the player's own
 * thread (the statistic API reads the player's live data; on Folia several players are read at once
 * on different threads, so the shared lists are thread-safe). Only switched-on stats are read.
 *
 * <p>The block, item and mob lists are built once; one that throws for some material (a version
 * difference) is dropped from the list and logged once instead of failing every time.
 */
public final class VanillaCollector {

    /** One vanilla play tick in milliseconds. */
    static final long MILLIS_PER_TICK = 50;

    /** A curated stat read from one plain vanilla statistic. */
    private record Plain(String key, Statistic statistic, long factor) {
    }

    private static final List<Plain> PLAIN = List.of(
        new Plain("combat.deaths", Statistic.DEATHS, 1),
        new Plain("combat.mob-kills", Statistic.MOB_KILLS, 1),
        new Plain("combat.player-kills", Statistic.PLAYER_KILLS, 1),
        new Plain("combat.damage-dealt", Statistic.DAMAGE_DEALT, 1),
        new Plain("combat.damage-taken", Statistic.DAMAGE_TAKEN, 1),
        new Plain("combat.longest-life", Statistic.TIME_SINCE_DEATH, MILLIS_PER_TICK),
        new Plain("travel.walk", Statistic.WALK_ONE_CM, 1),
        new Plain("travel.sprint", Statistic.SPRINT_ONE_CM, 1),
        new Plain("travel.boat", Statistic.BOAT_ONE_CM, 1),
        new Plain("travel.horse", Statistic.HORSE_ONE_CM, 1),
        new Plain("travel.elytra", Statistic.AVIATE_ONE_CM, 1),
        new Plain("travel.minecart", Statistic.MINECART_ONE_CM, 1),
        new Plain("travel.jumps", Statistic.JUMP, 1),
        new Plain("life.fish", Statistic.FISH_CAUGHT, 1),
        new Plain("life.trades", Statistic.TRADED_WITH_VILLAGER, 1),
        new Plain("life.animals-bred", Statistic.ANIMALS_BRED, 1),
        new Plain("life.sleeps", Statistic.SLEEP_IN_BED, 1),
        new Plain("life.raids-won", Statistic.RAID_WIN, 1),
        new Plain("life.enchants", Statistic.ITEM_ENCHANTED, 1));

    /** Swimming in every form. */
    private static final List<Statistic> SWIM = List.of(Statistic.SWIM_ONE_CM, Statistic.WALK_ON_WATER_ONE_CM, Statistic.WALK_UNDER_WATER_ONE_CM);
    private static final List<Material> DIAMONDS = List.of(Material.DIAMOND_ORE, Material.DEEPSLATE_DIAMOND_ORE);

    private final Logger logger;
    /** Every distance statistic except falling: the total distance travelled. */
    private final List<Statistic> distances = new CopyOnWriteArrayList<>();
    private final List<Material> blocks = new CopyOnWriteArrayList<>();
    private final List<Material> items = new CopyOnWriteArrayList<>();
    /** Items that can break from use (only these have a "used up" value). */
    private final List<Material> damageable = new CopyOnWriteArrayList<>();
    private final List<EntityType> entities = new CopyOnWriteArrayList<>();
    /** Advancements that are shown in the advancement screen (recipes aren't). */
    private volatile List<Advancement> advancements = List.of();

    public VanillaCollector(final Logger logger) {
        this.logger = logger;
        // Built in plain lists, then copied once (copy-on-write lists are slow to fill one by one).
        final List<Statistic> distances = new ArrayList<>();
        final List<Material> blocks = new ArrayList<>();
        final List<Material> items = new ArrayList<>();
        final List<Material> damageable = new ArrayList<>();
        final List<EntityType> entities = new ArrayList<>();
        for (final Statistic statistic : Statistic.values()) {
            if (statistic.getType() == Statistic.Type.UNTYPED && statistic.name().endsWith("_ONE_CM") && statistic != Statistic.FALL_ONE_CM) {
                distances.add(statistic);
            }
        }
        for (final Material material : Material.values()) {
            if (material.isLegacy()) {
                continue;
            }
            if (material.isBlock()) {
                blocks.add(material);
            }
            if (material.isItem()) {
                items.add(material);
                if (damageable(material)) {
                    damageable.add(material);
                }
            }
        }
        for (final EntityType type : EntityType.values()) {
            if (type != EntityType.UNKNOWN && type.isAlive()) {
                entities.add(type);
            }
        }
        this.distances.addAll(distances);
        this.blocks.addAll(blocks);
        this.items.addAll(items);
        this.damageable.addAll(damageable);
        this.entities.addAll(entities);
    }

    private static boolean damageable(final Material material) {
        try {
            return material.getMaxDurability() > 0;
        } catch (final RuntimeException e) {
            return true; // unknown here: read it like every other item
        }
    }

    /** Builds the list of shown advancements again (on enable and reload; datapacks may change them). */
    public void loadAdvancements() {
        final List<Advancement> out = new ArrayList<>();
        try {
            final Iterator<Advancement> all = Bukkit.advancementIterator();
            while (all.hasNext()) {
                final Advancement advancement = all.next();
                if (advancement.getDisplay() != null) {
                    out.add(advancement);
                }
            }
        } catch (final RuntimeException e) {
            this.logger.warn("Advancements can't be read on this server, so they are not counted: " + e.getMessage());
        }
        this.advancements = List.copyOf(out);
    }

    /** How many advancements can be done (for "x of y"). */
    public int advancementCount() {
        return this.advancements.size();
    }

    /**
     * The player's current values for every switched-on stat this collector reads.
     *
     * @param enabled whether a config switch (e.g. {@code combat.deaths}, {@code lists.mined}) is on
     */
    public Map<String, Long> collect(final Player player, final Predicate<String> enabled) {
        final Map<String, Long> out = new HashMap<>();
        for (final Plain plain : PLAIN) {
            if (enabled.test(plain.key())) {
                out.put(plain.key(), (long) player.getStatistic(plain.statistic()) * plain.factor());
            }
        }
        if (enabled.test("travel.swim")) {
            long swim = 0;
            for (final Statistic statistic : SWIM) {
                swim += player.getStatistic(statistic);
            }
            out.put("travel.swim", swim);
        }
        if (enabled.test("travel.total")) {
            long total = 0;
            for (final Statistic statistic : this.distances) {
                total += player.getStatistic(statistic);
            }
            out.put("travel.total", total);
        }

        // One pass per list; the curated sums come from the same values.
        final Map<ListType, Boolean> lists = new EnumMap<>(ListType.class);
        for (final ListType type : ListType.values()) {
            lists.put(type, enabled.test(type.setting()));
        }
        if (lists.get(ListType.MINED) || enabled.test("mining.blocks") || enabled.test("mining.diamonds")
            || enabled.test("mining.ancient-debris")) {
            long mined = 0;
            long diamonds = 0;
            long debris = 0;
            for (final Material block : List.copyOf(this.blocks)) {
                final long value = this.read(player, Statistic.MINE_BLOCK, block, this.blocks);
                if (value <= 0) {
                    continue;
                }
                mined += value;
                if (DIAMONDS.contains(block)) {
                    diamonds += value;
                } else if (block == Material.ANCIENT_DEBRIS) {
                    debris += value;
                }
                if (lists.get(ListType.MINED)) {
                    put(out, ListType.MINED, block.getKey().getKey(), value);
                }
            }
            putIf(out, enabled, "mining.blocks", mined);
            putIf(out, enabled, "mining.diamonds", diamonds);
            putIf(out, enabled, "mining.ancient-debris", debris);
        }
        if (lists.get(ListType.CRAFTED) || enabled.test("mining.crafted")) {
            long crafted = 0;
            for (final Material item : List.copyOf(this.items)) {
                final long value = this.read(player, Statistic.CRAFT_ITEM, item, this.items);
                if (value > 0) {
                    crafted += value;
                    if (lists.get(ListType.CRAFTED)) {
                        put(out, ListType.CRAFTED, item.getKey().getKey(), value);
                    }
                }
            }
            putIf(out, enabled, "mining.crafted", crafted);
        }
        if (lists.get(ListType.USED) || enabled.test("mining.placed")) {
            long placed = 0;
            for (final Material item : List.copyOf(this.items)) {
                final long value = this.read(player, Statistic.USE_ITEM, item, this.items);
                if (value > 0) {
                    if (item.isBlock()) {
                        placed += value; // using a block item means placing it
                    }
                    if (lists.get(ListType.USED)) {
                        put(out, ListType.USED, item.getKey().getKey(), value);
                    }
                }
            }
            putIf(out, enabled, "mining.placed", placed);
        }
        for (final ListType type : List.of(ListType.BROKEN, ListType.PICKED_UP, ListType.DROPPED)) {
            if (lists.get(type)) {
                final List<Material> candidates = type == ListType.BROKEN ? this.damageable : this.items;
                for (final Material item : List.copyOf(candidates)) {
                    final long value = this.read(player, type.statistic(), item, candidates);
                    if (value > 0) {
                        put(out, type, item.getKey().getKey(), value);
                    }
                }
            }
        }
        for (final ListType type : List.of(ListType.KILLED, ListType.KILLED_BY)) {
            if (lists.get(type)) {
                for (final EntityType entity : List.copyOf(this.entities)) {
                    final long value = this.read(player, type.statistic(), entity);
                    if (value > 0) {
                        put(out, type, entity.getKey().getKey(), value);
                    }
                }
            }
        }
        if (enabled.test("explore.advancements") && !this.advancements.isEmpty()) {
            long done = 0;
            for (final Advancement advancement : this.advancements) {
                if (player.getAdvancementProgress(advancement).isDone()) {
                    done++;
                }
            }
            out.put("explore.advancements", done);
        }
        return out;
    }

    private static void putIf(final Map<String, Long> out, final Predicate<String> enabled, final String key, final long value) {
        if (enabled.test(key)) {
            out.put(key, value);
        }
    }

    private static void put(final Map<String, Long> out, final ListType type, final String id, final long value) {
        final String key = type.prefix() + id;
        if (StatKey.valid(key)) {
            out.put(key, value);
        }
    }

    /** A material statistic; a material the server refuses is dropped from {@code list} for good. */
    private long read(final Player player, final Statistic statistic, final Material material, final List<Material> list) {
        try {
            return player.getStatistic(statistic, material);
        } catch (final IllegalArgumentException e) {
            list.remove(material);
            this.logger.warn("Skipping " + material.getKey() + " for " + statistic + ": " + e.getMessage());
            return 0;
        }
    }

    private long read(final Player player, final Statistic statistic, final EntityType entity) {
        try {
            return player.getStatistic(statistic, entity);
        } catch (final IllegalArgumentException e) {
            this.entities.remove(entity);
            this.logger.warn("Skipping " + entity.getKey() + " for " + statistic + ": " + e.getMessage());
            return 0;
        }
    }
}
