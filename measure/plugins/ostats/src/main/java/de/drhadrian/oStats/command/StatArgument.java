package de.drhadrian.oStats.command;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import de.drhadrian.oStats.stats.Leaderboards;
import de.drhadrian.oStats.stats.StatCatalog;
import de.drhadrian.oStats.text.Msg;
import io.papermc.paper.command.brigadier.MessageComponentSerializer;
import io.papermc.paper.command.brigadier.argument.CustomArgumentType;
import net.kyori.adventure.text.minimessage.translation.Argument;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * A stat by its stored name ({@code combat.deaths}), from a list that can change (switches,
 * reloads): the stats with a leaderboard, or the stats staff can set. Suggests that list.
 */
public final class StatArgument implements CustomArgumentType.Converted<String, String> {

    private final Supplier<List<String>> stats;
    private final DynamicCommandExceptionType unknown;

    /**
     * @param stats      the stats allowed right now, in suggestion order
     * @param unknownKey lang key of the error for anything else ({@code <stat>})
     */
    public StatArgument(final Supplier<List<String>> stats, final String unknownKey) {
        this.stats = stats;
        this.unknown = new DynamicCommandExceptionType(value ->
            MessageComponentSerializer.message().serialize(Msg.of(unknownKey, Argument.string("stat", String.valueOf(value)))));
    }

    /** The stats with a leaderboard that is switched on. */
    public static StatArgument boards(final Leaderboards boards) {
        return new StatArgument(() -> boards.stats().stream().map(StatCatalog.Definition::key).toList(), "ostats.top.unknown-stat");
    }

    @Override
    public String convert(final String nativeType) throws CommandSyntaxException {
        final String stat = nativeType.toLowerCase(Locale.ROOT);
        if (!this.stats.get().contains(stat)) {
            throw this.unknown.create(nativeType);
        }
        return stat;
    }

    @Override
    public ArgumentType<String> getNativeType() {
        return StringArgumentType.word();
    }

    @Override
    public <S> CompletableFuture<Suggestions> listSuggestions(final CommandContext<S> context, final SuggestionsBuilder builder) {
        final String typed = builder.getRemainingLowerCase();
        for (final String stat : this.stats.get()) {
            if (stat.startsWith(typed)) {
                builder.suggest(stat);
            }
        }
        return builder.buildFuture();
    }

    @Override
    public Collection<String> getExamples() {
        return List.of("playtime.active", "combat.deaths", "travel.total");
    }
}
