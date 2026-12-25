package de.drhadrian.oPACServerBridge.health;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;

import java.util.List;

/** Small helpers to build the reason part of a status line. */
final class Reasons {

    private Reasons() {
    }

    /** {@code first}, followed by "+n more" when there are further problems. */
    static Component withMore(final String namespace, final Component first, final int more) {
        if (more <= 0) {
            return first;
        }
        return Component.translatable(namespace + ".status.and-more", Argument.component("first", first),
            Argument.string("count", String.valueOf(more)));
    }

    /** Joins parts with the given separator. */
    static Component join(final List<Component> parts, final String separator) {
        return Component.join(net.kyori.adventure.text.JoinConfiguration.separator(Component.text(separator)), parts);
    }
}
