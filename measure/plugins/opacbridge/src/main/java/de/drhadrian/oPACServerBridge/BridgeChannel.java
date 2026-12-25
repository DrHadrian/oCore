package de.drhadrian.oPACServerBridge;

import de.drhadrian.oPACServerBridge.claims.ClaimGroup;
import de.drhadrian.oPACServerBridge.claims.ClaimService;
import de.drhadrian.oPACServerBridge.claims.ClaimStore;
import de.drhadrian.oPACServerBridge.net.Protocol;
import de.drhadrian.oPACServerBridge.command.ClaimsCommand;
import de.drhadrian.oPACServerBridge.command.Reply;
import de.drhadrian.oPACServerBridge.net.WireException;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.kyori.adventure.translation.GlobalTranslator;
import de.drhadrian.oPACServerBridge.net.WireReader;
import org.bukkit.entity.Player;
import org.bukkit.plugin.messaging.Messenger;
import org.bukkit.plugin.messaging.PluginMessageListener;

import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Plugin-messaging glue: talks to the OPAC bridge client mod over the "opacbridge:main" channel.
 * Only players whose client announced itself with HELLO (a "session") receive claim data.
 *
 * <p>Threads: incoming messages arrive on the sender's own thread (Folia: their region's), are decoded there,
 * the player is read there ({@link PlayerView}) and the rest runs on the <b>global thread</b>, which owns the
 * sessions and all claim data. Outgoing plugin messages are sent from the global thread: sending only queues a
 * packet on the player's connection, which is safe from any thread, and one sending thread keeps every client's
 * messages in order (owner before claims, snapshot begin before end).
 */
public final class BridgeChannel implements PluginMessageListener {

    /** A client may restart its handshake at most this often; every HELLO costs a full snapshot. */
    private static final long MIN_HELLO_INTERVAL_MILLIS = 2000;

    private static final class Session {
        long windowStartMillis;
        int requestsInWindow;
        /** What the client was last told, so permission changes (rank updates) can be pushed. */
        int lastLimit = -1;
        int lastDistance = -1;
    }

    /** Where outgoing messages go; tests record them instead. */
    interface Outbox {
        void send(Player player, byte[] data);
    }

    private final Main plugin;
    private final Outbox outbox;
    // global thread only
    private final Map<UUID, Session> sessions = new HashMap<>();
    private final Map<UUID, Long> lastHello = new HashMap<>();

    public BridgeChannel(Main plugin) {
        this(plugin, (player, data) -> player.sendPluginMessage(plugin, Protocol.CHANNEL, data));
    }

    BridgeChannel(Main plugin, Outbox outbox) {
        this.plugin = plugin;
        this.outbox = outbox;
    }

    public void register() {
        Messenger messenger = plugin.getServer().getMessenger();
        messenger.registerOutgoingPluginChannel(plugin, Protocol.CHANNEL);
        messenger.registerIncomingPluginChannel(plugin, Protocol.CHANNEL, this);
    }

    public void unregister() {
        Messenger messenger = plugin.getServer().getMessenger();
        messenger.unregisterOutgoingPluginChannel(plugin, Protocol.CHANNEL);
        messenger.unregisterIncomingPluginChannel(plugin, Protocol.CHANNEL, this);
        sessions.clear();
        lastHello.clear();
    }

    /** Global thread. */
    public boolean hasSession(UUID playerId) {
        return sessions.containsKey(playerId);
    }

    public void drop(UUID playerId) {
        sessions.remove(playerId);
        lastHello.remove(playerId);
    }

    // ------------------------------------------------------------------ incoming

    /** Decodes on the arriving thread (pure), then reads the player on their thread and goes on on the global one. */
    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        if (!Protocol.CHANNEL.equals(channel)) {
            return;
        }
        try {
            WireReader reader = new WireReader(message);
            switch (reader.readByte()) {
                case Protocol.C2S_HELLO -> {
                    Protocol.ClientHello hello = Protocol.decodeHello(reader);
                    plugin.withView(player, view -> guarded(view, () -> onHello(view, hello)));
                }
                case Protocol.C2S_CLAIM_REQUEST -> {
                    Protocol.ClaimRequest request = Protocol.decodeClaimRequest(reader);
                    plugin.withView(player, view -> guarded(view, () -> onClaimRequest(view, request)));
                }
                default -> {
                    // unknown message id: ignore (forward compatibility)
                }
            }
        } catch (WireException e) {
            plugin.getSLF4JLogger().debug("Ignoring malformed bridge message from {}: {}", player.getName(), e.getMessage());
        } catch (RuntimeException e) {
            failed(player, player.getName(), player.getUniqueId(), e);
        }
    }

    /** A bug or bad input must never escape into a server thread; log it and keep the session alive. */
    private void guarded(PlayerView view, Runnable work) {
        try {
            work.run();
        } catch (RuntimeException e) {
            failed(view.player(), view.name(), view.id(), e);
        }
    }

    private void failed(Player player, String name, UUID id, RuntimeException e) {
        plugin.getSLF4JLogger().error("Unexpected error while handling a bridge message from " + name + " (" + id + ")", e);
        Reply.error(player, "opacbridge.common.internal-error");
    }

    private void onHello(PlayerView view, Protocol.ClientHello hello) {
        if (hello.protocolVersion() != Protocol.VERSION) {
            plugin.getSLF4JLogger().warn("{} runs bridge protocol v{} ({}) but this plugin speaks v{}; ignoring them.",
                    view.name(), hello.protocolVersion(), hello.bridgeVersion(), Protocol.VERSION);
            return;
        }
        if (!view.player().isOnline()) {
            return; // left while the message was handed over
        }
        long now = System.currentTimeMillis();
        Long previous = lastHello.put(view.id(), now);
        if (previous != null && now - previous < MIN_HELLO_INTERVAL_MILLIS) {
            return; // flood protection: a snapshot per HELLO is expensive
        }
        // The client may send HELLO a moment before its minecraft:register arrives. Paper silently drops data sent on
        // a channel the client has not registered yet, so in that case the state is (re)sent once the registration
        // arrives (see onChannelRegistered).
        sessions.put(view.id(), new Session());
        sendFull(view);
    }

    /**
     * The client announced the channel (global thread). If it already said HELLO, whatever was sent before was
     * dropped: send again.
     */
    public void onChannelRegistered(PlayerView view) {
        if (sessions.containsKey(view.id())) {
            sendFull(view);
        }
    }

    /** The refusal reason as plain text in the player's language (the map UI shows it as-is). */
    private static String renderNote(Locale locale, ClaimService.Note note) {
        if (note == null) {
            return "";
        }
        Component translated = GlobalTranslator.render(ClaimsCommand.resultComponent(note), locale);
        return PlainTextComponentSerializer.plainText().serialize(translated);
    }

    private void onClaimRequest(PlayerView view, Protocol.ClaimRequest request) {
        Session session = sessions.get(view.id());
        if (session == null || !allow(session)) {
            return;
        }
        ClaimService.Outcome outcome = plugin.handleRequest(view, request);
        send(view.player(), Protocol.result(request.requestId(), outcome.status(), outcome.changed(),
                renderNote(view.locale(), outcome.note())));
    }

    private boolean allow(Session session) {
        long now = System.currentTimeMillis();
        if (now - session.windowStartMillis >= 1000) {
            session.windowStartMillis = now;
            session.requestsInWindow = 0;
        }
        return ++session.requestsInWindow <= plugin.config().requestsPerSecond();
    }

    // ------------------------------------------------------------------ outgoing (global thread)

    /** Sends welcome, all owner records and a full claim snapshot to one player. */
    public void sendFull(PlayerView view) {
        ClaimStore store = plugin.store();
        Player player = view.player();
        send(player, Protocol.welcome(plugin.effectiveLimit(view), plugin.effectiveDistance(view), view.bypass()));
        rememberLimits(view);

        Set<UUID> ownerIds = new LinkedHashSet<>(store.ownersWithClaims());
        if (store.owner(view.id()) != null) {
            ownerIds.add(view.id());
        }
        for (UUID id : ownerIds) {
            byte[] message = ownerMessage(store, id);
            if (message != null) {
                send(player, message);
            }
        }

        send(player, Protocol.snapshotBegin(store.totalClaims()));
        for (String dimension : store.dimensions()) {
            for (byte[] frame : Protocol.claims(dimension, store.groupsFor(dimension))) {
                send(player, frame);
            }
        }
        send(player, Protocol.snapshotEnd());
        if (!plugin.contextOf(view).isSelf()) {
            sendContext(view);
        }
    }

    /**
     * Tells one player's client whom their map claims are made for (themselves, the server or another player),
     * together with the claim limit and reach that apply then.
     */
    public void sendContext(PlayerView view) {
        if (!sessions.containsKey(view.id())) {
            return;
        }
        ActingContext context = plugin.contextOf(view);
        if (!context.isSelf()) {
            byte[] owner = ownerMessage(plugin.store(), context.id());
            if (owner != null) {
                send(view.player(), owner); // the client must know the target's name and color first
            }
        }
        send(view.player(), Protocol.context(context.kind(), context.id(), context.name()));
        sendLimits(view);
    }

    private void sendLimits(PlayerView view) {
        send(view.player(), Protocol.limits(plugin.effectiveLimit(view), plugin.effectiveDistance(view)));
        rememberLimits(view);
    }

    private void rememberLimits(PlayerView view) {
        Session session = sessions.get(view.id());
        if (session != null) {
            session.lastLimit = plugin.effectiveLimit(view);
            session.lastDistance = plugin.effectiveDistance(view);
        }
    }

    /**
     * Pushes new claim limits and reach to clients whose permissions changed since they were last told
     * (a rank promotion, a permission plugin reload). Runs periodically on the global thread; each player's
     * permissions are read on their own thread first.
     */
    public void refreshLimits() {
        forEachSession(view -> {
            Session session = sessions.get(view.id());
            if (session != null && (session.lastLimit != plugin.effectiveLimit(view)
                    || session.lastDistance != plugin.effectiveDistance(view))) {
                sendLimits(view);
            }
        });
    }

    /** Reads every player with a session on their own thread, then runs {@code task} for them on the global thread. */
    private void forEachSession(java.util.function.Consumer<PlayerView> task) {
        for (UUID id : List.copyOf(sessions.keySet())) {
            Player player = plugin.getServer().getPlayer(id);
            if (player != null) {
                plugin.withView(player, view -> {
                    if (sessions.containsKey(view.id())) {
                        task.accept(view);
                    }
                });
            }
        }
    }

    /** Announces one owner's name/color/title to every connected bridge client. */
    public void broadcastOwner(UUID ownerId) {
        byte[] message = ownerMessage(plugin.store(), ownerId);
        if (message != null) {
            broadcastRaw(message);
        }
    }

    /** Broadcasts the effects of a claim request: introduce the owner if new, then the chunk deltas. */
    public void broadcast(ClaimService.Outcome outcome, UUID claimer) {
        if (outcome.ownerIntroduced()) {
            broadcastOwner(claimer);
        }
        broadcastChanges(outcome.changes());
    }

    public void broadcastChanges(List<ClaimService.Change> changes) {
        for (ClaimService.Change change : changes) {
            List<ClaimGroup> groups = List.of(new ClaimGroup(change.owner(), change.chunks()));
            for (byte[] frame : Protocol.claims(change.dimension(), groups)) {
                broadcastRaw(frame);
            }
        }
    }

    /** After a reload: every client gets its limits again (read on each player's thread first). */
    public void sendLimitsToAll() {
        forEachSession(this::sendLimits);
    }

    private static byte[] ownerMessage(ClaimStore store, UUID id) {
        ClaimStore.Owner owner = store.owner(id);
        return owner == null ? null : Protocol.owner(id, owner.name, owner.color, owner.claimName);
    }

    private void broadcastRaw(byte[] data) {
        for (Iterator<UUID> it = sessions.keySet().iterator(); it.hasNext(); ) {
            Player player = plugin.getServer().getPlayer(it.next());
            if (player == null || !player.isOnline()) {
                it.remove();
                continue;
            }
            send(player, data);
        }
    }

    private void send(Player player, byte[] data) {
        outbox.send(player, data);
    }
}
