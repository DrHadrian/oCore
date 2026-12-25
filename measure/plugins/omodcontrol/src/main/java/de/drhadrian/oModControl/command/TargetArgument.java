package de.drhadrian.oModControl.command;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import de.drhadrian.oModControl.check.RuleSet;
import de.drhadrian.oModControl.storage.RuleRecord;
import de.drhadrian.oModControl.text.Msg;
import io.papermc.paper.command.brigadier.MessageComponentSerializer;
import io.papermc.paper.command.brigadier.argument.CustomArgumentType;
import net.kyori.adventure.text.minimessage.translation.Argument;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * What a {@code project}, {@code file} or {@code mod} rule is about: a Modrinth project id, a file's
 * SHA-512 or a mod id, checked for its form. Suggests the targets of existing rules of that kind.
 */
public final class TargetArgument implements CustomArgumentType.Converted<String, String> {

    /** The three kinds of rule subjects. */
    public enum Kind {
        PROJECT(RuleRecord.PROJECT, "[A-Za-z0-9]{1,64}"),
        FILE(RuleRecord.FILE, "[0-9a-fA-F]{128}"),
        MOD(RuleRecord.MOD, "[a-z0-9_.\\-]{1,64}");

        private final String prefix;
        private final String pattern;

        Kind(final String prefix, final String pattern) {
            this.prefix = prefix;
            this.pattern = pattern;
        }

        public String prefix() {
            return this.prefix;
        }

        public String literal() {
            return this.name().toLowerCase(Locale.ROOT);
        }
    }

    private static final DynamicCommandExceptionType INVALID = new DynamicCommandExceptionType(value ->
        MessageComponentSerializer.message().serialize(Msg.of("omodcontrol.rules.bad-target", Argument.string("value", String.valueOf(value)))));

    private final Kind kind;
    private final Supplier<RuleSet> rules;

    public TargetArgument(final Kind kind, final Supplier<RuleSet> rules) {
        this.kind = kind;
        this.rules = rules;
    }

    @Override
    public String convert(final String nativeType) throws CommandSyntaxException {
        if (!nativeType.matches(this.kind.pattern)) {
            throw INVALID.create(nativeType.length() > 40 ? nativeType.substring(0, 40) + "…" : nativeType);
        }
        return this.kind == Kind.FILE ? nativeType.toLowerCase(Locale.ROOT) : nativeType;
    }

    @Override
    public ArgumentType<String> getNativeType() {
        return StringArgumentType.word();
    }

    @Override
    public <S> CompletableFuture<Suggestions> listSuggestions(final CommandContext<S> context, final SuggestionsBuilder builder) {
        final String typed = builder.getRemaining();
        this.rules.get().rules().keySet().stream()
            .filter(subject -> subject.startsWith(this.kind.prefix))
            .map(subject -> subject.substring(this.kind.prefix.length()))
            .filter(target -> target.startsWith(typed))
            .sorted()
            .limit(100)
            .forEach(builder::suggest);
        return builder.buildFuture();
    }

    @Override
    public Collection<String> getExamples() {
        return switch (this.kind) {
            case PROJECT -> List.of("AANobbMI");
            case FILE -> List.of("0".repeat(128));
            case MOD -> List.of("sodium");
        };
    }
}
