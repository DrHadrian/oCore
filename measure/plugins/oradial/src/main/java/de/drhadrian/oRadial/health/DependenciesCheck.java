package de.drhadrian.oRadial.health;

import de.drhadrian.oRadial.menu.MenuEntry;
import de.drhadrian.oRadial.menu.MenuService;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * oRadial needs no other plugin. Menu entries can name one ({@code requires-plugin}, e.g. oStats):
 * those plugins are listed with their versions. A missing one is no problem (its entries are simply
 * hidden, which is what requires-plugin is for), so it is named in the line but stays OK.
 */
public final class DependenciesCheck implements HealthCheck {

    private final String namespace;
    private final MenuService menus;
    private final PluginManager plugins;

    public DependenciesCheck(final String namespace, final MenuService menus, final PluginManager plugins) {
        this.namespace = namespace;
        this.menus = menus;
        this.plugins = plugins;
    }

    @Override
    public String id() {
        return "dependencies";
    }

    @Override
    public Result run() {
        final Set<String> wanted = new LinkedHashSet<>();
        for (final MenuEntry entry : this.menus.settings().entries()) {
            if (entry.requiresPlugin() != null) {
                wanted.add(entry.requiresPlugin());
            }
        }
        if (wanted.isEmpty()) {
            return Result.ok(Component.translatable(this.namespace + ".status.dependencies-none"));
        }
        final List<String> present = new ArrayList<>();
        final List<String> missing = new ArrayList<>();
        for (final String name : wanted) {
            final Plugin plugin = this.plugins.getPlugin(name);
            if (plugin != null && plugin.isEnabled()) {
                present.add(plugin.getName() + " " + plugin.getPluginMeta().getVersion());
            } else {
                missing.add(name);
            }
        }
        final List<Component> parts = new ArrayList<>();
        if (!present.isEmpty()) {
            parts.add(Component.text(String.join(", ", present)));
        }
        if (!missing.isEmpty()) {
            parts.add(Component.translatable(this.namespace + ".status.dependencies-hidden",
                Argument.string("names", String.join(", ", missing))));
        }
        return Result.ok(Reasons.join(parts, " · "));
    }
}
