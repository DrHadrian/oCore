package de.drhadrian.oShops.shop;

import org.bukkit.Material;
import org.jspecify.annotations.Nullable;

import java.util.Locale;

public enum ShopType {
    CHEST(Material.CHEST),
    BARREL(Material.BARREL);

    private final Material material;

    ShopType(final Material material) {
        this.material = material;
    }

    public Material material() {
        return this.material;
    }

    public String id() {
        return this.name().toLowerCase(Locale.ROOT);
    }

    public static @Nullable ShopType fromId(final @Nullable String id) {
        if (id == null) {
            return null;
        }
        for (final ShopType type : values()) {
            if (type.id().equalsIgnoreCase(id)) {
                return type;
            }
        }
        return null;
    }

    public static @Nullable ShopType fromMaterial(final Material material) {
        for (final ShopType type : values()) {
            if (type.material == material) {
                return type;
            }
        }
        return null;
    }
}
