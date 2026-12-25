package de.drhadrian.oModControl.command;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import de.drhadrian.oModControl.check.Decision;
import de.drhadrian.oModControl.text.Msg;
import io.papermc.paper.command.brigadier.MessageComponentSerializer;
import io.papermc.paper.command.brigadier.argument.CustomArgumentType;
import net.kyori.adventure.text.minimessage.translation.Argument;

import java.util.Arrays;
import java.util.Collection;
import java.util.concurrent.CompletableFuture;

/** {@code required}, {@code recommended}, {@code allowed} or {@code blocked}. */
public final class DecisionArgument implements CustomArgumentType.Converted<Decision, String> {

    private static final DynamicCommandExceptionType UNKNOWN = new DynamicCommandExceptionType(value ->
        MessageComponentSerializer.message().serialize(Msg.of("omodcontrol.rules.unknown-decision", Argument.string("value", String.valueOf(value)))));

    @Override
    public Decision convert(final String nativeType) throws CommandSyntaxException {
        final Decision decision = Decision.parse(nativeType);
        if (decision == null) {
            throw UNKNOWN.create(nativeType);
        }
        return decision;
    }

    @Override
    public ArgumentType<String> getNativeType() {
        return StringArgumentType.word();
    }

    @Override
    public <S> CompletableFuture<Suggestions> listSuggestions(final CommandContext<S> context, final SuggestionsBuilder builder) {
        final String typed = builder.getRemainingLowerCase();
        for (final Decision decision : Decision.values()) {
            if (decision.configName().startsWith(typed)) {
                builder.suggest(decision.configName());
            }
        }
        return builder.buildFuture();
    }

    @Override
    public Collection<String> getExamples() {
        return Arrays.stream(Decision.values()).map(Decision::configName).toList();
    }
}
