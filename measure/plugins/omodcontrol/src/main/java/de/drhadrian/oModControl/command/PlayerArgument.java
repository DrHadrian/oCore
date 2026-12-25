package de.drhadrian.oModControl.command;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import de.drhadrian.oModControl.check.CheckService;
import de.drhadrian.oModControl.storage.PlayerRecord;
import de.drhadrian.oModControl.text.Msg;
import io.papermc.paper.command.brigadier.MessageComponentSerializer;
import io.papermc.paper.command.brigadier.argument.CustomArgumentType;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;

/**
 * A player by name: someone online, or someone the mod check has seen (also players it refused,
 * who never got in). Suggests both.
 */
public final class PlayerArgument implements CustomArgumentType.Converted<KnownPlayer, String> {

    private static final DynamicCommandExceptionType NOT_FOUND = new DynamicCommandExceptionType(name ->
        MessageComponentSerializer.message().serialize(Msg.of("omodcontrol.common.player-not-found", Argument.string("player", String.valueOf(name)))));

    private final CheckService checks;

    public PlayerArgument(final CheckService checks) {
        this.checks = checks;
    }

    @Override
    public KnownPlayer convert(final String name) throws CommandSyntaxException {
        final Player online = Bukkit.getPlayerExact(name);
        if (online != null) {
            return new KnownPlayer(online.getUniqueId(), online.getName());
        }
        final Optional<PlayerRecord> seen = this.checks.known(name);
        if (seen.isPresent()) {
            return new KnownPlayer(seen.get().id(), seen.get().name());
        }
        throw NOT_FOUND.create(name.length() > 16 ? name.substring(0, 16) : name);
    }

    @Override
    public ArgumentType<String> getNativeType() {
        return StringArgumentType.word();
    }

    @Override
    public <S> CompletableFuture<Suggestions> listSuggestions(final CommandContext<S> context, final SuggestionsBuilder builder) {
        final String typed = builder.getRemainingLowerCase();
        final TreeSet<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (final Player player : Bukkit.getOnlinePlayers()) {
            names.add(player.getName());
        }
        names.addAll(this.checks.knownNames());
        names.stream().filter(n -> n.toLowerCase(Locale.ROOT).startsWith(typed)).limit(100).forEach(builder::suggest);
        return builder.buildFuture();
    }

    @Override
    public Collection<String> getExamples() {
        return List.of("Steve");
    }
}
