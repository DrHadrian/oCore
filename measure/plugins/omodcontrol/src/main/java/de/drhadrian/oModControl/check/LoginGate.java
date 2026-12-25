package de.drhadrian.oModControl.check;

import com.destroystokyo.paper.ClientOption;
import com.destroystokyo.paper.event.player.PlayerConnectionCloseEvent;
import de.drhadrian.oModControl.protocol.Entry;
import de.drhadrian.oModControl.protocol.Protocol;
import de.drhadrian.oModControl.text.Msg;
import de.drhadrian.oModControl.text.Palette;
import io.papermc.paper.connection.PlayerConfigurationConnection;
import io.papermc.paper.connection.PlayerConnection;
import io.papermc.paper.event.connection.configuration.AsyncPlayerConnectionConfigureEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;
import net.kyori.adventure.translation.GlobalTranslator;
import net.kyori.adventure.translation.Translator;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.messaging.PluginMessageListener;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;

/**
 * Checks every login before the player enters the world.
 *
 * <p>The client mod says hello on {@value Protocol#CHANNEL} as soon as the configuration phase
 * starts; the server answers with a challenge, the client sends its report. When Paper fires
 * {@link AsyncPlayerConnectionConfigureEvent} (on its own async thread, which may wait), the login
 * waits up to {@code check.timeout-seconds} for that report, has it checked, sends the verdict and
 * either lets the player continue or disconnects them with the reason in their game language. In
 * report-only mode nobody is disconnected, and exempt players aren't either.
 *
 * <p>Permissions can't be checked here (there is no player object yet).
 */
public final class LoginGate implements Listener, PluginMessageListener {

    /** Conversations nobody finished (the client disconnected first) are dropped after this. */
    static final long SESSION_LIFETIME_MILLIS = 120_000;
    /** At most this many required actions are listed on the disconnect screen. */
    static final int MAX_LINES = 6;

    private final Plugin plugin;
    private final CheckService service;
    private final LongSupplier clock;
    private final Logger logger;
    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();
    private volatile long lastProtocolWarning;

    public LoginGate(final Plugin plugin, final CheckService service, final LongSupplier clock, final Logger logger) {
        this.plugin = plugin;
        this.service = service;
        this.clock = clock;
        this.logger = logger;
    }

    /** Conversations in progress (status line, tests). */
    public int open() {
        return this.sessions.size();
    }

    // ------------------------------------------------------------------ messages from clients

    @Override
    public void onPluginMessageReceived(final String channel, final Player player, final byte[] message) {
        // Only the configuration phase matters; the connection-based method below gets those messages.
    }

    @Override
    public void onPluginMessageReceived(final String channel, final PlayerConnection connection, final byte[] message) {
        if (!Protocol.CHANNEL.equals(channel) || !(connection instanceof final PlayerConfigurationConnection configuring)) {
            return;
        }
        try {
            final UUID id = configuring.getProfile().getId();
            if (id == null) {
                return;
            }
            this.prune();
            final Session session = this.sessions.computeIfAbsent(id, ignored -> new Session(this.clock.getAsLong()));
            session.receive(message, this.service.rules().version()).ifPresent(answer ->
                configuring.sendPluginMessage(this.plugin, Protocol.CHANNEL, Protocol.encode(answer)));
        } catch (final RuntimeException e) {
            this.logger.error("Error while handling a message from the oModControl client mod", e);
        }
    }

    private void prune() {
        final long now = this.clock.getAsLong();
        this.sessions.values().removeIf(s -> now - s.created() > SESSION_LIFETIME_MILLIS);
    }

    @EventHandler
    public void onClose(final PlayerConnectionCloseEvent event) {
        this.sessions.remove(event.getPlayerUniqueId());
    }

    // ------------------------------------------------------------------ the login

    @EventHandler(priority = EventPriority.HIGH)
    public void onConfigure(final AsyncPlayerConnectionConfigureEvent event) {
        final PlayerConfigurationConnection connection = event.getConnection();
        final UUID id = connection.getProfile().getId();
        final String name = connection.getProfile().getName() == null ? "?" : connection.getProfile().getName();
        if (id == null) {
            return;
        }
        try {
            final CheckService.Outcome outcome = this.check(id, name);
            this.apply(connection, id, name, outcome);
        } catch (final RuntimeException e) {
            // Our own error: never the player's fault, so they are let in.
            this.logger.error("Error while checking the mods of " + name + " (" + id + "); they were let in", e);
        } finally {
            this.sessions.remove(id);
        }
    }

    /** Waits for the client's report (this thread may wait) and has it checked. */
    CheckService.Outcome check(final UUID id, final String name) {
        if (!this.service.active()) {
            return this.service.check(id, name, "", List.of()).join();
        }
        final CheckSettings settings = this.service.settings();
        final Session session = this.sessions.computeIfAbsent(id, ignored -> new Session(this.clock.getAsLong()));
        final List<Entry> entries;
        try {
            entries = session.report().get(settings.timeoutSeconds(), TimeUnit.SECONDS);
        } catch (final TimeoutException e) {
            if (session.hello() == null) {
                return this.service.missing(id, name);
            }
            this.protocolProblem(name, id, "the report didn't arrive in time");
            return this.service.error(id, name, companionOf(session));
        } catch (final ExecutionException e) {
            this.protocolProblem(name, id, e.getCause() == null ? e.getMessage() : e.getCause().getMessage());
            return this.service.error(id, name, companionOf(session));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return this.service.error(id, name, companionOf(session));
        }
        // The check itself waits at most lookup-seconds for Modrinth; the rest is in memory.
        return this.service.check(id, name, companionOf(session), entries).orTimeout(settings.lookupSeconds() + 10L, TimeUnit.SECONDS)
            .exceptionally(error -> {
                this.logger.error("Checking the mods of " + name + " (" + id + ") took too long; they were let in", error);
                return null;
            }).join();
    }

    private static String companionOf(final Session session) {
        final Protocol.Hello hello = session.hello();
        return hello == null ? "" : hello.companion();
    }

    private void protocolProblem(final String name, final UUID id, final @Nullable String reason) {
        final long now = this.clock.getAsLong();
        // Every connection could cause this; one line per player, at most every few seconds overall.
        if (now - this.lastProtocolWarning > 5_000) {
            this.lastProtocolWarning = now;
            this.logger.warn("The oModControl client mod of " + name + " (" + id + ") sent an unusable answer: " + reason);
        }
    }

    /** Sends the verdict and, unless only reporting, disconnects refused players with the reason. */
    private void apply(final PlayerConfigurationConnection connection, final UUID id, final String name, final CheckService.@Nullable Outcome outcome) {
        if (outcome == null || outcome.status() == CheckService.Status.OFF || outcome.status() == CheckService.Status.INTERNAL) {
            return;
        }
        final boolean reportOnly = this.service.settings().reportOnly();
        final boolean exempt = this.service.exemption(id) != null;
        // Report-only mode and exempt players: checked and told what would be needed, never refused.
        final boolean lenient = reportOnly || exempt;
        if (outcome.status() == CheckService.Status.CHECKED || outcome.status() == CheckService.Status.ERROR) {
            // Clients that answered get the verdict, so their mod can show what to fix (or what is recommended).
            final Protocol.Verdict verdict = lenient && outcome.verdict().result() != Protocol.Result.OK
                ? new Protocol.Verdict(Protocol.Result.OK, outcome.verdict().ruleVersion(), outcome.verdict().deadline(), outcome.verdict().packUrl(),
                    outcome.verdict().actions().stream().map(a -> new Protocol.Action(a.type(), false, a.name(), a.project(), a.version(), a.url(),
                        a.sha512(), a.fileName())).toList())
                : outcome.verdict();
            connection.sendPluginMessage(this.plugin, Protocol.CHANNEL, Protocol.encode(verdict));
        }
        if (!outcome.refused()) {
            return;
        }
        if (lenient) {
            this.logger.info((exempt ? "Exempt: " : "Report-only: ") + name + " (" + id + ") would have been refused (" + describe(outcome) + ").");
            return;
        }
        this.logger.info(name + " (" + id + ") was refused by the mod check (" + describe(outcome) + ").");
        connection.disconnect(GlobalTranslator.render(this.reason(outcome), localeOf(connection)));
    }

    private static Locale localeOf(final PlayerConfigurationConnection connection) {
        try {
            final Locale locale = Translator.parseLocale(connection.getClientOption(ClientOption.LOCALE));
            return locale == null ? Locale.ENGLISH : locale;
        } catch (final RuntimeException e) {
            return Locale.ENGLISH;
        }
    }

    static String describe(final CheckService.Outcome outcome) {
        return switch (outcome.status()) {
            case MISSING -> "no client mod";
            case ERROR -> "unusable answer from the client mod";
            case CHECKED -> outcome.evaluation().result().name().toLowerCase(Locale.ROOT) + ": " + outcome.verdict().actions().stream()
                .filter(Protocol.Action::required).map(a -> a.type().name().toLowerCase(Locale.ROOT) + " " + a.name()).toList();
            case INTERNAL, OFF -> "not checked";
        };
    }

    /** The disconnect screen. Not chat: no prefix, values in the palette. */
    Component reason(final CheckService.Outcome outcome) {
        final String packUrl = this.service.settings().packUrl();
        final Component pack = packUrl.isEmpty() ? Component.empty()
            : Msg.of("omodcontrol.kick.pack", Argument.component("url", Component.text(packUrl, Palette.PRIMARY)));
        return switch (outcome.status()) {
            case MISSING -> Msg.of("omodcontrol.kick.missing", Argument.component("pack", pack));
            case ERROR, INTERNAL, OFF -> Msg.of("omodcontrol.kick.error");
            case CHECKED -> outcome.evaluation().result() == Protocol.Result.BLOCKED
                ? Msg.of("omodcontrol.kick.blocked")
                : Msg.of("omodcontrol.kick.fix", Argument.component("list", this.lines(outcome.verdict().actions())));
        };
    }

    private Component lines(final List<Protocol.Action> actions) {
        final List<Protocol.Action> required = actions.stream().filter(Protocol.Action::required).toList();
        Component out = Component.empty();
        for (int i = 0; i < Math.min(MAX_LINES, required.size()); i++) {
            final Protocol.Action action = required.get(i);
            final String key = switch (action.type()) {
                case INSTALL -> "omodcontrol.kick.line-install";
                case UPDATE -> "omodcontrol.kick.line-update";
                case DISABLE -> "omodcontrol.kick.line-remove";
                case RECOMMEND -> "omodcontrol.kick.line-install";
            };
            out = out.append(Component.newline()).append(Msg.of(key, Argument.string("name", action.name())));
        }
        if (required.size() > MAX_LINES) {
            out = out.append(Component.newline()).append(Msg.of("omodcontrol.kick.line-more",
                Argument.string("count", String.valueOf(required.size() - MAX_LINES))));
        }
        return out;
    }
}
