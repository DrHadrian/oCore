package de.drhadrian.oNetworkBridge.countdown;

import de.drhadrian.oNetworkBridge.Threads;
import de.drhadrian.oNetworkBridge.config.BridgeConfig;
import de.drhadrian.oNetworkBridge.text.Format;
import de.drhadrian.oNetworkBridge.text.Msg;
import de.drhadrian.oNetworkBridge.text.Palette;
import de.drhadrian.oNetworkBridge.ui.Sounds;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;
import net.kyori.adventure.title.Title;
import net.kyori.adventure.translation.GlobalTranslator;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Shows the countdown to the players on this server, each in their own language: chat at the
 * configured marks, a boss bar, a title for the last seconds and {@link Sounds#COUNTDOWN} for the last
 * 10 seconds.
 *
 * <p><b>Threads:</b> called on the global thread. Chat messages are sent right away (safe from any
 * thread, keeps their order); boss bars, titles and sounds touch the player and go through
 * {@link Threads#onPlayer}. Each player has their own boss bar, because its text is rendered for
 * their language; the bars live in a concurrent map, since a player's thread adds and removes theirs.
 */
public final class PlayerCountdownView implements CountdownView {

    /** The sound plays during these last seconds. */
    static final int SOUND_SECONDS = 10;
    private static final String NS = "onetworkbridge.";
    private static final Title.Times TITLE_TIMES = Title.Times.times(Duration.ZERO, Duration.ofMillis(1_100), Duration.ofMillis(250));

    private final Threads threads;
    private final Supplier<BridgeConfig> config;
    private final Supplier<Format> format;
    private final Supplier<Collection<? extends Player>> online;
    private final Function<UUID, @Nullable Player> player;
    private final Map<UUID, BossBar> bars = new ConcurrentHashMap<>();

    public PlayerCountdownView(final Threads threads, final Supplier<BridgeConfig> config, final Supplier<Format> format,
                               final Supplier<Collection<? extends Player>> online, final Function<UUID, @Nullable Player> player) {
        this.threads = threads;
        this.config = config;
        this.format = format;
        this.online = online;
        this.player = player;
    }

    // ------------------------------------------------------------------ CountdownView

    @Override
    public void started(final CountdownAction action, final int totalSeconds, final @Nullable String reason, final boolean replaced) {
        final String key = action.key(replaced ? "moved" : "announce");
        for (final Player p : List.copyOf(this.online.get())) {
            p.sendMessage(this.timeMessage(key, totalSeconds, reason, p.locale()));
        }
    }

    @Override
    public void announce(final CountdownAction action, final int remaining, final @Nullable String reason) {
        for (final Player p : List.copyOf(this.online.get())) {
            p.sendMessage(this.timeMessage(action.key("announce"), remaining, reason, p.locale()));
        }
    }

    @Override
    public void second(final CountdownAction action, final int remaining, final int totalSeconds, final float progress,
                       final @Nullable String reason) {
        for (final Player p : List.copyOf(this.online.get())) {
            this.showSecond(p, action, remaining, progress, reason);
        }
    }

    @Override
    public void joined(final UUID id, final CountdownAction action, final int remaining, final int totalSeconds, final float progress,
                       final @Nullable String reason) {
        final Player p = this.player.apply(id);
        if (p == null) {
            return;
        }
        p.sendMessage(this.timeMessage(action.key("announce"), remaining, reason, p.locale()));
        this.showSecond(p, action, remaining, progress, reason);
    }

    @Override
    public void left(final UUID id) {
        this.bars.remove(id); // the client forgets the bar with the connection
    }

    @Override
    public void cancelled(final CountdownAction action) {
        for (final Player p : List.copyOf(this.online.get())) {
            p.sendMessage(Msg.of(action.key("cancelled")));
            this.hideFor(p, true);
        }
        this.bars.clear();
    }

    @Override
    public void finished(final CountdownAction action) {
        final BridgeConfig config = this.config.get();
        for (final Player p : List.copyOf(this.online.get())) {
            p.sendMessage(Msg.of(action.key("now")));
            final BossBar bar = this.bars.remove(p.getUniqueId());
            final Title title = config.title()
                ? Title.title(GlobalTranslator.render(Msg.of(action.key("title-now")).color(Palette.PRIMARY), p.locale()),
                    Component.empty(), Title.Times.times(Duration.ZERO, Duration.ofSeconds(3), Duration.ofMillis(500)))
                : null;
            this.threads.onPlayer(p, () -> {
                if (bar != null) {
                    p.hideBossBar(bar);
                }
                if (title != null) {
                    p.showTitle(title);
                }
            });
        }
    }

    @Override
    public void clear() {
        for (final Player p : List.copyOf(this.online.get())) {
            this.hideFor(p, false);
        }
        this.bars.clear();
    }

    // ------------------------------------------------------------------ helpers

    /** Boss bar, title and sound for one player and one second, on the player's thread. */
    private void showSecond(final Player p, final CountdownAction action, final int remaining, final float progress,
                            final @Nullable String reason) {
        final BridgeConfig config = this.config.get();
        final Locale locale = p.locale();
        final Component time = this.format.get().duration(Duration.ofSeconds(remaining), locale);
        final Component barName = config.bossBar()
            ? GlobalTranslator.render(Msg.of(action.key(reason == null ? "bar" : "bar-reason"),
                Argument.component("time", time), Argument.component("reason", reasonText(reason))), locale)
            : null;
        final Title title = config.title() && remaining <= config.titleFromSeconds()
            ? Title.title(GlobalTranslator.render(Msg.of(action.key("title"), Argument.component("time", time)).color(Palette.PRIMARY), locale),
                reason == null ? Component.empty() : GlobalTranslator.render(reasonText(reason).color(Palette.TEXT), locale), TITLE_TIMES)
            : null;
        final boolean sound = config.sound() && remaining <= SOUND_SECONDS;
        final UUID id = p.getUniqueId();
        this.threads.onPlayer(p, () -> {
            if (barName != null) {
                final BossBar existing = this.bars.get(id);
                if (existing == null) {
                    final BossBar bar = BossBar.bossBar(barName, progress, BossBar.Color.PINK, BossBar.Overlay.PROGRESS);
                    this.bars.put(id, bar);
                    p.showBossBar(bar);
                } else {
                    existing.name(barName);
                    existing.progress(progress);
                }
            }
            if (title != null) {
                p.showTitle(title);
            }
        });
        if (sound) {
            this.threads.onPlayer(p, () -> p.playSound(Sounds.COUNTDOWN));
        }
    }

    private void hideFor(final Player p, final boolean clearTitle) {
        final BossBar bar = this.bars.remove(p.getUniqueId());
        this.threads.onPlayer(p, () -> {
            if (bar != null) {
                p.hideBossBar(bar);
            }
            if (clearTitle) {
                p.clearTitle();
            }
        });
    }

    /** "The server restarts in 5m." (or with the reason), formatted for one locale; {@code key} is the full key without "-reason". */
    private Component timeMessage(final String key, final int seconds, final @Nullable String reason, final Locale locale) {
        final Component time = this.format.get().duration(Duration.ofSeconds(seconds), locale);
        return Msg.of(key + (reason == null ? "" : "-reason"), Argument.component("time", time),
            Argument.component("reason", reasonText(reason)));
    }

    /** The translated reason for a known key; any other (already validated) key as plain text. */
    static Component reasonText(final @Nullable String reason) {
        if (reason == null) {
            return Component.empty();
        }
        return Reasons.KNOWN.contains(reason) ? Component.translatable(NS + "reason." + reason) : Component.text(reason);
    }

    /** How many players have a boss bar right now (for status and tests). */
    public int bars() {
        return this.bars.size();
    }
}
