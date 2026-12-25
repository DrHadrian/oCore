package de.drhadrian.oGraves;

import de.drhadrian.oGraves.command.GraveCommand;
import de.drhadrian.oGraves.command.Permissions;
import de.drhadrian.oGraves.command.StorageCommands;
import de.drhadrian.oGraves.config.ConfigFile;
import de.drhadrian.oGraves.config.ConfigProblem;
import de.drhadrian.oGraves.config.PluginConfig;
import de.drhadrian.oGraves.display.DisplayManager;
import de.drhadrian.oGraves.grave.GraveService;
import de.drhadrian.oGraves.health.ConfigCheck;
import de.drhadrian.oGraves.health.DependenciesCheck;
import de.drhadrian.oGraves.health.Diagnostics;
import de.drhadrian.oGraves.health.GravesCheck;
import de.drhadrian.oGraves.health.HealthCheckRunner;
import de.drhadrian.oGraves.health.IntegrityCheck;
import de.drhadrian.oGraves.health.LanguagesCheck;
import de.drhadrian.oGraves.health.LoggingCheck;
import de.drhadrian.oGraves.health.StorageCheck;
import de.drhadrian.oGraves.health.VersionCheck;
import de.drhadrian.oGraves.listener.GraveListener;
import de.drhadrian.oGraves.listener.LockedStorageListener;
import de.drhadrian.oGraves.listener.ProtectionListener;
import de.drhadrian.oGraves.listener.WorldListener;
import de.drhadrian.oGraves.log.ActionLog;
import de.drhadrian.oGraves.log.BlockLogs;
import de.drhadrian.oGraves.storage.StorageManager;
import de.drhadrian.oGraves.storage.StorageSettings;
import de.drhadrian.oGraves.storage.StorageType;
import de.drhadrian.oGraves.text.Format;
import de.drhadrian.oGraves.text.ItemNames;
import de.drhadrian.oGraves.text.Lang;
import de.drhadrian.oGraves.text.Msg;
import de.drhadrian.oGraves.text.Texts;
import de.drhadrian.oGraves.ui.GraveDialogs;
import de.drhadrian.oGraves.ui.Sounds;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.PluginManager;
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

// Not final: MockBukkit subclasses the plugin class in tests.
public class Main extends JavaPlugin {

    /** Namespace for lang keys, permissions, PDC keys and the translation store. */
    public static final String NAMESPACE = "ograves";
    private static final String UNREADABLE_CONFIG = "config.yml can't be read, so the storage settings are unknown";

    /** Where code runs (Paper's main thread, or Folia's regions); see Threads and README "Threads". */
    private Threads threads;
    private StorageManager storage;
    private StorageCommands migrations;
    private Format format;
    private GraveCommand command;
    private Texts texts;
    private Lang translations;
    private DisplayManager displays;
    /** CoreProtect (or nothing) as found on enable and the last reload. */
    private volatile BlockLogs.@Nullable Resolved blockLog;
    private @Nullable ActionLog actionLog;
    /** Deletes old log files, loot entries and finished graves once a day (logging.keep-days). */
    private Threads.@Nullable Repeating retention;
    private GraveService service;
    private GraveDialogs dialogs;
    private ConfigFile configFile;
    private volatile List<ConfigProblem> configProblems = List.of(); // read by the status checks on any thread
    private boolean configReadable = true;
    private Diagnostics diagnostics;
    private Threads.@Nullable Repeating ticker;

    /** config.yml after updating and validating it. */
    private record Loaded(PluginConfig config, StorageSettings storage, boolean readable) {
    }

    @Override
    public void onEnable() {
        this.threads = new Threads(this);
        Threads.install(this.threads);
        this.configFile = new ConfigFile(new File(this.getDataFolder(), "config.yml"), this.bundledConfig(), this.getSLF4JLogger());
        final Loaded loaded = this.loadConfig();
        final PluginConfig config = loaded.config();
        final String mainWorld = Bukkit.getWorlds().isEmpty() ? "world" : Bukkit.getWorlds().getFirst().getName();
        this.format = new Format(NAMESPACE, ZoneId.systemDefault(), mainWorld);
        this.texts = new Texts(this.format, this.itemNames(), config.defaultLocale());
        this.translations = new Lang(this, NAMESPACE);
        this.translations.load(config.prefixName());

        this.getDataFolder().mkdirs();
        // If the storage can't be opened the plugin keeps running locked: tombstones stay protected,
        // nothing can be looted or changed, and players who die drop their items as usual.
        this.storage = new StorageManager(this.getSLF4JLogger());
        if (loaded.readable()) {
            this.storage.open(loaded.storage());
        } else {
            // The storage settings in the file are unknown: opening the default backend would split the data.
            this.storage.lock(UNREADABLE_CONFIG);
        }

        this.displays = this.createDisplays(this.texts, config);
        this.service = new GraveService(this, this.threads, this.texts, config, this.storage, this.displays);
        this.actionLog = new ActionLog(this.getDataFolder().toPath().resolve("logs"), ZoneId.systemDefault(), this.getSLF4JLogger(), id -> {
            final World world = Bukkit.getWorld(id);
            return world == null ? null : world.getName();
        });
        this.actionLog.enabled(config.logFiles());
        this.service.actionLog(this.actionLog);
        this.connectBlockLog(config);
        if (!this.storage.locked()) {
            this.service.loadAll();
        }

        this.dialogs = new GraveDialogs(this.service);
        final PluginManager pm = this.getServer().getPluginManager();
        pm.registerEvents(new GraveListener(this.service, this.dialogs), this);
        pm.registerEvents(new ProtectionListener(this.service.registry()), this);
        pm.registerEvents(new WorldListener(this.service), this);
        pm.registerEvents(new LockedStorageListener(this.service), this);

        this.migrations = new StorageCommands(this, this.storage, this.service, this.dialogs, this.format);
        this.command = new GraveCommand(this, this.service, this.dialogs, this.migrations);
        final GraveCommand tree = this.command;
        this.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event ->
            event.registrar().register(tree.build(), "Graves: your graves, sharing them, staff tools and admin commands."));

        this.service.showLoaded();
        this.ticker = this.threads.timer(this::tick, 20L, 20L);
        // First a minute after startup (the server is busy before), then once a day.
        this.retention = this.threads.timer(this::deleteOldLogs, 20L * 60, 20L * 60 * 60 * 24);

        this.diagnostics = new Diagnostics(this, NAMESPACE, "/" + GraveCommand.ROOT + " status", this.healthChecks());
        this.getSLF4JLogger().info(this.getPluginMeta().getName() + " " + this.getPluginMeta().getVersion() + " enabled.");
        this.diagnostics.startup();
    }

    /** Every second: expiry, warnings and the countdown text. Errors are logged, never thrown into the scheduler. */
    private void tick() {
        try {
            this.service.tick();
        } catch (final RuntimeException e) {
            this.getSLF4JLogger().error("Error while updating graves", e);
        }
    }

    /** The checks behind the startup summary and {@code /grave status}, in display order. */
    private HealthCheckRunner healthChecks() {
        final HealthCheckRunner runner = new HealthCheckRunner(NAMESPACE, this.getSLF4JLogger(), this.threads.async());
        runner.register(new VersionCheck(NAMESPACE, this.getPluginMeta().getVersion(), Bukkit::getName, Bukkit::getMinecraftVersion));
        runner.register(new StorageCheck(NAMESPACE, this.storage));
        runner.register(new LanguagesCheck(NAMESPACE, this.translations));
        runner.register(new ConfigCheck(NAMESPACE, () -> this.configProblems));
        runner.register(new DependenciesCheck(NAMESPACE, this.getClass().getClassLoader(), () -> {
            final StorageSettings settings = this.storage.settings();
            return settings == null ? StorageType.SQLITE : settings.type();
        }, () -> {
            final BlockLogs.Resolved log = this.blockLog;
            return log == null || log.version() == null ? List.of() : List.of(BlockLogs.PLUGIN + " " + log.version());
        }));
        runner.register(new LoggingCheck(NAMESPACE, () -> this.blockLog, () -> this.service.config()));
        runner.register(new GravesCheck(NAMESPACE, this.service));
        runner.register(new IntegrityCheck(NAMESPACE, this.service));
        return runner;
    }

    /**
     * Updates config.yml (adds new settings, migrates older layouts after a backup) and reads it.
     * Every problem found on the way is kept for the config health check.
     */
    private Loaded loadConfig() {
        final ConfigFile.Result file = this.configFile.update();
        this.reloadConfig();
        final PluginConfig config = PluginConfig.load(this.getConfig(), this.getSLF4JLogger());
        final StorageSettings storageSettings = StorageSettings.load(this.getConfig(), this.getDataFolder(), this.getSLF4JLogger());
        final List<ConfigProblem> problems = new ArrayList<>(file.problems());
        problems.addAll(config.problems());
        problems.addAll(storageSettings.problems());
        this.configProblems = List.copyOf(problems);
        this.configReadable = file.readable();
        return new Loaded(config, storageSettings, file.readable());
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

    /** The health checks behind the startup summary, the reload reply and {@code /grave status}. */
    public Diagnostics diagnostics() {
        return this.diagnostics;
    }

    /** config.yml on disk, for changes made by commands (they keep the admin's comments). */
    public ConfigFile configFile() {
        return this.configFile;
    }

    /** Picks CoreProtect (or nothing) for logging graves; on enable and reload. */
    private void connectBlockLog(final PluginConfig config) {
        final BlockLogs.Resolved resolved = this.resolveBlockLog(config.logCoreProtect());
        this.blockLog = resolved;
        this.service.blockLog(resolved.log());
    }

    /** Finds CoreProtect; tests replace it with a recording log. */
    protected BlockLogs.Resolved resolveBlockLog(final boolean enabled) {
        return BlockLogs.resolve(this.getServer(), enabled, this.getSLF4JLogger());
    }

    /**
     * {@code logging.keep-days}: deletes loot entries, finished graves and action log files older than
     * that many days (nothing with 0). Open and expired graves are never touched. The work runs on the
     * storage thread and the log writer.
     */
    void deleteOldLogs() {
        final int days = this.service.config().keepDays();
        if (days <= 0) {
            return;
        }
        final long cutoff = System.currentTimeMillis() - days * 24L * 60 * 60 * 1000;
        if (this.storage.writable()) {
            this.storage.loots().deleteOlderThan(cutoff).whenComplete((deleted, error) -> {
                if (error == null && deleted > 0) {
                    this.getSLF4JLogger().info("Deleted " + deleted + " loot log entr" + (deleted == 1 ? "y" : "ies") + " older than " + days
                        + " days (logging.keep-days).");
                }
            });
            this.storage.graves().deleteFinishedBefore(cutoff).whenComplete((deleted, error) -> {
                if (error == null && deleted > 0) {
                    this.getSLF4JLogger().info("Deleted " + deleted + " finished grave(s) older than " + days + " days (logging.keep-days).");
                }
            });
        }
        if (this.actionLog != null) {
            this.actionLog.deleteOlderThan(days).thenAccept(deleted -> {
                if (deleted > 0) {
                    this.getSLF4JLogger().info("Deleted " + deleted + " action log file(s) older than " + days + " days (logging.keep-days).");
                }
            });
        }
    }

    @Override
    public void onDisable() {
        // Each step on its own: one that fails is logged and the rest still runs, above all closing the storage.
        if (this.ticker != null) {
            this.disableStep("stop the expiry task", () -> {
                this.ticker.cancel();
                this.ticker = null;
            });
        }
        if (this.retention != null) {
            this.disableStep("stop the retention task", () -> {
                this.retention.cancel();
                this.retention = null;
            });
        }
        if (this.dialogs != null) {
            this.disableStep("close the open dialogs", () -> this.dialogs.open().closeAll());
        }
        if (this.service != null) {
            this.disableStep("close the open grave menus", () -> this.service.menus().closeEverythingNow());
        }
        if (this.translations != null) {
            this.disableStep("unload the lang files", this.translations::unload);
        }
        if (this.displays != null) {
            this.disableStep("remove the grave texts and stones", this.displays::hideAll);
        }
        if (this.migrations != null) {
            this.disableStep("stop a running migration", this.migrations::cancelRunning);
        }
        if (this.service != null) {
            // items on their way to a player go back into their grave first
            this.disableStep("return items that were on their way to a player", this.service::returnHandOvers);
        }
        if (this.storage != null) {
            this.disableStep("close the storage", this.storage::close); // finishes every queued write first
        }
        if (this.actionLog != null) {
            this.disableStep("close the log file", this.actionLog::close); // writes every queued line first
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


    /** Where code runs; for subclasses in tests. */
    protected Threads threads() {
        return this.threads;
    }

    /** The floating texts. Overridden in tests, where MockBukkit can't simulate display entities. */
    protected DisplayManager createDisplays(final Texts texts, final PluginConfig config) {
        return new DisplayManager(this, this.threads, texts, config);
    }

    /** How item names are rendered. Overridden in tests, where MockBukkit lacks {@code effectiveName()}. */
    protected ItemNames itemNames() {
        return ItemNames.EFFECTIVE;
    }

    /**
     * {@code /grave reload}: checks the permission itself, since commands can also come from other
     * sources. The reload runs on the global thread (a player's command arrives on their region's
     * thread on Folia) and replies once the startup checks ran again ({@code reloaded} or
     * {@code reloaded-with-problems}).
     */
    public boolean reload(final CommandSender actor) {
        if (!Permissions.has(actor, Permissions.RELOAD)) {
            Texts.send(actor, Msg.of("ograves.common.no-permission"), Sounds.ERROR);
            return false;
        }
        if (this.storage.state() == StorageManager.State.MIGRATING) {
            this.service.checkWritable(actor); // "data is being migrated, try again in a moment"
            return false;
        }
        this.threads.onGlobal(() -> {
            if (this.storage.state() == StorageManager.State.MIGRATING) {
                this.service.checkWritable(actor);
                return;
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
        });
        return true;
    }

    /**
     * Re-reads config.yml and the lang files. If the storage settings changed (or the storage was
     * locked), the new backend is opened off the game threads, the old one is flushed and closed,
     * and the graves are loaded from the new one. Global thread; the future completes there once the
     * new backend took over (right away when the storage stays).
     */
    public CompletableFuture<Void> reload() {
        this.dialogs.open().closeAll();
        this.service.menus().closeEverything();
        final Loaded loaded = this.loadConfig();
        if (!loaded.readable()) {
            // Keep running exactly as before; the broken file is reported by the config check.
            this.getSLF4JLogger().warn("config.yml can't be read, so the settings loaded before stay active. Only the language files were reloaded.");
            this.translations.load(this.service.config().prefixName());
            return CompletableFuture.completedFuture(null);
        }
        final PluginConfig config = loaded.config();
        this.texts.defaultLocale(config.defaultLocale());
        this.translations.load(config.prefixName());
        this.service.reload(config);
        this.connectBlockLog(config);
        if (this.actionLog != null) {
            this.actionLog.enabled(config.logFiles());
        }
        return this.reopenStorage(loaded.storage(), false).thenAccept(reopened -> {
            if (!reopened) {
                // Same storage: the loaded graves stay, only their texts are drawn again.
                this.displays.hideAll();
                this.service.showLoaded();
            }
            this.deleteOldLogs(); // a new keep-days takes effect right away, on the storage active now
        });
    }

    /**
     * Reopens the storage when its settings changed, it was locked, or {@code force} is set (after a
     * migration replaced the active backend's data), and loads the graves from it. If it can't be
     * opened the storage is locked afterwards.
     */
    public CompletableFuture<Void> reloadStorage(final boolean force) {
        final StorageSettings current = this.storage.settings();
        if (!this.configReadable && current == null) {
            return CompletableFuture.completedFuture(null); // the storage settings are unknown: stay locked
        }
        final StorageSettings settings = this.configReadable
            ? StorageSettings.load(this.getConfig(), this.getDataFolder(), this.getSLF4JLogger()) : current;
        return this.reopenStorage(settings, force).thenAccept(reopened -> {
            if (!reopened) {
                this.displays.hideAll();
                this.service.showLoaded();
            }
        });
    }

    /**
     * Global thread. Reopens the storage when needed and then loads the graves from it: they are read
     * on the storage thread while writes wait ("data is being migrated"), and swapped in on the
     * global thread, so no game thread waits for the storage and the old graves stay protected until
     * the new ones are in (as in oShops). Completes (on the global thread) once they are, with true if
     * the storage was reopened.
     */
    private CompletableFuture<Boolean> reopenStorage(final StorageSettings settings, final boolean force) {
        return this.storage.reopen(settings, force, this.threads.async(), this.threads.global()).thenCompose(reopened -> {
            if (!reopened) {
                return CompletableFuture.completedFuture(false);
            }
            if (this.storage.locked()) {
                this.service.clearLoaded(); // tombstones stay protected by their hidden tag
                return CompletableFuture.completedFuture(true);
            }
            final boolean froze = this.storage.freeze();
            return this.service.readAll().handleAsync((rows, error) -> {
                if (froze) {
                    this.storage.unfreeze();
                }
                if (error != null) {
                    this.getSLF4JLogger().error("Could not load the graves from the storage; the graves loaded before stay active", error);
                    return true;
                }
                this.service.apply(rows);
                this.service.showLoaded();
                return true;
            }, this.threads.global());
        });
    }
}
