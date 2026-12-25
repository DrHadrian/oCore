package de.drhadrian.oPACServerBridge.command;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import de.drhadrian.oPACServerBridge.Main;
import io.papermc.paper.command.brigadier.argument.CustomArgumentType;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/** A player name for impersonation: online players plus everybody who owns a claim here (offline owners too). */
public final class OwnerArgument implements CustomArgumentType.Converted<String, String> {
    private final Main plugin;

    public OwnerArgument(Main plugin) {
        this.plugin = plugin;
    }

    @Override
    public String convert(String nativeType) {
        return nativeType;
    }

    @Override
    public ArgumentType<String> getNativeType() {
        return StringArgumentType.word();
    }

    @Override
    public <S> CompletableFuture<Suggestions> listSuggestions(CommandContext<S> context, SuggestionsBuilder builder) {
        String prefix = builder.getRemainingLowerCase();
        Set<String> names = new LinkedHashSet<>();
        // Suggestions may be computed off the global thread (Folia): only thread-safe reads here.
        plugin.getServer().getOnlinePlayers().forEach(online -> names.add(online.getName()));
        names.addAll(plugin.store().ownerNames(Main.SERVER_OWNER_ID));
        names.stream().filter(name -> name.toLowerCase(Locale.ROOT).startsWith(prefix)).forEach(builder::suggest);
        return builder.buildFuture();
    }
}
