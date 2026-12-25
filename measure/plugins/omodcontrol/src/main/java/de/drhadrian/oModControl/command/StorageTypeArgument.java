package de.drhadrian.oModControl.command;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import de.drhadrian.oModControl.storage.StorageType;
import de.drhadrian.oModControl.text.Msg;
import io.papermc.paper.command.brigadier.MessageComponentSerializer;
import io.papermc.paper.command.brigadier.argument.CustomArgumentType;
import net.kyori.adventure.text.minimessage.translation.Argument;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** {@code yaml}, {@code sqlite} or {@code mysql} (also accepts {@code mariadb}). */
public final class StorageTypeArgument implements CustomArgumentType.Converted<StorageType, String> {

    private static final DynamicCommandExceptionType UNKNOWN = new DynamicCommandExceptionType(value ->
        MessageComponentSerializer.message().serialize(Msg.of("omodcontrol.storage.unknown-type", Argument.string("type", String.valueOf(value)))));

    @Override
    public StorageType convert(final String nativeType) throws CommandSyntaxException {
        final StorageType type = StorageType.parse(nativeType);
        if (type == null) {
            throw UNKNOWN.create(nativeType);
        }
        return type;
    }

    @Override
    public ArgumentType<String> getNativeType() {
        return StringArgumentType.word();
    }

    @Override
    public <S> CompletableFuture<Suggestions> listSuggestions(final CommandContext<S> context, final SuggestionsBuilder builder) {
        final String typed = builder.getRemainingLowerCase();
        for (final StorageType type : StorageType.values()) {
            if (type.configName().startsWith(typed)) {
                builder.suggest(type.configName());
            }
        }
        return builder.buildFuture();
    }

    @Override
    public Collection<String> getExamples() {
        return List.of("yaml", "sqlite", "mysql");
    }
}
