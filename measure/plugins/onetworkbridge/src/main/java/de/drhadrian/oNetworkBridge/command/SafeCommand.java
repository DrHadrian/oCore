package de.drhadrian.oNetworkBridge.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;

/**
 * Wraps command executors so an unexpected exception never reaches Paper's generic
 * "An internal error occurred" message. Syntax errors keep working normally.
 */
public final class SafeCommand {

    /** Called with the command's source, what was typed, and the exception. */
    @FunctionalInterface
    public interface ErrorHandler<S> {
        void handle(S source, String input, RuntimeException error);
    }

    private SafeCommand() {
    }

    public static <S> Command<S> wrap(final Command<S> command, final ErrorHandler<S> onError) {
        return (final CommandContext<S> ctx) -> {
            try {
                return command.run(ctx);
            } catch (final CommandSyntaxException e) {
                throw e;
            } catch (final RuntimeException e) {
                onError.handle(ctx.getSource(), ctx.getInput(), e);
                return 0;
            }
        };
    }
}
