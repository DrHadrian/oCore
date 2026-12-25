package de.drhadrian.oRadial.menu;

import de.drhadrian.oRadial.Threads;
import de.drhadrian.oRadial.command.Permissions;
import de.drhadrian.oRadial.text.Msg;
import de.drhadrian.oRadial.text.Palette;
import de.drhadrian.oRadial.text.Texts;
import de.drhadrian.oRadial.ui.Sounds;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.translation.Argument;
import net.kyori.adventure.translation.GlobalTranslator;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Opens, runs and closes the player menus.
 *
 * <p>Threads: a menu belongs to its viewer. It is opened from the viewer's interact event, ticks
 * on the viewer's thread ({@link Threads#laterOnPlayer}) and is closed there; only
 * {@link #closeAll()} and {@link #close(UUID)} may come from elsewhere. The map of open menus is
 * concurrent, so any thread may ask whether a player has one open (e.g. the damage event, which
 * runs on the victim's thread).
 */
public final class MenuService {

    /** Clicks this soon after opening belong to the click that opened the menu and are ignored. */
    static final int CLICK_GRACE_TICKS = 4;
    /**
     * The opening animation starts this many ticks after the entities spawned. The client only
     * animates from a state it has seen: if the spawn and the first change reach it together (more
     * likely when menus open back to back), it would jump straight to the end.
     */
    static final int APPEAR_AT = 3;
    /** The action bar fades after about three seconds; it is sent again before that. */
    private static final int ACTION_BAR_TICKS = 40;
    /** How far the target may walk away from where it stood before the menu closes (blocks). */
    private static final double TARGET_MOVE = 1.5;
    /** At this distance (eyes to ring) the menu has its configured size; nearer or further it scales along. */
    static final double REFERENCE_DISTANCE = 2.5;
    /** The size factor stays within these limits, so a menu right in your face or far away stays usable. */
    static final double MIN_SCALE = 0.7;
    static final double MAX_SCALE = 1.6;

    /** Why a menu closed (for tests and debugging). */
    public enum Reason { CHOSEN, CLICKED_NOTHING, TIMEOUT, TOO_FAR, TARGET_GONE, VIEWER_GONE, REPLACED, PLUGIN }

    private final Threads threads;
    private final MenuViews views;
    private final Logger logger;
    private final Supplier<MiniMessage> miniMessage;
    private final Predicate<String> pluginEnabled;
    private final Map<UUID, MenuSession> open = new ConcurrentHashMap<>();
    private volatile MenuSettings settings;

    /** Whether the server is shutting down (replaced in tests). */
    private volatile BooleanSupplier stopping = MenuService::serverStopping;

    public MenuService(final Threads threads, final MenuViews views, final Logger logger, final Supplier<MiniMessage> miniMessage,
                       final Predicate<String> pluginEnabled, final MenuSettings settings) {
        this.threads = threads;
        this.views = views;
        this.logger = logger;
        this.miniMessage = miniMessage;
        this.pluginEnabled = pluginEnabled;
        this.settings = settings;
    }

    public MenuSettings settings() {
        return this.settings;
    }

    /** After a reload: open menus are closed, new ones use the new settings. */
    public void settings(final MenuSettings newSettings) {
        this.closeAll();
        this.settings = newSettings;
    }

    public boolean isOpen(final UUID viewer) {
        return this.open.containsKey(viewer);
    }

    public int openCount() {
        return this.open.size();
    }

    /** The entry the viewer looks at, -1 for none or no menu (for tests). */
    public int hovered(final UUID viewer) {
        final MenuSession session = this.open.get(viewer);
        return session == null ? -1 : session.hovered;
    }

    /** The entries a viewer sees: those whose permission they have and whose plugin is enabled. */
    public List<MenuEntry> entriesFor(final Player viewer) {
        final List<MenuEntry> out = new ArrayList<>();
        for (final MenuEntry entry : this.settings.entries()) {
            if (entry.permission() != null && !viewer.hasPermission(entry.permission())) {
                continue;
            }
            if (entry.requiresPlugin() != null && !this.pluginEnabled.test(entry.requiresPlugin())) {
                continue;
            }
            out.add(entry);
        }
        return out;
    }

    /** Entries configured but hidden from everyone because their plugin is not enabled. */
    public List<MenuEntry> missingPlugins() {
        return this.settings.entries().stream()
            .filter(e -> e.requiresPlugin() != null && !this.pluginEnabled.test(e.requiresPlugin()))
            .toList();
    }

    // ------------------------------------------------------------------ opening

    /**
     * Opens the menu around {@code target} for {@code viewer}. Runs on the viewer's thread (their
     * interact event). Returns true when the click was used (the menu opened, or the viewer was told
     * why not), false when it should go on as a normal click.
     */
    public boolean open(final Player viewer, final Player target) {
        if (!Permissions.has(viewer, Permissions.PLAYER_MENU) || viewer.equals(target) || viewer.getGameMode() == GameMode.SPECTATOR) {
            return false;
        }
        // Only real, visible players: NPCs (not in the online list) and vanished players are left alone.
        if (Bukkit.getPlayer(target.getUniqueId()) != target || !viewer.canSee(target) || !Template.validName(target.getName())) {
            return false;
        }
        final MenuSettings current = this.settings;
        final Location targetAt = target.getLocation();
        final Location eye = viewer.getEyeLocation();
        final World world = targetAt.getWorld();
        if (world == null || !world.equals(eye.getWorld()) || !Bukkit.isOwnedByCurrentRegion(target)) {
            return false;
        }
        final Vec3 chest = vec(targetAt).plus(Vec3.UP.times(target.getHeight() * 0.6));
        if (vec(eye).distance(chest) > current.maxDistance()) {
            return false;
        }
        final List<MenuEntry> entries = this.entriesFor(viewer);
        if (entries.isEmpty()) {
            Texts.send(viewer, Msg.of("oradial.menu.empty"), null);
            return true;
        }
        this.close(viewer.getUniqueId(), Reason.REPLACED);

        // The same size on screen at any distance, like a client-side menu.
        final RadialLayout.Ring unscaled = RadialLayout.around(chest, vec(eye), entries.size(), current.radius());
        final float scale = (float) scale(vec(eye).distance(unscaled.center()));
        final RadialLayout.Ring ring = RadialLayout.around(chest, vec(eye), entries.size(), current.radius() * scale);
        final Locale locale = viewer.locale();
        final List<Component> labels = new ArrayList<>(entries.size());
        final List<String> icons = new ArrayList<>(entries.size());
        for (final MenuEntry entry : entries) {
            labels.add(this.label(entry, locale));
            icons.add(entry.icon());
        }
        final MenuView view = this.views.show(viewer, world, ring, labels, icons, current, scale);
        if (view == null) {
            Texts.send(viewer, Msg.of("oradial.menu.unavailable"), Sounds.ERROR);
            return true;
        }
        final List<Double> reaches = new ArrayList<>(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            reaches.add(current.labels()
                ? (double) LabelMetrics.reach(ring.labelSide(i), labels.get(i), (float) current.iconSize() * scale, scale) : 0.0);
        }
        final MenuSession session = new MenuSession(viewer.getUniqueId(), target.getUniqueId(), target.getName(), world.getUID(),
            vec(targetAt), ring, RadialLayout.targets(ring, reaches), current.hoverRadius() * scale, entries, labels, view);
        this.open.put(viewer.getUniqueId(), session);
        Threads.forPlayer(viewer, () -> viewer.playSound(Sounds.OPEN)); // already the viewer's thread: plays at once
        this.schedule(viewer, session);
        return true;
    }

    /** The menu's size factor for a viewer this far from the ring. */
    static double scale(final double distance) {
        return Math.max(MIN_SCALE, Math.min(MAX_SCALE, distance / REFERENCE_DISTANCE));
    }

    /** The label of an entry in the viewer's language: from config.yml, or the lang file for built-in entries. */
    Component label(final MenuEntry entry, final Locale locale) {
        final String text = entry.label(locale.getCountry().isEmpty() ? locale.getLanguage() : locale.getLanguage() + "_" + locale.getCountry());
        if (text != null) {
            return this.miniMessage.get().deserialize(text).colorIfAbsent(Palette.TEXT);
        }
        return GlobalTranslator.render(Msg.of(entry.langKey()), locale);
    }

    // ------------------------------------------------------------------ ticking

    private void schedule(final Player viewer, final MenuSession session) {
        this.threads.laterOnPlayer(viewer, () -> this.tick(viewer, session), () -> this.forget(session), 1);
    }

    /** Once per tick on the viewer's thread while the menu is open. */
    void tick(final Player viewer, final MenuSession session) {
        if (session.closed) {
            return;
        }
        try {
            session.age++;
            final Reason reason = this.closeReason(viewer, session);
            if (reason != null) {
                this.close(viewer, session, reason);
                return;
            }
            if (session.age == APPEAR_AT) {
                session.view.appear();
            }
            if (session.age < APPEAR_AT) {
                this.schedule(viewer, session); // nothing to select before the entries are out
                return;
            }
            final Location eye = viewer.getEyeLocation();
            final org.bukkit.util.Vector look = eye.getDirection();
            final int now = RadialLayout.hovered(vec(eye), new Vec3(look.getX(), look.getY(), look.getZ()), session.targets,
                session.hoverRadius);
            if (now != session.hovered) {
                session.view.hover(session.hovered, now);
                session.hovered = now;
                session.actionBarAt = -1000;
                if (now >= 0 && this.settings.hoverSound()) {
                    Threads.forPlayer(viewer, () -> viewer.playSound(Sounds.HOVER)); // the viewer's thread already: plays at once
                }
            }
            if (session.age - session.actionBarAt >= ACTION_BAR_TICKS) {
                viewer.sendActionBar(now < 0 ? Msg.of("oradial.menu.hint")
                    : Msg.of("oradial.menu.hover", Argument.component("entry", session.labels.get(now))));
                session.actionBarAt = session.age;
            }
        } catch (final RuntimeException e) {
            this.logger.error("Error while updating the menu of " + viewer.getName() + " (" + viewer.getUniqueId() + ")", e);
            this.close(viewer, session, Reason.PLUGIN);
            return;
        }
        this.schedule(viewer, session);
    }

    private @Nullable Reason closeReason(final Player viewer, final MenuSession session) {
        if (!viewer.isOnline() || viewer.isDead() || viewer.getGameMode() == GameMode.SPECTATOR
            || !viewer.getWorld().getUID().equals(session.world)) {
            return Reason.VIEWER_GONE;
        }
        if (session.age > this.settings.timeoutSeconds() * 20) {
            return Reason.TIMEOUT;
        }
        if (vec(viewer.getEyeLocation()).distance(session.ring.center()) > this.settings.maxDistance() + RadialLayout.FORWARD) {
            return Reason.TOO_FAR;
        }
        final Player target = Bukkit.getPlayer(session.target);
        // Folia: a target in another region can't be read from here; it has walked away anyway.
        if (target == null || !Bukkit.isOwnedByCurrentRegion(target) || target.isDead() || !viewer.canSee(target)
            || !target.getWorld().getUID().equals(session.world) || vec(target.getLocation()).distance(session.anchor) > TARGET_MOVE) {
            return Reason.TARGET_GONE;
        }
        if (!session.view.owned()) {
            return Reason.TOO_FAR;
        }
        return null;
    }

    // ------------------------------------------------------------------ choosing

    /**
     * A click while the menu is open, on the viewer's thread. Runs the entry looked at, or closes
     * the menu when nothing is looked at. Returns true if the viewer has a menu open (then the
     * click must not do anything else).
     */
    public boolean click(final Player viewer) {
        final MenuSession session = this.open.get(viewer.getUniqueId());
        if (session == null || session.closed) {
            return false;
        }
        if (session.age < CLICK_GRACE_TICKS) {
            return true;
        }
        final int chosen = session.hovered;
        if (chosen < 0) {
            this.close(viewer, session, Reason.CLICKED_NOTHING);
            return true;
        }
        this.close(viewer, session, Reason.CHOSEN);
        final MenuEntry entry = session.entries.get(chosen);
        try {
            this.run(viewer, entry, session);
        } catch (final RuntimeException e) {
            this.logger.error("Error while running the menu entry '" + entry.id() + "' for " + viewer.getName() + " ("
                + viewer.getUniqueId() + ") on " + session.targetName, e);
            Texts.send(viewer, Msg.of("oradial.common.internal-error"), Sounds.ERROR);
        }
        return true;
    }

    private void run(final Player viewer, final MenuEntry entry, final MenuSession session) {
        // Checked again at the moment of the click: permissions may have changed while the menu was open.
        if (entry.permission() != null && !viewer.hasPermission(entry.permission())) {
            Texts.send(viewer, Msg.of("oradial.common.no-permission"), Sounds.ERROR);
            return;
        }
        if (entry.requiresPlugin() != null && !this.pluginEnabled.test(entry.requiresPlugin())) {
            Texts.send(viewer, Msg.of("oradial.menu.entry-unavailable"), Sounds.ERROR);
            return;
        }
        final String filled = Template.fill(entry.value(), session.targetName, session.target);
        switch (entry.action()) {
            case COMMAND -> viewer.performCommand(Template.command(filled)); // the command answers with its own sound
            case SUGGEST -> {
                final Component text = Component.text(filled, Palette.PRIMARY)
                    .clickEvent(ClickEvent.suggestCommand(filled))
                    .hoverEvent(HoverEvent.showText(Msg.of("oradial.common.click-to-insert")));
                Texts.send(viewer, Msg.of("oradial.action.suggest", Argument.component("text", text)), Sounds.CLICK);
            }
            case COPY -> {
                final Component text = Component.text(filled, Palette.PRIMARY)
                    .clickEvent(ClickEvent.copyToClipboard(filled))
                    .hoverEvent(HoverEvent.showText(Msg.of("oradial.action.click-to-copy")));
                Texts.send(viewer, Msg.of("oradial.action.copy", Argument.component("text", text)), Sounds.CLICK);
            }
        }
    }

    // ------------------------------------------------------------------ closing

    /** Closes a viewer's menu (on their thread: death, world change, teleport, quit). */
    public void close(final UUID viewer, final Reason reason) {
        final MenuSession session = this.open.get(viewer);
        if (session == null) {
            return;
        }
        final Player player = Bukkit.getPlayer(viewer);
        if (player != null && Bukkit.isOwnedByCurrentRegion(player)) {
            this.close(player, session, reason);
        } else {
            this.forget(session);
        }
    }

    /** True while the server shuts down; false where the server can't tell (test servers). */
    static boolean serverStopping() {
        try {
            return Bukkit.isStopping();
        } catch (final RuntimeException e) {
            return false;
        }
    }

    /** For tests: what tells whether the server is shutting down. */
    void stoppingCheck(final BooleanSupplier check) {
        this.stopping = check;
    }

    /**
     * Closes every menu (reload, disable). Safe from any thread. While the server stops, the menus are
     * only forgotten: their entities are never saved, so they vanish with the shutdown, and Folia can't
     * remove entities from its shutdown thread (it throws there).
     */
    public void closeAll() {
        if (this.stopping.getAsBoolean()) {
            for (final MenuSession session : List.copyOf(this.open.values())) {
                session.closed = true;
                this.open.remove(session.viewer, session);
            }
            return;
        }
        for (final MenuSession session : List.copyOf(this.open.values())) {
            this.forget(session);
            final Player player = Bukkit.getPlayer(session.viewer);
            if (player != null) {
                this.threads.onPlayer(player, () -> player.sendActionBar(Component.empty()));
            }
        }
    }

    /** On the viewer's thread: the menu closes with its animation (a chosen entry pulses), unless the viewer is gone. */
    private void close(final Player viewer, final MenuSession session, final Reason reason) {
        final boolean animate = reason != Reason.VIEWER_GONE && reason != Reason.PLUGIN && viewer.isOnline() && this.ownedQuietly(session);
        this.forget(session, animate ? (reason == Reason.CHOSEN ? session.hovered : -1) : null);
        viewer.sendActionBar(Component.empty());
    }

    private boolean ownedQuietly(final MenuSession session) {
        try {
            return session.view.owned();
        } catch (final RuntimeException e) {
            return false;
        }
    }

    /** Removes the menu's entities at once and forgets it; safe from any thread, and twice. */
    private void forget(final MenuSession session) {
        this.forget(session, null);
    }

    /**
     * Forgets the menu; its entities are removed at once, or (on the viewer's thread, {@code chosen}
     * not null) after the closing animation, with entry {@code chosen} pulsing (-1: none).
     */
    private void forget(final MenuSession session, final @Nullable Integer chosen) {
        if (session.closed) {
            return;
        }
        session.closed = true;
        this.open.remove(session.viewer, session);
        try {
            if (chosen == null) {
                session.view.remove();
            } else {
                session.view.dismiss(chosen);
            }
        } catch (final RuntimeException e) {
            this.logger.warn("Could not remove the menu entities of " + session.viewer + ": " + e);
            if (chosen != null) {
                try {
                    session.view.remove(); // the animation failed: remove them at once instead
                } catch (final RuntimeException again) {
                    this.logger.warn("Could not remove the menu entities of " + session.viewer + " either: " + again);
                }
            }
        }
    }

    static Vec3 vec(final Location location) {
        return new Vec3(location.getX(), location.getY(), location.getZ());
    }
}
