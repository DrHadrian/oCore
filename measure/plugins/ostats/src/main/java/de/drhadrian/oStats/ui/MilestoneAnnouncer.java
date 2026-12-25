package de.drhadrian.oStats.ui;

import de.drhadrian.oStats.Threads;
import de.drhadrian.oStats.stats.Milestone;
import de.drhadrian.oStats.stats.MilestoneService;
import de.drhadrian.oStats.stats.StatCatalog;
import de.drhadrian.oStats.stats.TrackingService;
import de.drhadrian.oStats.text.Msg;
import de.drhadrian.oStats.text.Texts;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Shows reached milestones on the action bar (no prefix, guideline §6), built per viewer so the
 * values use their language and distance unit. The player hears {@link Sounds#MILESTONE}; for
 * community goals everyone hears the softer {@link Sounds#COMMUNITY_GOAL}.
 */
public final class MilestoneAnnouncer implements MilestoneService.Announcer {

    private final TrackingService tracking;
    private final Texts texts;

    public MilestoneAnnouncer(final TrackingService tracking, final Texts texts) {
        this.tracking = tracking;
        this.texts = texts;
    }

    /** "Active playtime: 100h" for the viewer's language and distance unit. */
    public static Component name(final Milestone milestone, final Texts texts, final Locale locale, final String distanceUnit) {
        final StatCatalog.Definition definition = StatCatalog.get(milestone.stat());
        final Component value = definition == null ? texts.number(milestone.threshold(), locale)
            : texts.value(definition.unit(), milestone.threshold(), locale, distanceUnit);
        return Msg.of("ostats.milestone.name", Argument.component("stat", Msg.of("ostats.stat." + milestone.stat())),
            Argument.component("value", value));
    }

    private Component name(final Milestone milestone, final Player viewer) {
        final String unit = this.tracking.setting(viewer.getUniqueId(), TrackingService.DISTANCE_UNIT, this.tracking.config().distanceUnit());
        return name(milestone, this.texts, viewer.locale(), unit);
    }

    @Override
    public void reached(final UUID player, final String name, final List<Milestone> reached, final List<Milestone> everyone) {
        final Player self = Bukkit.getPlayer(player);
        if (self != null) {
            final Milestone first = reached.getFirst();
            self.sendActionBar(reached.size() == 1
                ? Msg.of("ostats.milestone.reached-own", Argument.component("milestone", this.name(first, self)))
                : Msg.of("ostats.milestone.reached-own-more", Argument.component("milestone", this.name(first, self)),
                    Argument.component("count", this.texts.number(reached.size() - 1, self.locale()))));
            Threads.forPlayer(self, () -> self.playSound(Sounds.MILESTONE));
        }
        if (everyone.isEmpty()) {
            return;
        }
        final Milestone shown = everyone.getFirst();
        for (final Player other : Bukkit.getOnlinePlayers()) {
            if (!other.getUniqueId().equals(player)) {
                other.sendActionBar(Msg.of("ostats.milestone.reached", Argument.string("player", name),
                    Argument.component("milestone", this.name(shown, other))));
            }
        }
    }

    @Override
    public void community(final List<Milestone> goals) {
        final Milestone first = goals.getFirst();
        for (final Player player : Bukkit.getOnlinePlayers()) {
            player.sendActionBar(Msg.of("ostats.milestone.community", Argument.component("goal", this.name(first, player))));
            Threads.forPlayer(player, () -> player.playSound(Sounds.COMMUNITY_GOAL));
        }
    }
}
