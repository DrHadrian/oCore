package de.drhadrian.oPACServerBridge;

import de.drhadrian.oPACServerBridge.claims.ChangeSet;
import de.drhadrian.oPACServerBridge.claims.ClaimService;
import de.drhadrian.oPACServerBridge.claims.ClaimStore;
import de.drhadrian.oPACServerBridge.command.ClaimsCommand;
import de.drhadrian.oPACServerBridge.health.Diagnostics;
import de.drhadrian.oPACServerBridge.health.HealthCheckRunner;
import de.drhadrian.oPACServerBridge.health.PluginChecks;
import de.drhadrian.oPACServerBridge.log.ActionLog;
import de.drhadrian.oPACServerBridge.log.ClaimLog;
import de.drhadrian.oPACServerBridge.log.HistoryEntry;
import de.drhadrian.oPACServerBridge.net.Protocol;
import de.drhadrian.oPACServerBridge.storage.Backends;
import de.drhadrian.oPACServerBridge.storage.ClaimBackend;
import de.drhadrian.oPACServerBridge.storage.StorageConfig;
import de.drhadrian.oPACServerBridge.storage.StorageService;
import de.drhadrian.oPACServerBridge.text.Format;
import de.drhadrian.oPACServerBridge.text.Lang;
import de.drhadrian.oPACServerBridge.ui.OpenDialogs;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRegisterChannelEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Stores purely visual chunk claims and syncs them to the OPAC bridge client mod, which feeds them
 * into Open Parties and Claims' client so Xaero's Minimap and World Map draw them.
 * No block protection is performed.
 *
 * <p><b>Threads (Paper and Folia).</b> Claims belong to no block or chunk, so all of the plugin's state (the claim
 * store, bridge sessions, whom an admin claims for, the active storage) belongs to the <b>global thread</b> and is only
 * changed there. Events, map requests and player commands arrive on the player's own thread: they read what they need
 * from the player there ({@link PlayerView}) and hand it over with {@link Threads#onGlobal}. Storage I/O runs async.
 */
// Not final: MockBukkit loads plugins through a generated subclass.
public class Main extends JavaPlugin implements Listener {
    /** Owner id of claims made for the server itself ("admin claims"). Fixed, so saved claims keep their owner. */
    public static final UUID SERVER_OWNER_ID =
            UUID.nameUUIDFromBytes("opacbridge:server".getBytes(StandardCharsets.UTF_8));

    public static final String NS = "opacbridge";

    /** Read on players' threads (limits, reach) while the global thread replaces it on reload. */
    private volatile BridgeConfig bridgeConfig;
    private Lang lang;
    private Format format;
    private Diagnostics diagnostics;
    private StorageService storage;
    private Threads threads;
    private final OpenDialogs openDialogs = new OpenDialogs();
    private volatile boolean frozen;
    private volatile List<String> configProblems = List.of();
    // global thread only (the store is volatile only so command suggestions on other threads see it, see ownerNames)
    private volatile ClaimStore store;
    private ClaimService service;
    private BridgeChannel channel;
    private final Map<UUID, ActingContext> contexts = new HashMap<>();
    // the active storage: replaced on the global thread, used by async writes and the status check
    private volatile ClaimBackend backend;
    private Threads.Repeating saveTask;
    private Threads.Repeating limitsTask;
    private Threads.Repeating retentionTask;
    /** Action log files and the history queue (logging.*); safe from any thread. */
    private ClaimLog claimLog;
    /** Written by the one async save that runs at a time (see {@link #writing}), read by the status check. */
    private volatile int consecutiveSaveFailures;
    /** True while an async save writes to the backend; at most one runs at a time. */
    private final AtomicBoolean writing = new AtomicBoolean();
    /** Changes whose write failed; put back into the store (on the global thread) by the next save tick or on shutdown. */
    private final AtomicReference<ChangeSet> failed = new AtomicReference<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        addMissingConfigKeys();
        bridgeConfig = loadBridgeConfig();
        lang = new Lang(this, NS);
        lang.load(getConfig().getString("prefix-name", "Claims"));
        String mainWorld = getServer().getWorlds().isEmpty() ? "world" : getServer().getWorlds().getFirst().getName();
        format = new Format(NS, ZoneId.systemDefault(), mainWorld);
        claimLog = new ClaimLog(new ActionLog(getDataFolder().toPath().resolve("logs"), ZoneId.systemDefault(),
                getSLF4JLogger()));
        claimLog.configure(bridgeConfig.logFiles(), bridgeConfig.logHistory());
        store = new ClaimStore();
        if (!openStorage() || !loadClaims()) {
            // Never run with an empty store when the file could not be read: the next save would destroy it.
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        threads = new Threads(this);
        Threads.install(threads);

        service = new ClaimService(store, Main::isKnownDimension, bridgeConfig.limits());
        syncServerOwner();
        channel = new BridgeChannel(this);
        channel.register();
        getServer().getPluginManager().registerEvents(this, this);

        storage = new StorageService(this);
        HealthCheckRunner checks = new HealthCheckRunner(NS, getSLF4JLogger(), threads.async());
        PluginChecks.register(checks, this);
        diagnostics = new Diagnostics(this, NS, "/" + ClaimsCommand.ROOT + " status", checks);
        ClaimsCommand commands = new ClaimsCommand(this);
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS,
                event -> event.registrar().register(commands.build(), "Claim chunks and manage how they look on the map"));

        long period = bridgeConfig.saveIntervalSeconds() * 20L;
        saveTask = threads.timer(this::saveIfDirtyAsync, period, period);
        limitsTask = threads.timer(channel::refreshLimits, 200L, 200L);
        // logging.keep-days: one minute after the start, then once a day
        retentionTask = threads.timer(this::cleanUpOldLogs, 20L * 60, 20L * 60 * 60 * 24);
        diagnostics.startup();
        getSLF4JLogger().info("Loaded {} claims. Bridge channel: {} (protocol v{})", store.totalClaims(),
                Protocol.CHANNEL, Protocol.VERSION);
        getSLF4JLogger().info("{} {} enabled.", getPluginMeta().getName(), getPluginMeta().getVersion());
    }

    /**
     * On Folia this runs while the regions are already stopped: no task can run any more, so only the plugin's own
     * state is saved here (it was only ever changed on the global thread, which has stopped too).
     */
    @Override
    public void onDisable() {
        if (saveTask != null) {
            saveTask.cancel();
        }
        if (limitsTask != null) {
            limitsTask.cancel();
        }
        if (retentionTask != null) {
            retentionTask.cancel();
        }
        // Each step on its own: one that fails is logged and the rest still runs, above all saving the claims.
        disableStep("close the open dialogs", openDialogs::closeAll);
        if (lang != null) {
            disableStep("unload the lang files", lang::unload);
        }
        if (channel != null) {
            disableStep("unregister the plugin channel", channel::unregister);
        }
        if (store != null && backend != null) {
            disableStep("save the claims", () -> {
                awaitWrite(); // an in-flight async write must finish first so it cannot overwrite the newer data
                restoreFailed();
                if (store.isDirty()) {
                    try {
                        backend.save(store.drainChanges());
                    } catch (IOException e) {
                        getSLF4JLogger().error("Could not save claims on shutdown; the latest changes are lost", e);
                    }
                }
            });
            disableStep("save the claim history", () -> {
                List<HistoryEntry> history = claimLog.drain();
                if (!history.isEmpty()) {
                    try {
                        backend.appendHistory(history);
                    } catch (IOException e) {
                        getSLF4JLogger().error("Could not save the last " + history.size()
                                + " claim history entries on shutdown (they are still in the log files)", e);
                    }
                }
            });
            disableStep("close the storage", backend::close);
        }
        if (claimLog != null) {
            disableStep("close the log files", () -> claimLog.files().close());
        }
        Threads.install(null);
    }

    /** One step of {@link #onDisable()}: a failure is logged and the remaining steps still run. */
    private void disableStep(final String what, final Runnable step) {
        try {
            step.run();
        } catch (final RuntimeException | LinkageError e) {
            this.getSLF4JLogger().error("Could not " + what + " while disabling; the rest goes on.", e);
        }
    }

    // ------------------------------------------------------------------ persistence

    /** Creates the configured backend. Returns false (after logging why) if the settings are unusable. */
    private boolean openStorage() {
        StorageConfig sc = bridgeConfig.storage();
        try {
            backend = Backends.create(sc.type(), sc, getDataFolder().toPath(), getClass().getClassLoader());
            return true;
        } catch (IllegalArgumentException e) {
            getSLF4JLogger().error("Invalid storage settings: " + e.getMessage() + ". Disabling.");
            return false;
        }
    }

    private boolean loadClaims() {
        try {
            boolean writeBack = backend.load(store, message -> getSLF4JLogger().warn(message));
            if (writeBack) {
                backend.save(store.fullChangeSet());
            }
            store.clearDirty();
            getSLF4JLogger().info("Claim storage: " + backend.describe());
            return true;
        } catch (IOException e) {
            // Never run with an empty store when the data could not be read: the next save would destroy it.
            getSLF4JLogger().error("Could not load claims from " + backend.describe()
                    + "; disabling to protect existing data", e);
            return false;
        }
    }

    /** Appends options added in newer versions to the admin's config.yml (keeping their values and comments). */
    private void addMissingConfigKeys() {
        try (java.io.InputStream in = getResource("config.yml")) {
            if (in == null) {
                return;
            }
            List<String> added = de.drhadrian.oPACServerBridge.config.ConfigUpdater.addMissing(
                    getDataFolder().toPath().resolve("config.yml"), new String(in.readAllBytes(), StandardCharsets.UTF_8));
            if (!added.isEmpty()) {
                getSLF4JLogger().info("Added new options to config.yml: {}", String.join(", ", added));
                reloadConfig();
            }
        } catch (IOException e) {
            getSLF4JLogger().warn("Could not add new options to config.yml", e);
        }
    }

    /** Reads config.yml, logging every invalid value once and remembering them for the status command. */
    private BridgeConfig loadBridgeConfig() {
        List<String> problems = new ArrayList<>();
        BridgeConfig loaded = BridgeConfig.from(getConfig(), problems::add);
        problems.forEach(problem -> getSLF4JLogger().warn("Invalid config value: {}", problem));
        configProblems = List.copyOf(problems);
        return loaded;
    }

    public List<String> configProblems() {
        return configProblems;
    }

    /** Global thread. */
    private void restoreFailed() {
        ChangeSet lost = failed.getAndSet(null);
        if (lost != null) {
            store.restoreChanges(lost);
        }
    }

    /** Runs on the global thread (save timer): drains the changes there, writes them async. */
    private void saveIfDirtyAsync() {
        if (frozen || !isEnabled()) {
            return; // disabled: onDisable saves whatever is still pending
        }
        restoreFailed();
        if ((!store.isDirty() && !claimLog.hasPending()) || !writing.compareAndSet(false, true)) {
            return;
        }
        ChangeSet changes = store.drainChanges(); // snapshot on the global thread
        List<HistoryEntry> history = claimLog.drain();
        ClaimBackend target = backend;
        threads.async().execute(() -> write(target, changes, history));
    }

    /** Claims first, then the history of the same moment; what fails is kept for the next save. */
    private void write(ClaimBackend target, ChangeSet changes, List<HistoryEntry> history) {
        boolean claimsSaved = false;
        try {
            target.save(changes);
            claimsSaved = true;
            target.appendHistory(history);
            if (consecutiveSaveFailures > 0) {
                getSLF4JLogger().info("Saving claims works again after " + consecutiveSaveFailures + " failed attempt(s).");
                consecutiveSaveFailures = 0;
            }
        } catch (IOException | RuntimeException e) {
            // full stack trace for the first failure only; later ones would just repeat it every save interval
            int failures = consecutiveSaveFailures + 1;
            consecutiveSaveFailures = failures;
            if (failures == 1) {
                getSLF4JLogger().error("Could not save claims to " + target.describe() + " (will retry)", e);
            } else {
                getSLF4JLogger().error("Still cannot save claims (" + failures + " attempts): " + e.getMessage());
            }
            if (!claimsSaved) {
                failed.set(changes);
            }
            claimLog.requeue(history);
        } finally {
            writing.set(false);
        }
    }

    /**
     * Waits (at most 5 seconds) until no async save is writing. Called off the game threads before a storage switch,
     * and on shutdown; never from a running game thread.
     */
    public void awaitWrite() {
        for (int i = 0; i < 100 && writing.get(); i++) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    public ClaimBackend backend() {
        return backend;
    }

    /** Global thread (timer): deletes log files and history entries older than logging.keep-days, async. */
    private void cleanUpOldLogs() {
        int keepDays = bridgeConfig.logKeepDays();
        if (keepDays <= 0 || frozen) {
            return; // 0 keeps everything; during a storage switch the next run catches up
        }
        ClaimBackend target = backend;
        long before = System.currentTimeMillis() - keepDays * 86_400_000L;
        claimLog.files().deleteOlderThan(keepDays).thenAccept(files -> {
            if (files > 0) {
                getSLF4JLogger().info("Deleted {} action log file(s) older than {} days.", files, keepDays);
            }
        });
        threads.async().execute(() -> {
            try {
                int entries = target.deleteHistoryBefore(before);
                if (entries > 0) {
                    getSLF4JLogger().info("Deleted {} claim history entries older than {} days.", entries, keepDays);
                }
            } catch (IOException | RuntimeException e) {
                getSLF4JLogger().warn("Could not delete old claim history: {}", e.getMessage());
            }
        });
    }

    public ClaimLog claimLog() {
        return claimLog;
    }

    // ------------------------------------------------------------------ accessors

    public Threads threads() {
        return threads;
    }

    public OpenDialogs openDialogs() {
        return openDialogs;
    }

    public Lang lang() {
        return lang;
    }

    public Format format() {
        return format;
    }

    public Diagnostics diagnostics() {
        return diagnostics;
    }

    public StorageService storage() {
        return storage;
    }

    /** True while claims are being copied or switched to another storage; claim changes are refused. */
    public boolean frozen() {
        return frozen;
    }

    /** Global thread. */
    public void setFrozen(boolean frozen) {
        this.frozen = frozen;
    }

    public int consecutiveSaveFailures() {
        return consecutiveSaveFailures;
    }

    /** Puts changes whose write failed back into the store (global thread). */
    public void flushFailedChanges() {
        restoreFailed();
    }

    /** Global thread. */
    public void restoreChanges(ChangeSet changes) {
        store.restoreChanges(changes);
    }

    /** Makes an already verified backend the active one and writes its type into config.yml (global thread). */
    public void adoptBackend(ClaimBackend next, String type) {
        ClaimBackend old = backend;
        backend = next;
        consecutiveSaveFailures = 0;
        threads.async().execute(old::close); // MySQL: closing the pool talks to the database
        try {
            StorageService.writeStorageType(getDataFolder().toPath().resolve("config.yml"), type);
            reloadConfig();
            bridgeConfig = BridgeConfig.from(getConfig());
        } catch (IOException e) {
            getSLF4JLogger().warn("Could not write storage.type to config.yml; set it to {} yourself", type, e);
        }
    }

    public BridgeConfig config() {
        return bridgeConfig;
    }

    /** Global thread only (owner names for suggestions: {@link ClaimStore#ownerNames()}, safe from any thread). */
    public ClaimStore store() {
        return store;
    }

    public ClaimService service() {
        return service;
    }

    public BridgeChannel channel() {
        return channel;
    }

    /** Reloads config.yml and the lang files (global thread); the reload checks and the reply follow in the command. */
    public void reloadBridgeConfig(CommandSender sender) {
        reloadConfig();
        lang.load(getConfig().getString("prefix-name", "Claims"));
        BridgeConfig previous = bridgeConfig;
        bridgeConfig = loadBridgeConfig();
        claimLog.configure(bridgeConfig.logFiles(), bridgeConfig.logHistory());
        String configured = bridgeConfig.storage().type();
        if (!configured.equals(backend.type()) && StorageConfig.canonicalType(configured) != null) {
            storage.switchTo(sender, StorageConfig.canonicalType(configured));
        } else if (!bridgeConfig.storage().equals(previous.storage())) {
            getSLF4JLogger().warn("Storage connection settings changed in config.yml; they take effect after a server "
                    + "restart (currently using {}).", backend.describe());
        }
        service.setLimits(bridgeConfig.limits());
        if (syncServerOwner() && store.count(SERVER_OWNER_ID) > 0) {
            channel.broadcastOwner(SERVER_OWNER_ID);
        }
        channel.sendLimitsToAll();
    }

    /** Makes the server's display record match config.yml (global thread). Returns true if its name or color changed. */
    private boolean syncServerOwner() {
        ClaimStore.Owner owner = store.ownerOrCreate(SERVER_OWNER_ID, bridgeConfig.serverClaimName());
        boolean changed = !owner.name.equals(bridgeConfig.serverClaimName()) || owner.color != bridgeConfig.serverClaimColor();
        if (changed) {
            owner.name = bridgeConfig.serverClaimName();
            owner.color = bridgeConfig.serverClaimColor();
            store.markDirty();
        }
        return changed;
    }

    // ------------------------------------------------------------------ handing work to the global thread

    /**
     * Reads the player on their own thread, then runs {@code task} with that view on the global thread. Runs at once
     * where those threads are the current one (always on Paper); dropped if the player leaves first.
     */
    public void withView(Player player, Consumer<PlayerView> task) {
        threads.onPlayer(player, () -> {
            PlayerView view = PlayerView.of(player, bridgeConfig);
            threads.onGlobal(() -> task.accept(view));
        });
    }

    // ------------------------------------------------------------------ acting as server / as another player (global)

    /** Whom this player's map claims are currently made for. Falls back to themselves if the permission is gone. */
    public ActingContext contextOf(PlayerView view) {
        ActingContext context = contexts.get(view.id());
        if (context == null) {
            return ActingContext.SELF;
        }
        if (!mayAct(view, context)) {
            contexts.remove(view.id());
            return ActingContext.SELF;
        }
        return context;
    }

    private static boolean mayAct(PlayerView view, ActingContext context) {
        return switch (context.kind()) {
            case Protocol.CONTEXT_SERVER -> view.adminServer();
            case Protocol.CONTEXT_PLAYER -> view.adminImpersonate();
            default -> true;
        };
    }

    public ActingContext serverContext() {
        return new ActingContext(Protocol.CONTEXT_SERVER, SERVER_OWNER_ID, bridgeConfig.serverClaimName());
    }

    public void setContext(PlayerView view, ActingContext context) {
        if (context.isSelf()) {
            contexts.remove(view.id());
        } else {
            contexts.put(view.id(), context);
            store.ownerOrCreate(context.id(), context.name());
        }
        channel.sendContext(view);
    }

    /** Claim limit that applies to this player's map actions right now (depends on whom they claim for). */
    public int effectiveLimit(PlayerView view) {
        ActingContext context = contextOf(view);
        return switch (context.kind()) {
            case Protocol.CONTEXT_SERVER -> Integer.MAX_VALUE;
            case Protocol.CONTEXT_PLAYER ->
                    bridgeConfig.adminActionsIgnoreLimits() ? Integer.MAX_VALUE : bridgeConfig.defaultClaimLimit();
            default -> view.ownLimit();
        };
    }

    /** Reach (in chunks, 0 = unlimited) that applies to this player's map actions right now. */
    public int effectiveDistance(PlayerView view) {
        return contextOf(view).isSelf() ? view.ownDistance() : 0;
    }

    // ------------------------------------------------------------------ claim handling (global)

    /** Dimension key as the client knows it, e.g. "minecraft:overworld". */
    public static String dimensionOf(World world) {
        return world.getKey().toString();
    }

    private static boolean isKnownDimension(String key) {
        for (World world : Bukkit.getWorlds()) {
            if (dimensionOf(world).equals(key)) {
                return true;
            }
        }
        return false;
    }

    public ClaimService.Actor actorFor(PlayerView view) {
        ActingContext context = contextOf(view);
        return switch (context.kind()) {
            case Protocol.CONTEXT_SERVER, Protocol.CONTEXT_PLAYER ->
                    new ClaimService.Actor(context.id(), context.name(), true, effectiveLimit(view),
                            view.dimension(), view.chunkX(), view.chunkZ(), 0);
            default -> new ClaimService.Actor(view.id(), view.name(), view.bypass(), view.ownLimit(),
                    view.dimension(), view.chunkX(), view.chunkZ(), view.ownDistance());
        };
    }

    /** Applies a claim/unclaim request for a player and broadcasts the result to all bridge clients (global thread). */
    public ClaimService.Outcome handleRequest(PlayerView view, Protocol.ClaimRequest request) {
        boolean allowed = request.action() == Protocol.ACTION_CLAIM ? view.canClaim() : view.canUnclaim();
        if (!allowed) {
            return ClaimService.Outcome.fail(Protocol.STATUS_NO_PERMISSION, ClaimService.Note.of("no-permission"));
        }
        if (frozen) {
            return ClaimService.Outcome.fail(Protocol.STATUS_INVALID, ClaimService.Note.of("busy"));
        }
        ClaimService.Actor actor = actorFor(view);
        ClaimService.Outcome outcome = service.apply(actor, request);
        channel.broadcast(outcome, actor.id());
        logChanges(view, actor, request.action(), outcome);
        return outcome;
    }

    /**
     * One history entry per request: claims for whom they were made (the actor's target), unclaims per previous
     * owner. The real player is always the actor, also when claiming for the server or someone else.
     */
    private void logChanges(PlayerView view, ClaimService.Actor actor, int action, ClaimService.Outcome outcome) {
        if (outcome.changed() == 0) {
            return;
        }
        if (action == Protocol.ACTION_CLAIM) {
            for (ClaimService.Change change : outcome.changes()) {
                claimLog.record(ClaimLog.chunks(HistoryEntry.CLAIM, view.name(), view.id(), actor.id(), actor.name(),
                        change.dimension(), change.chunks()));
            }
        } else {
            for (ClaimService.Change change : outcome.removedFrom()) {
                ClaimStore.Owner owner = store.owner(change.owner());
                claimLog.record(ClaimLog.chunks(HistoryEntry.UNCLAIM, view.name(), view.id(), change.owner(),
                        owner == null ? null : owner.name, change.dimension(), change.chunks()));
            }
        }
    }

    // ------------------------------------------------------------------ events (on the player's thread)

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        String name = event.getPlayer().getName();
        threads.onGlobal(() -> {
            ClaimStore.Owner owner = store.owner(id);
            if (owner != null && !owner.name.equals(name)) {
                owner.name = name; // keep display names current after a rename
                store.markDirty();
                if (store.count(id) > 0) {
                    channel.broadcastOwner(id);
                }
            }
        });
    }

    @EventHandler
    public void onRegisterChannel(PlayerRegisterChannelEvent event) {
        if (Protocol.CHANNEL.equals(event.getChannel())) {
            withView(event.getPlayer(), channel::onChannelRegistered);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        openDialogs.forget(id);
        threads.onGlobal(() -> {
            contexts.remove(id);
            channel.drop(id);
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent event) {
        openDialogs.closeFor(event.getEntity());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        openDialogs.closeFor(event.getPlayer());
    }
}
