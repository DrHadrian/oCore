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
import org.bukkit.entity.Player;

import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * A grave by its id or the first 4+ characters of it, as lists show it. Suggests the short ids of
 * the sender's own active graves ({@code own}) or of every grave (staff).
 */
public final class GraveArgument implements CustomArgumentType.Converted<Grave, String> {

    private static final DynamicCommandExceptionType UNKNOWN = new DynamicCommandExceptionType(id ->
        MessageComponentSerializer.message().serialize(Msg.of("ograves.staff.unknown-grave", Argument.string("id", String.valueOf(id)))));

    private final GraveService service;
    private final boolean own;

    private GraveArgument(final GraveService service, final boolean own) {
        this.service = service;
        this.own = own;
    }

    /** Any grave (staff commands). */
    public static GraveArgument any(final GraveService service) {
        return new GraveArgument(service, false);
    }

    /** The sender's own active graves (suggestions only; ownership is checked when the command runs). */
    public static GraveArgument own(final GraveService service) {
        return new GraveArgument(service, true);
    }

    /** The id as lists show it. */
    public static String shortId(final UUID id) {
        return id.toString().substring(0, 8);
    }

    @Override
    public Grave convert(final String raw) throws CommandSyntaxException {
        final Grave found = this.service.find(raw);
        if (found == null) {
            throw UNKNOWN.create(raw);
        }
        return found;
    }

    @Override
    public ArgumentType<String> getNativeType() {
        return StringArgumentType.word();
    }

    @Override
    public <S> CompletableFuture<Suggestions> listSuggestions(final CommandContext<S> context, final SuggestionsBuilder builder) {
        final String typed = builder.getRemainingLowerCase();
        final Collection<Grave> graves;
        if (this.own) {
            final Player self = context.getSource() instanceof final CommandSourceStack source
                && source.getExecutor() instanceof final Player player ? player : null;
            graves = self == null ? List.of()
                : this.service.gravesOf(self.getUniqueId()).stream().filter(Grave::isActive).toList();
        } else {
            graves = this.service.registry().all();
        }
        graves.stream().map(g -> shortId(g.id())).filter(id -> id.startsWith(typed)).sorted().limit(50).forEach(builder::suggest);
        return builder.buildFuture();
    }
}
