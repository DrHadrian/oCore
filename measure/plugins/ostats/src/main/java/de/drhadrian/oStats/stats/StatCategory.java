package de.drhadrian.oStats.stats;

import org.bukkit.Material;

/** The pages of the profile, in display order. Lang key: {@code ostats.category.<id>}. */
public enum StatCategory {
    PLAYTIME("playtime", Material.CLOCK),
    COMBAT("combat", Material.IRON_SWORD),
    MINING("mining", Material.DIAMOND_PICKAXE),
    TRAVEL("travel", Material.LEATHER_BOOTS),
    LIFE("life", Material.FISHING_ROD),
    EXPLORING("exploring", Material.COMPASS),
    /** oShops: only shown while oShops is installed. */
    SHOPS("shops", Material.CHEST);

    private final String id;
    private final Material icon;

    StatCategory(final String id, final Material icon) {
        this.id = id;
        this.icon = icon;
    }

    public String id() {
        return this.id;
    }

    public Material icon() {
        return this.icon;
    }
}
