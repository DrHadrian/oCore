package de.drhadrian.oNetworkBridge.command;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import de.drhadrian.oNetworkBridge.countdown.Reasons;
import de.drhadrian.oNetworkBridge.text.Msg;
import io.papermc.paper.command.brigadier.MessageComponentSerializer;
import io.papermc.paper.command.brigadier.argument.CustomArgumentType;

import java.util.Collection;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

/** A restart reason: one word of at most 64 characters; the known ones ({@code daily-restart}, {@code update}, ...) are suggested and translated. */
public final class ReasonArgument implements CustomArgumentType.Converted<String, String> {

    private static final SimpleCommandExceptionType INVALID = new SimpleCommandExceptionType(
        MessageComponentSerializer.message().serialize(Msg.of("onetworkbridge.restart.invalid-reason")));

    @Override
    public String convert(final String nativeType) throws CommandSyntaxException {
        if (!Reasons.valid(nativeType)) {
            throw INVALID.create();
        }
        return nativeType;
    }

    @Override
    public ArgumentType<String> getNativeType() {
        return StringArgumentType.word();
    }

    @Override
    public <S> CompletableFuture<Suggestions> listSuggestions(final CommandContext<S> context, final SuggestionsBuilder builder) {
        final String typed = builder.getRemaining().toLowerCase(Locale.ROOT);
        for (final String reason : Reasons.KNOWN) {
            if (reason.startsWith(typed)) {
                builder.suggest(reason);
            }
        }
        return builder.buildFuture();
    }

    @Override
    public Collection<String> getExamples() {
        return Reasons.KNOWN;
    }
}
