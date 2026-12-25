package de.drhadrian.oPACServerBridge.command;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import de.drhadrian.oPACServerBridge.storage.StorageConfig;
import io.papermc.paper.command.brigadier.argument.CustomArgumentType;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Parses and suggests the storage types: yaml, sqlite, mysql (canonical lower case result). */
public final class StorageTypeArgument implements CustomArgumentType.Converted<String, String> {
    private static final List<String> TYPES = List.of("yaml", "sqlite", "mysql");

    @Override
    public String convert(String nativeType) throws CommandSyntaxException {
        String canonical = StorageConfig.canonicalType(nativeType);
        if (canonical == null) {
            throw CommandErrors.invalidStorage(nativeType);
        }
        return canonical;
    }

    @Override
    public ArgumentType<String> getNativeType() {
        return StringArgumentType.word();
    }

    @Override
    public <S> CompletableFuture<Suggestions> listSuggestions(CommandContext<S> context, SuggestionsBuilder builder) {
        String typed = builder.getRemainingLowerCase();
        TYPES.stream().filter(type -> type.startsWith(typed)).forEach(builder::suggest);
        return builder.buildFuture();
    }
}
