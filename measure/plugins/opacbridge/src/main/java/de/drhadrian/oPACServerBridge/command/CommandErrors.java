package de.drhadrian.oPACServerBridge.command;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import de.drhadrian.oPACServerBridge.text.Msg;
import io.papermc.paper.command.brigadier.MessageComponentSerializer;
import net.kyori.adventure.text.minimessage.translation.Argument;

/** One exception type per error; messages are lang components. */
public final class CommandErrors {
    public static final SimpleCommandExceptionType INVALID_COLOR =
            new SimpleCommandExceptionType(MessageComponentSerializer.message().serialize(Msg.of("opacbridge.error.invalid-color")));

    public static final DynamicCommandExceptionType INVALID_STORAGE = new DynamicCommandExceptionType(type ->
            MessageComponentSerializer.message().serialize(
                    Msg.of("opacbridge.error.invalid-storage", Argument.string("type", String.valueOf(type)))));

    private CommandErrors() {
    }

    public static CommandSyntaxException invalidColor() {
        return INVALID_COLOR.create();
    }

    public static CommandSyntaxException invalidStorage(String type) {
        return INVALID_STORAGE.create(type);
    }

}
