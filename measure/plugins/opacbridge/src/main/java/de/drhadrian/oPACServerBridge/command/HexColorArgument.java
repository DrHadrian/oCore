package de.drhadrian.oPACServerBridge.command;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import io.papermc.paper.command.brigadier.argument.CustomArgumentType;

/** A 6-digit hex color, with or without a leading '#'; the result is 0xRRGGBB. */
public final class HexColorArgument implements CustomArgumentType.Converted<Integer, String> {

    @Override
    public Integer convert(String nativeType) throws CommandSyntaxException {
        String hex = nativeType.startsWith("#") ? nativeType.substring(1) : nativeType;
        if (!hex.matches("[0-9a-fA-F]{6}")) {
            throw CommandErrors.invalidColor();
        }
        return Integer.parseInt(hex, 16);
    }

    @Override
    public ArgumentType<String> getNativeType() {
        return StringArgumentType.word();
    }
}
