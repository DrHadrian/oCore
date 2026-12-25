package de.drhadrian.oRadial.health;

import de.drhadrian.oRadial.menu.MenuService;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;

/** The player menu: how many entries it has and how many menus are open right now. */
public final class MenuCheck implements HealthCheck {

    private final String namespace;
    private final MenuService menus;

    public MenuCheck(final String namespace, final MenuService menus) {
        this.namespace = namespace;
        this.menus = menus;
    }

    @Override
    public String id() {
        return "menu";
    }

    @Override
    public Result run() {
        final int entries = this.menus.settings().entries().size();
        final Component value = Component.translatable(this.namespace + ".status.menu-value",
            Argument.string("entries", String.valueOf(entries)), Argument.string("open", String.valueOf(this.menus.openCount())));
        if (entries == 0) {
            return Result.warn(value, Component.translatable(this.namespace + ".status.menu-empty"));
        }
        return Result.ok(value);
    }
}
