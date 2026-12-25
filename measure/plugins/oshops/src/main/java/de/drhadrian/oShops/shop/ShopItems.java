package de.drhadrian.oShops.shop;

import de.drhadrian.oShops.config.PluginConfig;
import de.drhadrian.oShops.text.ItemNames;
import de.drhadrian.oShops.text.Msg;
import de.drhadrian.oShops.text.Texts;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.ItemLore;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.RecipeChoice;
import org.bukkit.inventory.ShapelessRecipe;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The craftable "Shop Chest" / "Shop Barrel" items and their recipes.
 */
public final class ShopItems {

    private final Plugin plugin;
    private final Texts texts;
    private final NamespacedKey itemKey;
    private final NamespacedKey packedKey;
    private final ItemNames names;
    private final List<NamespacedKey> recipeKeys = new CopyOnWriteArrayList<>(); // changed on reload (global thread), read on join

    public ShopItems(final Plugin plugin, final Texts texts, final ItemNames names) {
        this.plugin = plugin;
        this.names = names;
        this.texts = texts;
        this.itemKey = new NamespacedKey(plugin, "shop_item");
        this.packedKey = new NamespacedKey(plugin, "packed_shop");
    }

    /** Items players keep look like vanilla items: the name white, the description grey (guideline §6). */
    private Component name(final Component text) {
        return this.texts.stored(text).color(NamedTextColor.WHITE);
    }

    private Component lore(final Component text) {
        return this.texts.stored(text).color(NamedTextColor.GRAY);
    }

    public ItemStack create(final ShopType type, final int amount) {
        final ItemStack stack = new ItemStack(type.material(), amount);
        // Stored on the item, so rendered in the server language (default-locale).
        stack.setData(DataComponentTypes.ITEM_NAME,
            this.name(Msg.of(type == ShopType.CHEST ? "oshops.item.chest-name" : "oshops.item.barrel-name")));
        stack.setData(DataComponentTypes.LORE, ItemLore.lore(List.of(
            this.lore(Msg.of("oshops.item.lore-place")),
            this.lore(Msg.of("oshops.item.lore-setup")),
            this.lore(Msg.of("oshops.item.lore-drops")))));
        stack.setData(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true);
        stack.editPersistentDataContainer(pdc -> pdc.set(this.itemKey, PersistentDataType.STRING, type.id()));
        return stack;
    }

    public @Nullable ShopType typeOf(final @Nullable ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return null;
        }
        final ShopType type = ShopType.fromId(stack.getPersistentDataContainer().get(this.itemKey, PersistentDataType.STRING));
        return type != null && type.material() == stack.getType() ? type : null;
    }

    /** The item staff get from /shop pickup. Only carries the id; everything else stays in the database. */
    public ItemStack createPacked(final PackedShop packed) {
        final ItemStack stack = new ItemStack(packed.type().material());
        final ItemStack item = packed.item();
        final ItemStack currency = packed.currency();
        final java.util.Locale locale = this.texts.defaultLocale();
        stack.setData(DataComponentTypes.ITEM_NAME,
            this.name(Msg.of("oshops.item.packed-name", Argument.string("owner", packed.ownerName()))));
        // Description, a blank line, then the details (guideline §6).
        final List<Component> lore = new ArrayList<>();
        lore.add(this.lore(Msg.of("oshops.item.packed-restore")));
        lore.add(Component.empty());
        if (item != null && currency != null) {
            lore.add(this.lore(Msg.of("oshops.item.packed-selling",
                Argument.component("items", this.texts.items(packed.amount(), this.names.of(item), locale)),
                Argument.component("price", this.texts.items(packed.price(), this.names.of(currency), locale)))));
        }
        lore.add(this.lore(Msg.of("oshops.item.packed-id", Argument.string("id", packed.id().toString().substring(0, 8)))));
        stack.setData(DataComponentTypes.LORE, ItemLore.lore(lore));
        stack.setData(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true);
        stack.setData(DataComponentTypes.MAX_STACK_SIZE, 1);
        stack.editPersistentDataContainer(pdc -> pdc.set(this.packedKey, PersistentDataType.STRING, packed.id().toString()));
        return stack;
    }

    public java.util.@Nullable UUID packedIdOf(final @Nullable ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return null;
        }
        final String raw = stack.getPersistentDataContainer().get(this.packedKey, PersistentDataType.STRING);
        if (raw == null) {
            return null;
        }
        try {
            return java.util.UUID.fromString(raw);
        } catch (final IllegalArgumentException e) {
            return null;
        }
    }

    /** Shop blocks and packed shops can't be sold through a shop. */
    public boolean isPluginItem(final @Nullable ItemStack stack) {
        return this.typeOf(stack) != null || this.packedIdOf(stack) != null;
    }

    public void registerRecipes(final PluginConfig config) {
        this.unregisterRecipes();
        if (config.chestRecipe()) {
            this.register(ShopType.CHEST);
        }
        if (config.barrelRecipe()) {
            this.register(ShopType.BARREL);
        }
    }

    private void register(final ShopType type) {
        final NamespacedKey key = new NamespacedKey(this.plugin, "shop_" + type.id());
        final ShapelessRecipe recipe = new ShapelessRecipe(key, this.create(type, 1));
        // ExactChoice: only a plain chest/barrel, so a shop block can't be "re-crafted" and eat another diamond.
        recipe.addIngredient(RecipeChoice.exactChoice(new ItemStack(type.material())));
        recipe.addIngredient(new RecipeChoice.MaterialChoice(Material.DIAMOND));
        Bukkit.addRecipe(recipe);
        this.recipeKeys.add(key);
    }

    public void unregisterRecipes() {
        for (final NamespacedKey key : this.recipeKeys) {
            Bukkit.removeRecipe(key);
        }
        this.recipeKeys.clear();
    }

    public void discover(final Player player) {
        if (!this.recipeKeys.isEmpty()) {
            player.discoverRecipes(this.recipeKeys);
        }
    }
}
