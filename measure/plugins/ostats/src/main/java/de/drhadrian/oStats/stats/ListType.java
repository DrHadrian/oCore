package de.drhadrian.oStats.stats;

import org.bukkit.Material;
import org.bukkit.Statistic;
import org.jspecify.annotations.Nullable;

/**
 * The full lists (one value per block, item or mob): the vanilla ones, and the shop lists counted
 * from oShops (what was earned and spent per currency item). Stored as {@code <prefix>.<id>}, e.g.
 * {@code mined.diamond_ore}; only values above zero are stored. Config switch:
 * {@code stats.lists.<id>}, for the shop lists {@code stats.shops.<id>}.
 */
public enum ListType {
    MINED("mined", Statistic.MINE_BLOCK, Material.IRON_PICKAXE),
    CRAFTED("crafted", Statistic.CRAFT_ITEM, Material.CRAFTING_TABLE),
    USED("used", Statistic.USE_ITEM, Material.STICK),
    BROKEN("broken", Statistic.BREAK_ITEM, Material.ANVIL),
    PICKED_UP("picked-up", Statistic.PICKUP, Material.HOPPER),
    DROPPED("dropped", Statistic.DROP, Material.DROPPER),
    KILLED("killed", Statistic.KILL_ENTITY, Material.ZOMBIE_HEAD),
    KILLED_BY("killed-by", Statistic.ENTITY_KILLED_BY, Material.SKELETON_SKULL),
    /** Currency items a seller earned with their shops (oShops). */
    EARNED("earned", null, Material.EMERALD),
    /** Currency items a buyer spent in shops (oShops). */
    SPENT("spent", null, Material.GOLD_NUGGET);

    private final String id;
    private final @Nullable Statistic statistic;
    private final Material icon;

    ListType(final String id, final @Nullable Statistic statistic, final Material icon) {
        this.id = id;
        this.statistic = statistic;
        this.icon = icon;
    }

    public String id() {
        return this.id;
    }

    /** The vanilla statistic; only for {@link #vanilla()} lists. */
    public Statistic statistic() {
        if (this.statistic == null) {
            throw new IllegalStateException(this.id + " is not a vanilla list");
        }
        return this.statistic;
    }

    /** Read from vanilla's statistics (not a shop list). */
    public boolean vanilla() {
        return this.statistic != null;
    }

    /** Counted from oShops; shown on the Shops page. */
    public boolean shop() {
        return this.statistic == null;
    }

    public Material icon() {
        return this.icon;
    }

    /** Stat names of this list start with this (including the dot). */
    public String prefix() {
        return this.id + ".";
    }

    /** The config switch: {@code lists.<id>}, for the shop lists {@code shops.<id>}. */
    public String setting() {
        return (this.shop() ? "shops." : "lists.") + this.id;
    }

    /** Entities rather than blocks or items. */
    public boolean entities() {
        return this == KILLED || this == KILLED_BY;
    }
}
