package de.drhadrian.oPACServerBridge.text;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.minimessage.tag.Tag;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;

import java.util.List;

/**
 * The semantic colour palette shared by every plugin of the ecosystem, and the MiniMessage tags
 * that expose it to lang files. Shared class: keep it identical in all plugins. The colours are the o-net website's
 * (its {@code colours.json}, dark mode); {@code PaletteColoursTest} checks them against a copy of that file.
 */
public final class Palette {

    public static final TextColor PRIMARY = TextColor.color(0xF2798F);
    public static final TextColor SEPARATOR = TextColor.color(0x555555);
    /** Base body text; applied in code by {@link Msg}, never written in lang files. */
    public static final TextColor TEXT = TextColor.color(0xBABDC6);
    public static final TextColor HL = TextColor.color(0xEAEBEF);
    public static final TextColor SUCCESS = TextColor.color(0x74D3B3);
    public static final TextColor ERROR = TextColor.color(0xFFA474);
    public static final TextColor WARN = TextColor.color(0xF2C14E);
    public static final TextColor MUTED = TextColor.color(0x909298);

    /** Tag names the palette adds to MiniMessage (besides {@code <prefix>}). */
    public static final List<String> TAG_NAMES = List.of("primary", "separator", "hl", "success", "error", "warn", "muted");

    private Palette() {
    }

    /** The chat prefix: display name in primary, then " » " in separator. The name is plain text. */
    public static Component prefix(final String prefixName) {
        return Component.text()
            .append(Component.text(prefixName, PRIMARY))
            .append(Component.text(" » ", SEPARATOR))
            .build();
    }

    /** {@code <prefix>} plus one styling tag per palette colour. */
    public static TagResolver tags(final String prefixName) {
        return TagResolver.resolver(
            Placeholder.component("prefix", prefix(prefixName)),
            TagResolver.resolver("primary", Tag.styling(PRIMARY)),
            TagResolver.resolver("separator", Tag.styling(SEPARATOR)),
            TagResolver.resolver("hl", Tag.styling(HL)),
            TagResolver.resolver("success", Tag.styling(SUCCESS)),
            TagResolver.resolver("error", Tag.styling(ERROR)),
            TagResolver.resolver("warn", Tag.styling(WARN)),
            TagResolver.resolver("muted", Tag.styling(MUTED))
        );
    }
}
