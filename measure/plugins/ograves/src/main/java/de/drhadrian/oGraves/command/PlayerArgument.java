package de.drhadrian.oGraves.command;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import de.drhadrian.oGraves.grave.Grave;
import de.drhadrian.oGraves.grave.GraveService;
import de.drhadrian.oGraves.text.Msg;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.MessageComponentSerializer;
import io.papermc.paper.command.brigadier.argument.CustomArgumentType;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * A player name that may belong to an offline player: an online player, a player the server knows,
 * a grave owner or a trusted player with that name.
 */
public final class PlayerArgument implements CustomArgumentType.Converted<KnownPlayer, String> {

    /** What to suggest. */
    public enum Suggest {
        /** Online players and grave owners (staff commands). */
        OWNERS,
        /** Online players (sharing a grave). */
        ONLINE,
        /** Players the sender trusts on their graves (untrust). */
        TRUSTED
    }

    private static final DynamicCommandExceptionType NOT_FOUND = new DynamicCommandExceptionType(name ->
        MessageComponentSerializer.message().serialize(Msg.of("ograves.common.player-not-found", Argument.string("player", String.valueOf(name)))));

    private final GraveService service;
    private final Suggest suggest;

    public PlayerArgument(final GraveService service, final Suggest suggest) {
        this.service = service;
        this.suggest = suggest;
    }

    @Override
    public KnownPlayer convert(final String name) throws CommandSyntaxException {
        final Player online = Bukkit.getPlayerExact(name);
        if (online != null) {
            return new KnownPlayer(online.getUniqueId(), online.getName());
        }
        final OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(name);
        if (cached != null) {
            return new KnownPlayer(cached.getUniqueId(), cached.getName() == null ? name : cached.getName());
        }
        for (final Grave grave : this.service.registry().all()) {
            if (grave.ownerName().equalsIgnoreCase(name)) {
                return new KnownPlayer(grave.owner(), grave.ownerName());
            }
            for (final Map.Entry<UUID, String> trusted : grave.trusted().entrySet()) {
                if (trusted.getValue().equalsIgnoreCase(name)) {
                    return new KnownPlayer(trusted.getKey(), trusted.getValue());
                }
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
        final Player self = context.getSource() instanceof final CommandSourceStack source
            && source.getExecutor() instanceof final Player player ? player : null;
        switch (this.suggest) {
            case OWNERS -> {
                Bukkit.getOnlinePlayers().forEach(p -> names.add(p.getName()));
                this.service.registry().all().forEach(g -> names.add(g.ownerName()));
            }
            case ONLINE -> Bukkit.getOnlinePlayers().stream()
                .filter(p -> self == null || (!p.equals(self) && self.canSee(p)))
                .forEach(p -> names.add(p.getName()));
            case TRUSTED -> {
                if (self != null) {
                    names.addAll(this.service.trustedOf(self.getUniqueId()).values());
                }
            }
        }
        names.stream().filter(n -> n.toLowerCase(Locale.ROOT).startsWith(typed)).limit(50).forEach(builder::suggest);
        return builder.buildFuture();
    }
}
