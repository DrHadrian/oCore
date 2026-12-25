package de.drhadrian.oShops.shop;

import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.NamespacedKey;
import org.bukkit.inventory.ItemType;
import org.jspecify.annotations.Nullable;

import java.util.Locale;

/** Item types by name, through the item registry (guideline §2: no string enum lookups). */
public final class ItemTypes {

    private ItemTypes() {
    }

    /**
     * The item type for a name like {@code diamond}, {@code minecraft:diamond} or {@code DIAMOND},
     * or null if there is none (air is not an item). Also used for names that come from dialogs, so
     * anything unexpected just returns null.
     */
    public static @Nullable ItemType parse(final @Nullable String name) {
        if (name == null || name.isBlank() || name.length() > 128) {
            return null;
        }
        final NamespacedKey key = NamespacedKey.fromString(name.trim().replaceAll("\\s+", "_").toLowerCase(Locale.ROOT));
        if (key == null) {
            return null;
        }
        final ItemType type = RegistryAccess.registryAccess().getRegistry(RegistryKey.ITEM).get(key);
        return type == null || type == ItemType.AIR ? null : type;
    }
}
