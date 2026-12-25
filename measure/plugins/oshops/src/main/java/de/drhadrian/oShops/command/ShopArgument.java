package de.drhadrian.oShops.command;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import de.drhadrian.oShops.shop.PackedShop;
import de.drhadrian.oShops.shop.Shop;
import de.drhadrian.oShops.shop.ShopService;
import de.drhadrian.oShops.text.Msg;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.MessageComponentSerializer;
import io.papermc.paper.command.brigadier.argument.CustomArgumentType;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.entity.Player;

import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * A shop (or a packed shop) by its id or the first 4+ characters of it, as shown in lists.
 * Suggests the short ids of existing shops.
 */
public final class ShopArgument<T> implements CustomArgumentType.Converted<T, String> {

    private static final DynamicCommandExceptionType UNKNOWN = new DynamicCommandExceptionType(id ->
        MessageComponentSerializer.message().serialize(Msg.of("oshops.staff.unknown-shop", Argument.string("id", String.valueOf(id)))));

    private final Function<String, T> find;
    /** The ids to suggest, for the command source (a {@code CommandSourceStack}). */
    private final Function<Object, Collection<UUID>> ids;

    private ShopArgument(final Function<String, T> find, final Function<Object, Collection<UUID>> ids) {
        this.find = find;
        this.ids = ids;
    }

    public static ShopArgument<Shop> shops(final ShopService service) {
        return new ShopArgument<>(service::findShop, source -> service.registry().all().stream().map(Shop::id).toList());
    }

    public static ShopArgument<PackedShop> packed(final ShopService service) {
        return new ShopArgument<>(service::findPacked, source -> service.packedShops().stream().map(PackedShop::id).toList());
    }

    /** Shops whose sales the source may see: every shop for staff, otherwise the executor's own shops. */
    public static ShopArgument<Shop> withSales(final ShopService service) {
        return new ShopArgument<>(service::findShop, source -> {
            if (!(source instanceof final CommandSourceStack stack)) {
                return List.of();
            }
            if (Permissions.has(stack.getSender(), Permissions.SALES_OTHERS)) {
                return service.registry().all().stream().map(Shop::id).toList();
            }
            if (stack.getExecutor() instanceof final Player player && Permissions.has(player, Permissions.SALES)) {
                return service.shopsOf(player.getUniqueId()).stream().map(Shop::id).toList();
            }
            return List.of();
        });
    }

    /** The id as lists show it. */
    public static String shortId(final UUID id) {
        return id.toString().substring(0, 8);
    }

    @Override
    public T convert(final String raw) throws CommandSyntaxException {
        final T found = this.find.apply(raw);
        if (found == null) {
            throw UNKNOWN.create(raw);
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
        this.ids.apply(context.getSource()).stream().map(ShopArgument::shortId).filter(id -> id.startsWith(typed)).sorted().limit(50).forEach(builder::suggest);
        return builder.buildFuture();
    }
}
