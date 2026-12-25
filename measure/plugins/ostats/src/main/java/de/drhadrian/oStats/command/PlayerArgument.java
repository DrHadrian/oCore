package de.drhadrian.oStats.command;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import de.drhadrian.oStats.stats.KnownPlayers;
import de.drhadrian.oStats.text.Msg;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.MessageComponentSerializer;
import io.papermc.paper.command.brigadier.argument.CustomArgumentType;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;

/**
 * A player name that may belong to an offline player: an online player, a player oStats has data
 * about, or a player the server knows. Suggests online players (that the sender can see) and every
 * player oStats knows.
 */
public final class PlayerArgument implements CustomArgumentType.Converted<KnownPlayer, String> {

    /** Most suggestions shown at once. */
    static final int MAX_SUGGESTIONS = 50;

    private static final DynamicCommandExceptionType NOT_FOUND = new DynamicCommandExceptionType(name ->
        MessageComponentSerializer.message().serialize(Msg.of("ostats.common.player-not-found", Argument.string("player", String.valueOf(name)))));

    private final KnownPlayers known;

    public PlayerArgument(final KnownPlayers known) {
        this.known = known;
    }

    @Override
    public KnownPlayer convert(final String name) throws CommandSyntaxException {
        final Player online = Bukkit.getPlayerExact(name);
        if (online != null) {
            return new KnownPlayer(online.getUniqueId(), online.getName());
        }
        final Optional<KnownPlayer> stored = this.known.byName(name);
        if (stored.isPresent()) {
            return stored.get();
        }
        final OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(name);
        if (cached != null) {
            return new KnownPlayer(cached.getUniqueId(), cached.getName() == null ? name : cached.getName());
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
        final Player self = context.getSource() instanceof final CommandSourceStack source
            && source.getExecutor() instanceof final Player player ? player : null;
        Bukkit.getOnlinePlayers().stream()
            .filter(p -> self == null || self.canSee(p))
            .forEach(p -> names.add(p.getName()));
        names.addAll(this.known.names());
        names.stream().filter(n -> n.toLowerCase(Locale.ROOT).startsWith(typed)).limit(MAX_SUGGESTIONS).forEach(builder::suggest);
        return builder.buildFuture();
    }
}
