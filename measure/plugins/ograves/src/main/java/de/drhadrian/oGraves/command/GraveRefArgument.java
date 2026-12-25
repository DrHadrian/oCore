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
import io.papermc.paper.command.brigadier.MessageComponentSerializer;
import io.papermc.paper.command.brigadier.argument.CustomArgumentType;
import net.kyori.adventure.text.minimessage.translation.Argument;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Like {@link GraveArgument}, but a full grave id that isn't loaded is accepted too: it may be a
 * finished grave from the history ({@code /grave history} links to it). Whether it exists is checked
 * when the command runs, since that needs the storage. Suggests the short ids of loaded graves.
 */
public final class GraveRefArgument implements CustomArgumentType.Converted<GraveRef, String> {

    private static final DynamicCommandExceptionType UNKNOWN = new DynamicCommandExceptionType(id ->
        MessageComponentSerializer.message().serialize(Msg.of("ograves.staff.unknown-grave", Argument.string("id", String.valueOf(id)))));

    private final GraveService service;
    private final GraveArgument loaded;

    public GraveRefArgument(final GraveService service) {
        this.service = service;
        this.loaded = GraveArgument.any(service);
    }

    @Override
    public GraveRef convert(final String raw) throws CommandSyntaxException {
        final Grave found = this.service.find(raw);
        if (found != null) {
            return new GraveRef(found, found.id());
        }
        try {
            final UUID id = UUID.fromString(raw);
            if (id.toString().equalsIgnoreCase(raw)) {
                return new GraveRef(null, id);
            }
        } catch (final IllegalArgumentException e) {
            // not a full id
        }
        throw UNKNOWN.create(raw);
    }

    @Override
    public ArgumentType<String> getNativeType() {
        return StringArgumentType.word();
    }

    @Override
    public <S> CompletableFuture<Suggestions> listSuggestions(final CommandContext<S> context, final SuggestionsBuilder builder) {
        return this.loaded.listSuggestions(context, builder);
    }
}
