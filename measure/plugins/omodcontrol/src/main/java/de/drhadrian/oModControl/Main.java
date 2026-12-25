package de.drhadrian.oModControl;

import de.drhadrian.oModControl.check.CheckService;
import de.drhadrian.oModControl.check.CheckSettings;
import de.drhadrian.oModControl.check.FileLookup;
import de.drhadrian.oModControl.check.Installs;
import de.drhadrian.oModControl.check.LoginGate;
import de.drhadrian.oModControl.command.HistoryCommands;
import de.drhadrian.oModControl.command.ModsCommand;
import de.drhadrian.oModControl.command.PlayerCommands;
import de.drhadrian.oModControl.command.QueueCommands;
import de.drhadrian.oModControl.listener.StaffNotice;
import de.drhadrian.oModControl.command.RuleCommands;
import de.drhadrian.oModControl.check.ExemptService;
import de.drhadrian.oModControl.check.RuleService;
import de.drhadrian.oModControl.command.Permissions;
import de.drhadrian.oModControl.command.StorageCommands;
import de.drhadrian.oModControl.config.ConfigFile;
import de.drhadrian.oModControl.config.ConfigProblem;
import de.drhadrian.oModControl.config.PluginConfig;
import de.drhadrian.oModControl.health.ConfigCheck;
import de.drhadrian.oModControl.health.DependenciesCheck;
import de.drhadrian.oModControl.health.Diagnostics;
import de.drhadrian.oModControl.health.HealthCheckRunner;
import de.drhadrian.oModControl.health.LanguagesCheck;
import de.drhadrian.oModControl.health.LoggingCheck;
import de.drhadrian.oModControl.health.ModCheck;
import de.drhadrian.oModControl.health.ModpackCheck;
import de.drhadrian.oModControl.pack.PackCommands;
import de.drhadrian.oModControl.pack.PackImport;
import de.drhadrian.oModControl.pack.PackUpdates;
import de.drhadrian.oModControl.pack.UpdateCommands;
import de.drhadrian.oModControl.pack.PackService;
import de.drhadrian.oModControl.health.StorageCheck;
import de.drhadrian.oModControl.health.VersionCheck;
import de.drhadrian.oModControl.listener.PlayerListener;
import de.drhadrian.oModControl.log.ActionLog;
import de.drhadrian.oModControl.log.LogFiles;
import de.drhadrian.oModControl.modrinth.Http;
import de.drhadrian.oModControl.modrinth.HttpsModrinth;
import de.drhadrian.oModControl.modrinth.ModrinthClient;
import de.drhadrian.oModControl.protocol.Protocol;
import de.drhadrian.oModControl.storage.FileRecord;
import de.drhadrian.oModControl.storage.ProjectRecord;
import de.drhadrian.oModControl.storage.RecordType;
import de.drhadrian.oModControl.storage.StorageException;
import de.drhadrian.oModControl.storage.StorageManager;
import de.drhadrian.oModControl.storage.StorageSettings;
import de.drhadrian.oModControl.storage.StorageType;
import de.drhadrian.oModControl.text.Format;
import de.drhadrian.oModControl.text.Lang;
import de.drhadrian.oModControl.text.Msg;
import de.drhadrian.oModControl.text.Texts;
import de.drhadrian.oModControl.ui.Dialogs;
import de.drhadrian.oModControl.ui.Sounds;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.plugin.java.JavaPlugin;
import org.jspecify.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

// Not final: MockBukkit subclasses the plugin class in tests.
public class Main extends JavaPlugin {

    /** Namespace for lang keys, permissions and the translation store. */
    public static final String NAMESPACE = "omodcontrol";
    private static final String UNREADABLE_CONFIG = "config.yml can't be read, so the storage settings are unknown";

    private StorageManager storage;
    private StorageCommands migrations;
    private ModsCommand command;
    private Texts texts;
    private Lang translations;
    private Dialogs dialogs;
    private ConfigFile configFile;
    private PluginConfig config;
    private List<ConfigProblem> configProblems = List.of();
    private boolean configReadable = true;
    private Diagnostics diagnostics;
    private @Nullable Http modrinth;
    private CheckService checks;
    private LoginGate gate;
    private ActionLog actions;
    private ModrinthClient modrinthClient;
    private RuleService ruleService;
    private PackService packs;
    private final List<Threads.Repeating> tasks = new ArrayList<>();
    /** Where code runs (Paper and Folia); see {@link Threads}. */
    private final Threads threads = new Threads(this);

    /** config.yml after updating and validating it. */
    private record Loaded(PluginConfig config, StorageSettings storage, boolean readable) {
    }

    /** Runs a task off every game thread (file writing, health checks). */
    private final Executor async = this.threads.async();

    /**
     * Runs a task on the thread that owns oModControl's state (Paper: main thread, Folia: global
     * region thread) on its next tick; dropped once the plugin is disabled.
     */
    private final Executor mainThread = this.threads.global();

    @Override
    public void onEnable() {
        Threads.install(this.threads);
        this.configFile = new ConfigFile(new File(this.getDataFolder(), "config.yml"), this.bundledConfig(), this.getSLF4JLogger());
        final Loaded loaded = this.loadConfig();
        this.config = loaded.config();
        this.texts = new Texts(this.format());
        this.translations = new Lang(this, NAMESPACE);
        this.translations.load(this.config.prefixName());

        this.getDataFolder().mkdirs();
        // If the storage can't be opened the plugin keeps running locked: nothing is checked or changed.
        this.storage = new StorageManager(this.getSLF4JLogger());
        if (loaded.readable()) {
            this.storage.open(loaded.storage());
        } else {
            // The storage settings in the file are unknown: opening the default backend would split the data.
            this.storage.lock(UNREADABLE_CONFIG);
        }

        this.actions = new ActionLog(new LogFiles(new File(this.getDataFolder(), "logs"), ZoneId.systemDefault(), this.getSLF4JLogger()),
            this.storage, this.config.logging(), ZoneId.systemDefault(), System::currentTimeMillis, this.getSLF4JLogger());
        final ActionLog log = this.actions;
        // Once at startup (async), then once a day.
        this.tasks.add(this.threads.asyncTimer(() -> {
            try {
                log.prune();
                if (this.checks != null) {
                    this.checks.pruneSightings();
                }
            } catch (final RuntimeException e) {
                this.getSLF4JLogger().error("Error while deleting old logs and sightings", e);
            }
        }, 30_000L, 24 * 60 * 60_000L));
        this.startChecks(this.config.check());

        this.dialogs = new Dialogs(this.getSLF4JLogger(), this.threads);
        this.getServer().getPluginManager().registerEvents(new PlayerListener(this.dialogs.open()), this);
        this.migrations = new StorageCommands(this, this.storage, this.dialogs, this.texts.format(), this.mainThread);
        final HistoryCommands history = new HistoryCommands(this.storage, this.texts, this.mainThread, this.getSLF4JLogger());
        this.ruleService = new RuleService(this.checks, this.storage, this.actions, this.async, System::currentTimeMillis, this.getSLF4JLogger());
        this.packs = new PackService(this.storage, this.checks, this.modrinthClient, this.actions, this.config.pack(), this.mainThread,
            System::currentTimeMillis, this.getSLF4JLogger());
        this.packs.load();
        final PackService pack = this.packs;
        this.checks.packSource(pack::files);
        this.checks.refreshInstalls();
        // The pack follows every rule change, and catches up once after startup.
        this.ruleService.afterChange(pack::sync);
        this.mainThread.execute(pack::sync);
        final PackImport importer = new PackImport(this.packs, this.ruleService, this.modrinthClient, this.actions, this.async, this.mainThread);
        final PackCommands packCommands = new PackCommands(this.packs, this.checks, importer, new File(this.getDataFolder(), "packs"),
            new File(this.getDataFolder(), "import"), this.texts, this.async, this.getSLF4JLogger());
        final PackUpdates packUpdates = new PackUpdates(this.packs, this.ruleService, this.checks, this.modrinthClient, this.actions,
            packCommands::bytes, this::setGameVersion, this.mainThread, System::currentTimeMillis, this.getSLF4JLogger());
        final UpdateCommands updateCommands = new UpdateCommands(this.packs, packUpdates, this.checks, this.dialogs, this.texts, this.mainThread,
            this.getSLF4JLogger());
        final RuleCommands rules = new RuleCommands(this.ruleService, this.checks, this.modrinthClient, this.dialogs, this.texts, this.mainThread,
            System::currentTimeMillis, this.getSLF4JLogger());
        final ExemptService exempts = new ExemptService(this.checks, this.storage, this.actions, System::currentTimeMillis, this.getSLF4JLogger());
        final PlayerCommands players = new PlayerCommands(this.checks, exempts, this.storage, this.texts, this.mainThread, System::currentTimeMillis,
            this.getSLF4JLogger());
        final QueueCommands queue = new QueueCommands(this.checks, this.ruleService, this.storage, this.dialogs, this.texts, this.mainThread,
            this.getSLF4JLogger());
        this.getServer().getPluginManager().registerEvents(new StaffNotice(queue::compute, this.getSLF4JLogger()), this);
        this.command = new ModsCommand(this, this.migrations, history, rules, players, queue, packCommands, updateCommands, this.threads);
        final ModsCommand tree = this.command;
        this.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event ->
            event.registrar().register(tree.build(), "Client mod control: required, allowed and blocked mods."));

        this.diagnostics = new Diagnostics(this, NAMESPACE, "/" + ModsCommand.ROOT + " status", this.healthChecks());
        this.getSLF4JLogger().info(this.getPluginMeta().getName() + " " + this.getPluginMeta().getVersion() + " enabled.");
        this.diagnostics.startup();
    }

    /** How often the downloads for required and recommended mods are looked up again. */
    private static final long INSTALLS_REFRESH_MILLIS = 60 * 60_000L;

    /** The Modrinth connection; tests replace it with a fake. */
    protected Http createModrinthHttp(final CheckSettings settings) {
        return new HttpsModrinth(this.getPluginMeta().getVersion(), settings.contact());
    }

    /**
     * The mod check: Modrinth lookups, rules from the storage, and the login gate listening on the
     * client mod's channel during the configuration phase.
     */
    private void startChecks(final CheckSettings settings) {
        final Http http = this.createModrinthHttp(settings);
        this.modrinth = http;
        final ModrinthClient client = new ModrinthClient(http);
        this.modrinthClient = client;
        final StorageManager store = this.storage;
        final org.slf4j.Logger logger = this.getSLF4JLogger();
        final FileLookup lookup = new FileLookup(client, new FileLookup.Sink() {
            @Override
            public void files(final List<FileRecord> records) {
                if (store.writable()) {
                    store.table(RecordType.FILES).putAll(records).exceptionally(e -> {
                        logger.warn("Could not save what Modrinth said about " + records.size() + " files: " + StorageException.reason(e));
                        return null;
                    });
                }
            }

            @Override
            public void projects(final List<ProjectRecord> records) {
                if (store.writable()) {
                    store.table(RecordType.PROJECTS).putAll(records).exceptionally(e -> {
                        logger.warn("Could not save " + records.size() + " project names: " + StorageException.reason(e));
                        return null;
                    });
                }
            }
        }, System::currentTimeMillis, logger);
        this.checks = new CheckService(this.storage, lookup, new Installs(client, logger), settings, System::currentTimeMillis, logger);
        this.checks.load();
        this.gate = new LoginGate(this, this.checks, System::currentTimeMillis, logger);
        this.getServer().getPluginManager().registerEvents(this.gate, this);
        this.getServer().getMessenger().registerOutgoingPluginChannel(this, Protocol.CHANNEL);
        this.getServer().getMessenger().registerIncomingPluginChannel(this, Protocol.CHANNEL, this.gate);
        final CheckService service = this.checks;
        this.tasks.add(this.threads.asyncTimer(() -> {
            try {
                service.refreshInstalls();
            } catch (final RuntimeException e) {
                logger.error("Error while looking up the downloads for required mods", e);
            }
        }, INSTALLS_REFRESH_MILLIS, INSTALLS_REFRESH_MILLIS));
    }

    /** The mod check (for commands and tests). */
    public CheckService checks() {
        return this.checks;
    }

    /** Changes to the rules (for commands and tests). */
    public RuleService ruleService() {
        return this.ruleService;
    }

    /** The modpack (for commands and tests). */
    public PackService packs() {
        return this.packs;
    }

    /** The staff action log. */
    public ActionLog actions() {
        return this.actions;
    }

    /** The login gate (for tests). */
    public LoginGate gate() {
        return this.gate;
    }

    private Format format() {
        final String mainWorld = Bukkit.getWorlds().isEmpty() ? "world" : Bukkit.getWorlds().getFirst().getName();
        return new Format(NAMESPACE, ZoneId.systemDefault(), mainWorld);
    }

    /** The checks behind the startup summary and {@code /mods status}, in display order. */
    private HealthCheckRunner healthChecks() {
        final HealthCheckRunner runner = new HealthCheckRunner(NAMESPACE, this.getSLF4JLogger(), this.async);
        runner.register(new VersionCheck(NAMESPACE, this.getPluginMeta().getVersion(), Bukkit::getName, Bukkit::getMinecraftVersion));
        runner.register(new StorageCheck(NAMESPACE, this.storage));
        runner.register(new LanguagesCheck(NAMESPACE, this.translations));
        runner.register(new ConfigCheck(NAMESPACE, () -> this.configProblems));
        runner.register(new ModCheck(NAMESPACE, this.checks, System::currentTimeMillis));
        runner.register(new ModpackCheck(NAMESPACE, this.packs));
        runner.register(new LoggingCheck(NAMESPACE, () -> this.actions.settings()));
        runner.register(new DependenciesCheck(NAMESPACE, this.getClass().getClassLoader(), () -> {
            final StorageSettings settings = this.storage.settings();
            return settings == null ? StorageType.SQLITE : settings.type();
        }));
        return runner;
    }

    /**
     * Updates config.yml (adds new settings, migrates older layouts after a backup) and reads it.
     * Every problem found on the way is kept for the config health check.
     */
    private Loaded loadConfig() {
        final ConfigFile.Result file = this.configFile.update();
        this.reloadConfig();
        final PluginConfig loaded = PluginConfig.load(this.getConfig(), this.getSLF4JLogger());
        final StorageSettings storageSettings = StorageSettings.load(this.getConfig(), this.getDataFolder(), this.getSLF4JLogger());
        final List<ConfigProblem> problems = new ArrayList<>(file.problems());
        problems.addAll(loaded.problems());
        problems.addAll(storageSettings.problems());
        this.configReadable = file.readable();
        this.configProblems = List.copyOf(problems);
        return new Loaded(loaded, storageSettings, file.readable());
    }

    private String bundledConfig() {
        try (InputStream in = this.getResource("config.yml")) {
            if (in == null) {
                throw new IllegalStateException("config.yml is missing from the plugin jar");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new IllegalStateException("config.yml in the plugin jar can't be read", e);
        }
    }

    /** The health checks behind the startup summary, the reload reply and {@code /mods status}. */
    public Diagnostics diagnostics() {
        return this.diagnostics;
    }

    /** config.yml on disk, for changes made by commands (they keep the admin's comments). */
    public ConfigFile configFile() {
        return this.configFile;
    }

    /** The storage (for tests and the migration command). */
    public StorageManager storage() {
        return this.storage;
    }

    @Override
    public void onDisable() {
        // Each step on its own: one that fails is logged and the rest still runs, above all closing the storage.
        for (final Threads.Repeating task : this.tasks) {
            this.disableStep("stop a task", task::cancel);
        }
        this.tasks.clear();
        this.disableStep("unregister the plugin channels", () -> {
            this.getServer().getMessenger().unregisterIncomingPluginChannel(this);
            this.getServer().getMessenger().unregisterOutgoingPluginChannel(this);
        });
        if (this.modrinth != null) {
            this.disableStep("close the Modrinth client", this.modrinth::close);
            this.modrinth = null;
        }
        if (this.actions != null) {
            this.disableStep("close the log file", () -> this.actions.files().close()); // writes every queued line first
        }
        if (this.dialogs != null) {
            this.disableStep("close the open dialogs", () -> this.dialogs.open().closeAll());
        }
        if (this.translations != null) {
            this.disableStep("unload the lang files", this.translations::unload);
        }
        if (this.migrations != null) {
            this.disableStep("stop a running migration", this.migrations::cancelRunning); // the target is rolled back
        }
        if (this.storage != null) {
            this.disableStep("unfreeze the storage", this.storage::unfreeze); // a cancelled migration leaves writes frozen
            this.disableStep("close the storage", this.storage::close); // finishes every queued write first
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


    /**
     * {@code /mods reload}: checks the permission itself, since commands can also come from other
     * sources. Replies once the startup checks ran again ({@code reloaded} or
     * {@code reloaded-with-problems}).
     */
    public boolean reload(final CommandSender actor) {
        if (!Permissions.has(actor, Permissions.RELOAD)) {
            Texts.send(actor, Msg.of("omodcontrol.common.no-permission"), Sounds.ERROR);
            return false;
        }
        if (this.storage.state() == StorageManager.State.MIGRATING) {
            Texts.send(actor, Msg.of("omodcontrol.storage.busy"), Sounds.WARN);
            return false;
        }
        final CompletableFuture<Void> settled = this.reload();
        this.getSLF4JLogger().info(actor.getName() + " reloaded the configuration.");
        // The answer waits until a reopened storage is connected (or failed), so it reports the new one.
        settled.whenComplete((v, error) -> {
            if (error != null) {
                this.getSLF4JLogger().error("Error while loading the data from the reopened storage", error);
            }
            this.diagnostics.afterReload(actor);
        });
        return true;
    }

    /**
     * Writes check.game-version (off the game threads), then reloads the configuration on the
     * global thread. Completes there; fails when the file can't be written.
     */
    private CompletableFuture<Void> setGameVersion(final String game) {
        return CompletableFuture.runAsync(() -> {
            try {
                this.configFile.set("check.game-version", game);
            } catch (final IOException | InvalidConfigurationException e) {
                throw new CompletionException(e);
            }
        }, this.async).thenComposeAsync(v -> this.reload(), this.mainThread);
    }

    /**
     * Re-reads config.yml and the lang files. If the storage settings changed (or the storage was
     * locked), the new backend is opened off the game threads, the old one is flushed and closed, and
     * the rules and the pack are read from the new one. Global thread; the future completes there once
     * the new backend took over (right away when the storage stays).
     */
    public CompletableFuture<Void> reload() {
        this.dialogs.open().closeAll();
        final Loaded loaded = this.loadConfig();
        if (!loaded.readable()) {
            // Keep running exactly as before; the broken file is reported by the config check.
            this.getSLF4JLogger().warn("config.yml can't be read, so the settings loaded before stay active. Only the language files were reloaded.");
            this.translations.load(this.config.prefixName());
            return CompletableFuture.completedFuture(null);
        }
        this.config = loaded.config();
        this.translations.load(this.config.prefixName());
        this.texts.format(this.format());
        if (this.modrinth instanceof final HttpsModrinth https) {
            https.contact(this.config.check().contact());
        }
        this.checks.settings(this.config.check());
        this.actions.settings(this.config.logging());
        this.packs.settings(this.config.pack());
        return this.reopenStorage(loaded.storage(), false);
    }

    /**
     * Reopens the storage when its settings changed, it was locked, or {@code force} is set (after a
     * migration replaced the active backend's data). If it can't be opened the storage is locked
     * afterwards.
     */
    public CompletableFuture<Void> reloadStorage(final boolean force) {
        final StorageSettings current = this.storage.settings();
        if (!this.configReadable && current == null) {
            return CompletableFuture.completedFuture(null); // the storage settings are unknown: stay locked
        }
        final @Nullable StorageSettings settings = this.configReadable
            ? StorageSettings.load(this.getConfig(), this.getDataFolder(), this.getSLF4JLogger()) : current;
        return settings == null ? CompletableFuture.completedFuture(null) : this.reopenStorage(settings, force);
    }

    /** Global thread: reopens the storage when needed, reads the rules and the pack from the new one, and syncs the pack. */
    private CompletableFuture<Void> reopenStorage(final StorageSettings settings, final boolean force) {
        return this.storage.reopen(settings, force, this.async, this.mainThread)
            .thenCompose(reopened -> reopened ? this.loadFromStorage() : CompletableFuture.<Void>completedFuture(null))
            .thenRun(this.packs::sync);
    }

    /**
     * Global thread: the rules, known files and the pack of the (new) storage. They are read on the
     * storage thread while writes wait ("data is being migrated"), and taken over here, so no game
     * thread waits for the storage; until then the rules read before stay in use. Completes here.
     */
    private CompletableFuture<Void> loadFromStorage() {
        if (this.storage.locked()) {
            this.checks.apply(null, null); // nothing is checked without storage
            this.packs.apply(null, null);
            this.checks.refreshInstalls();
            return CompletableFuture.completedFuture(null);
        }
        final boolean froze = this.storage.freeze();
        final CompletableFuture<CheckService.Stored> rules = this.checks.read();
        final CompletableFuture<PackService.Stored> pack = this.packs.read();
        return CompletableFuture.allOf(rules, pack).handleAsync((v, ignored) -> {
            if (froze) {
                this.storage.unfreeze();
            }
            this.checks.apply(result(rules), error(rules));
            this.packs.apply(result(pack), error(pack));
            this.checks.refreshInstalls();
            return (Void) null;
        }, this.mainThread);
    }

    /** A finished read's result, or null if it failed. */
    private static <T> @Nullable T result(final CompletableFuture<T> done) {
        return done.isCompletedExceptionally() ? null : done.join();
    }

    /** Why a finished read failed, or null. */
    private static @Nullable Throwable error(final CompletableFuture<?> done) {
        return done.handle((value, error) -> error).join();
    }
}
