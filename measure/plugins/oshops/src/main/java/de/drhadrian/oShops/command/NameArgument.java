package de.drhadrian.oShops.command;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import de.drhadrian.oShops.shop.Shop;
import de.drhadrian.oShops.shop.ShopService;
import de.drhadrian.oShops.text.Msg;
import io.papermc.paper.command.brigadier.MessageComponentSerializer;
import io.papermc.paper.command.brigadier.argument.CustomArgumentType;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.Locale;
import java.util.Objects;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Something picked by a one-word name, with suggestions: a world, or an item type. Paper's own
 * world and item arguments aren't used, so the tree also builds in tests (MockBukkit doesn't
 * implement them) and suggestions only offer what exists.
 */
public final class NameArgument<T> implements CustomArgumentType.Converted<T, String> {

    private final Function<String, @Nullable T> find;
    private final Supplier<Collection<String>> names;
    private final DynamicCommandExceptionType unknown;

    private NameArgument(final Function<String, @Nullable T> find, final Supplier<Collection<String>> names, final String errorKey) {
        this.find = find;
        this.names = names;
        this.unknown = new DynamicCommandExceptionType(name ->
            MessageComponentSerializer.message().serialize(Msg.of(errorKey, Argument.string("name", String.valueOf(name)))));
    }

    /** A loaded world by its folder name; suggests every loaded world. */
    public static NameArgument<World> world() {
        return new NameArgument<>(Bukkit::getWorld,
            () -> Bukkit.getWorlds().stream().map(World::getName).toList(), "oshops.staff.unknown-world");
    }

    /** Any item type by its name (e.g. {@code diamond}); suggests the items that shops sell right now. */
    public static NameArgument<Material> soldItem(final ShopService service) {
        return new NameArgument<>(NameArgument::itemType, () -> {
            final Collection<String> sold = new TreeSet<>();
            for (final Shop shop : service.registry().all()) {
                final ItemStack item = shop.item();
                if (item != null) {
                    sold.add(item.getType().getKey().getKey());
                }
            }
            return sold;
        }, "oshops.staff.unknown-item");
    }

    static @Nullable Material itemType(final String name) {
        final Material material = Material.matchMaterial(name.toLowerCase(Locale.ROOT));
        return material != null && material.isItem() && !material.isAir() ? material : null;
    }

    @Override
    public T convert(final String raw) throws CommandSyntaxException {
        final T found = this.find.apply(raw);
        if (found == null) {
            throw this.unknown.create(raw);
        }
        return found;
    }

    @Override
    public ArgumentType<String> getNativeType() {
        return StringArgumentType.word();
    }

    @Override
    public <S> CompletableFuture<Suggestions> listSuggestions(final CommandContext<S> context, final SuggestionsBuilder builder) {
        final String typed = builder.getRemainingLowerCase();
        this.names.get().stream().filter(Objects::nonNull)
            .filter(name -> name.toLowerCase(Locale.ROOT).startsWith(typed)).sorted().limit(50).forEach(builder::suggest);
        return builder.buildFuture();
    }
}
