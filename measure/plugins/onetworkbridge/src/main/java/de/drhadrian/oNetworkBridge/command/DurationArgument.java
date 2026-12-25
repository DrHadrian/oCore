package de.drhadrian.oNetworkBridge.command;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import de.drhadrian.oNetworkBridge.countdown.Durations;
import de.drhadrian.oNetworkBridge.text.Msg;
import io.papermc.paper.command.brigadier.MessageComponentSerializer;
import io.papermc.paper.command.brigadier.argument.CustomArgumentType;
import net.kyori.adventure.text.minimessage.translation.Argument;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** A countdown length: {@code 90s}, {@code 5m}, {@code 1h30m} (1 second to 1 day); the value is in seconds. */
public final class DurationArgument implements CustomArgumentType.Converted<Integer, String> {

    static final List<String> EXAMPLES = List.of("30s", "1m", "5m", "10m", "15m", "30m", "1h");

    private static final DynamicCommandExceptionType INVALID = new DynamicCommandExceptionType(value ->
        MessageComponentSerializer.message().serialize(Msg.of("onetworkbridge.restart.invalid-time", Argument.string("value", String.valueOf(value)))));

    @Override
    public Integer convert(final String nativeType) throws CommandSyntaxException {
        final Integer seconds = Durations.parse(nativeType);
        if (seconds == null) {
            throw INVALID.create(nativeType.length() > 32 ? nativeType.substring(0, 32) + "…" : nativeType);
        }
        return seconds;
    }

    @Override
    public ArgumentType<String> getNativeType() {
        return StringArgumentType.word();
    }

    @Override
    public <S> CompletableFuture<Suggestions> listSuggestions(final CommandContext<S> context, final SuggestionsBuilder builder) {
        final String typed = builder.getRemainingLowerCase();
        for (final String example : EXAMPLES) {
            if (example.startsWith(typed)) {
                builder.suggest(example);
            }
        }
        return builder.buildFuture();
    }

    @Override
    public Collection<String> getExamples() {
        return EXAMPLES;
    }
}
