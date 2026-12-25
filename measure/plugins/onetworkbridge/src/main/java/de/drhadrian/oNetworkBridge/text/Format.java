package de.drhadrian.oNetworkBridge.text;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.ComponentLike;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.inventory.ItemType;

import java.text.NumberFormat;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Formats values for one viewer's locale. Numbers and dates are formatted here; units, item
 * amounts, coordinates and world names are translatable {@code <ns>.format.*} components, so the
 * client shows them in its own language. Shared class: keep it identical in all plugins.
 */
public final class Format {

    private static final long[] UNIT_SECONDS = {86_400, 3_600, 60, 1};
    private static final String[] UNIT_KEYS = {"day", "hour", "minute", "second"};

    private final String keyPrefix;
    private final ZoneId zone;
    private final String mainWorld;

    /**
     * @param namespace the plugin's lang namespace ({@code onetworkbridge})
     * @param zone      time zone for dates
     * @param mainWorld name of the server's main world; it and its {@code _nether} and
     *                  {@code _the_end} get the translated names, other worlds show their name
     */
    public Format(final String namespace, final ZoneId zone, final String mainWorld) {
        this.keyPrefix = namespace + ".format.";
        this.zone = zone;
        this.mainWorld = mainWorld;
    }

    public Component integer(final long value, final Locale locale) {
        return Component.text(NumberFormat.getIntegerInstance(locale).format(value));
    }

    /** At most two decimals. */
    public Component decimal(final double value, final Locale locale) {
        final NumberFormat format = NumberFormat.getNumberInstance(locale);
        format.setMaximumFractionDigits(2);
        return Component.text(format.format(value));
    }

    /** @param ratio 0.45 for 45 % */
    public Component percent(final double ratio, final Locale locale) {
        return Component.text(NumberFormat.getPercentInstance(locale).format(ratio));
    }

    /** The two largest non-zero units ("2h 5m"); under one second shows zero seconds. */
    public Component duration(final Duration duration, final Locale locale) {
        long rest = Math.max(0, duration.toSeconds());
        final List<Component> parts = new ArrayList<>(2);
        for (int i = 0; i < UNIT_SECONDS.length && parts.size() < 2; i++) {
            final long value = rest / UNIT_SECONDS[i];
            rest %= UNIT_SECONDS[i];
            if (value > 0) {
                parts.add(this.unit(UNIT_KEYS[i], value, locale));
            }
        }
        if (parts.isEmpty()) {
            return this.unit("second", 0, locale);
        }
        return Component.join(net.kyori.adventure.text.JoinConfiguration.spaces(), parts);
    }

    private Component unit(final String unit, final long value, final Locale locale) {
        return Component.translatable(this.keyPrefix + unit, Argument.component("value", this.integer(value, locale)));
    }

    public Component date(final Instant instant, final Locale locale) {
        return Component.text(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale).withZone(this.zone).format(instant));
    }

    /** Date plus time of day, for logs players read (sales history). */
    public Component dateTime(final Instant instant, final Locale locale) {
        return Component.text(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
            .withLocale(locale).withZone(this.zone).format(instant));
    }

    /** "16x Oak Log", with the item as a component (e.g. a translatable or a custom name). */
    public Component itemAmount(final int amount, final ComponentLike item, final Locale locale) {
        return Component.translatable(this.keyPrefix + "item-amount",
            Argument.component("amount", this.integer(amount, locale)),
            Argument.component("item", item));
    }

    /** "16x Oak Log", with the item name translated by the client. */
    public Component itemAmount(final int amount, final ItemType type, final Locale locale) {
        return this.itemAmount(amount, Component.translatable(type), locale);
    }

    /** Block coordinates, without number grouping. */
    public Component coordinates(final int x, final int y, final int z) {
        return Component.translatable(this.keyPrefix + "coordinates",
            Argument.component("x", Component.text(x)),
            Argument.component("y", Component.text(y)),
            Argument.component("z", Component.text(z)));
    }

    public Component coordinates(final Location location) {
        return this.coordinates(location.getBlockX(), location.getBlockY(), location.getBlockZ());
    }

    public Component world(final World world) {
        return this.world(world.getName(), world.getEnvironment());
    }

    public Component world(final String name, final World.Environment environment) {
        final String key = switch (environment) {
            case NORMAL -> name.equals(this.mainWorld) ? "world-overworld" : null;
            case NETHER -> name.equals(this.mainWorld + "_nether") ? "world-nether" : null;
            case THE_END -> name.equals(this.mainWorld + "_the_end") ? "world-end" : null;
            default -> null;
        };
        return key == null ? Component.text(name) : Component.translatable(this.keyPrefix + key);
    }
}
