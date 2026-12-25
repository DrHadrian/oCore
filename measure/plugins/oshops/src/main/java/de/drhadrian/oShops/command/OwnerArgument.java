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
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;

/**
 * A player name that may belong to an offline player: an online player, a player the server knows,
 * or a shop owner with that name. Suggests online players and shop owners.
 */
public final class OwnerArgument implements CustomArgumentType.Converted<ShopOwner, String> {

    private static final DynamicCommandExceptionType NOT_FOUND = new DynamicCommandExceptionType(name ->
        MessageComponentSerializer.message().serialize(Msg.of("oshops.common.player-not-found", Argument.string("player", String.valueOf(name)))));

    private final ShopService service;

    public OwnerArgument(final ShopService service) {
        this.service = service;
    }

    @Override
    public ShopOwner convert(final String name) throws CommandSyntaxException {
        final Player online = Bukkit.getPlayerExact(name);
        if (online != null) {
            return new ShopOwner(online.getUniqueId(), online.getName());
        }
        final OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(name);
        if (cached != null) {
            return new ShopOwner(cached.getUniqueId(), cached.getName() == null ? name : cached.getName());
        }
        for (final Shop shop : this.service.registry().all()) {
            if (shop.ownerName().equalsIgnoreCase(name)) {
                return new ShopOwner(shop.owner(), shop.ownerName());
            }
        }
        throw NOT_FOUND.create(name);
    }

    @Override
    public ArgumentType<String> getNativeType() {
        return StringArgumentType.word();
    }

    @Override
    public <S> CompletableFuture<Suggestions> listSuggestions(final CommandContext<S> context, final SuggestionsBuilder builder) {
        final String typed = builder.getRemainingLowerCase();
        final Set<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Bukkit.getOnlinePlayers().forEach(p -> names.add(p.getName()));
        this.service.registry().all().forEach(s -> names.add(s.ownerName()));
        names.stream().filter(n -> n.toLowerCase(Locale.ROOT).startsWith(typed)).limit(50).forEach(builder::suggest);
        return builder.buildFuture();
    }
}
