package de.drhadrian.oStats;

import de.drhadrian.oStats.command.AdminCommands;
import de.drhadrian.oStats.command.Permissions;
import de.drhadrian.oStats.command.ProfileCommand;
import de.drhadrian.oStats.command.StorageCommands;
import de.drhadrian.oStats.config.ConfigFile;
import de.drhadrian.oStats.config.ConfigProblem;
import de.drhadrian.oStats.config.MilestonesConfig;
import de.drhadrian.oStats.config.PluginConfig;
import de.drhadrian.oStats.health.ConfigCheck;
import de.drhadrian.oStats.health.DependenciesCheck;
import de.drhadrian.oStats.health.Diagnostics;
import de.drhadrian.oStats.health.HealthCheckRunner;
import de.drhadrian.oStats.health.IntegrationsCheck;
import de.drhadrian.oStats.health.LanguagesCheck;
import de.drhadrian.oStats.health.MilestonesCheck;
import de.drhadrian.oStats.health.PlayersCheck;
import de.drhadrian.oStats.health.StorageCheck;
import de.drhadrian.oStats.health.TrackingCheck;
import de.drhadrian.oStats.health.VersionCheck;
import de.drhadrian.oStats.health.WebsiteCheck;
import de.drhadrian.oStats.integration.PapiHook;
import de.drhadrian.oStats.integration.Placeholders;
import de.drhadrian.oStats.integration.ShopsHook;
import de.drhadrian.oStats.integration.WebExport;
import de.drhadrian.oStats.listener.ActivityListener;
import de.drhadrian.oStats.listener.DeathListener;
import de.drhadrian.oStats.listener.ExploreListener;
import de.drhadrian.oStats.listener.MenuListener;
import de.drhadrian.oStats.listener.PlayerListener;
import de.drhadrian.oStats.stats.Biomes;
import de.drhadrian.oStats.stats.Leaderboards;
import de.drhadrian.oStats.stats.MilestoneService;
import de.drhadrian.oStats.stats.Privacy;
import de.drhadrian.oStats.stats.ShopStats;
import de.drhadrian.oStats.stats.StaffActions;
import de.drhadrian.oStats.stats.TrackingService;
import de.drhadrian.oStats.stats.VanillaCollector;
import de.drhadrian.oStats.stats.VanillaImport;
import de.drhadrian.oStats.storage.StorageManager;
import de.drhadrian.oStats.storage.StorageSettings;
import de.drhadrian.oStats.storage.StorageType;
import de.drhadrian.oStats.text.Format;
import de.drhadrian.oStats.text.Lang;
import de.drhadrian.oStats.text.Msg;
import de.drhadrian.oStats.text.Texts;
import de.drhadrian.oStats.ui.Dialogs;
import de.drhadrian.oStats.ui.MilestoneAnnouncer;
import de.drhadrian.oStats.ui.ProfileMenus;
import de.drhadrian.oStats.ui.Sounds;
import de.drhadrian.oStats.web.HttpTransport;
import de.drhadrian.oStats.web.SettingsInbox;
import de.drhadrian.oStats.web.Signer;
import de.drhadrian.oStats.web.WebPublisher;
import de.drhadrian.oStats.web.Website;
import de.drhadrian.oStats.web.WebsiteConfig;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.jspecify.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

// Not final: MockBukkit subclasses the plugin class in tests.
public class Main extends JavaPlugin {

    /** Namespace for lang keys, permissions and the translation store. */
    public static final String NAMESPACE = "ostats";
    private static final String UNREADABLE_CONFIG = "config.yml can't be read, so the storage settings are unknown";
    /** How often old daily values are removed (6 hours, in ticks). */
    private static final long PRUNE_TICKS = 6 * 60 * 60 * 20L;

    private StorageManager storage;
    private StorageCommands migrations;
    private Format format;
    private ProfileCommand command;
    private Texts texts;
    private Lang translations;
    private TrackingService tracking;
    private VanillaCollector collector;
    private ProfileMenus menus;
    private Leaderboards boards;
    private MilestoneService milestones;
    private StaffActions staff;
    private Placeholders placeholders;
    private WebExport web;
    /** The connection to the oStats website (publishing, settings changes, login links). */
    private Website website;
    /** oShops is installed with a compatible API: the shop stats count. */
    private boolean shopsInstalled;
    private @Nullable ShopStats shopStats;
    /** Unregisters the PlaceholderAPI placeholders; null when they aren't registered. */
    private @Nullable Runnable placeholderHook;
    private MilestonesConfig milestonesConfig = MilestonesConfig.none(List.of());
    private Dialogs dialogs;
    private ConfigFile configFile;
    private List<ConfigProblem> configProblems = List.of();
    private boolean configReadable = true;
    private Diagnostics diagnostics;
    private final List<Threads.Repeating> tasks = new ArrayList<>();
    /** Where code runs (Paper and Folia); see {@link Threads}. */
    private final Threads threads = new Threads(this);

    /** config.yml after updating and validating it. */
    private record Loaded(PluginConfig config, StorageSettings storage, WebsiteConfig website, boolean readable) {
    }

    /** Runs a task off every game thread (file writing). */
    private final Executor async = this.threads.async();

    /**
     * Runs a task on the thread that owns oStats' state (Paper: main thread, Folia: global region
     * thread) on its next tick; dropped once the plugin is disabled (the storage finishes its own work).
     */
    private final Executor mainThread = this.threads.global();

    @Override
    public void onEnable() {
        Threads.install(this.threads);
        this.configFile = new ConfigFile(new File(this.getDataFolder(), "config.yml"), this.bundledConfig(), this.getSLF4JLogger());
        final Loaded loaded = this.loadConfig();
        // oShops is enabled before oStats (softdepend); its classes are only touched through ShopsHook.
        final ShopsHook shops = this.getServer().getPluginManager().isPluginEnabled("oShops") ? ShopsHook.connect(this.getSLF4JLogger()) : null;
        this.shopsInstalled = shops != null;
        final PluginConfig config = loaded.config().withShops(this.shopsInstalled);
        final String mainWorld = Bukkit.getWorlds().isEmpty() ? "world" : Bukkit.getWorlds().getFirst().getName();
        this.format = new Format(NAMESPACE, config.zone(), mainWorld);
        this.texts = new Texts(this.format);
        this.translations = new Lang(this, NAMESPACE);
        this.translations.load(config.prefixName());

        this.getDataFolder().mkdirs();
        // If the storage can't be opened the plugin keeps running locked: nothing is tracked or shown.
        this.storage = new StorageManager(this.getSLF4JLogger());
        if (loaded.readable()) {
            this.storage.open(loaded.storage());
        } else {
            // The storage settings in the file are unknown: opening the default backend would split the data.
            this.storage.lock(UNREADABLE_CONFIG);
        }

        // Before anyone can join: the one-time import of what the server already knows.
        new VanillaImport(this.getSLF4JLogger()).runIfNeeded(this.storage, config.importVanilla(), Bukkit.getOfflinePlayers(),
            System.currentTimeMillis());

        this.collector = new VanillaCollector(this.getSLF4JLogger());
        this.collector.loadAdvancements();
        final VanillaCollector reader = this.collector;
        final Threads threads = this.threads;
        // Vanilla values are read on each player's own thread (Folia: their region's).
        this.tracking = new TrackingService(this.storage, config, this.getSLF4JLogger(), this.mainThread, System::currentTimeMillis,
            id -> {
                final Player player = Bukkit.getPlayer(id);
                return player == null ? null : reader.collect(player, this.tracking.config()::enabled);
            }, new TrackingService.PlayerThreads() {
                @Override
                public boolean owns(final UUID player) {
                    final Player online = Bukkit.getPlayer(player);
                    return online == null || Bukkit.isOwnedByCurrentRegion(online);
                }

                @Override
                public void run(final UUID player, final Runnable task, final Runnable gone) {
                    final Player online = Bukkit.getPlayer(player);
                    if (online == null) {
                        gone.run();
                    } else {
                        threads.laterOnPlayer(online, task, gone, 0);
                    }
                }
            });
        this.tracking.loadKnown();
        this.dialogs = new Dialogs(this.getSLF4JLogger(), this.threads);
        final Biomes biomes = new Biomes();
        this.boards = new Leaderboards(this.tracking, new Leaderboards.Server() {
            @Override
            public Set<UUID> banned() {
                final Set<UUID> out = new HashSet<>();
                try {
                    Bukkit.getBannedPlayers().forEach(player -> out.add(player.getUniqueId()));
                } catch (final RuntimeException e) {
                    Main.this.getSLF4JLogger().warn("Could not read the ban list, banned players stay on the leaderboards: " + e.getMessage());
                }
                return out;
            }

            @Override
            public Set<UUID> excludedOnline() {
                final Set<UUID> out = new HashSet<>();
                for (final Player player : Bukkit.getOnlinePlayers()) {
                    if (player.hasPermission(Permissions.EXCLUDED)) {
                        out.add(player.getUniqueId());
                    }
                }
                return out;
            }
        }, this.mainThread, System::currentTimeMillis);
        final Leaderboards leaderboards = this.boards;
        // Privacy and exclusions change who is ranked: the boards are computed again on their next open.
        this.tracking.onSettingChanged(name -> {
            if (name.equals(Privacy.HIDE_TOPS.setting()) || name.equals(Privacy.HIDE_SHOPS.setting()) || name.startsWith("exclude.")) {
                leaderboards.invalidate();
            }
        });
        // Before anyone is tracked: the milestones listen to every player's progress from their load on.
        this.milestones = new MilestoneService(this.tracking, this.milestonesConfig, new MilestoneAnnouncer(this.tracking, this.texts),
            this.mainThread, System::currentTimeMillis, this.getSLF4JLogger());
        this.menus = new ProfileMenus(this.tracking, this.boards, this.milestones, this.texts, this.collector, biomes, this.mainThread,
            this.threads, this.getSLF4JLogger());

        final PluginManager pm = this.getServer().getPluginManager();
        if (shops != null) {
            // Reads what it needs (and imports the sales log once) before the first sale can arrive.
            this.shopStats = new ShopStats(this.tracking, shops, this.mainThread, System::currentTimeMillis, this.getSLF4JLogger());
            shops.stats(this.shopStats, this.threads);
            this.shopStats.start();
            pm.registerEvents(shops, this);
            this.getSLF4JLogger().info("Counting shop stats from oShops.");
        }
        pm.registerEvents(new ActivityListener(this.tracking.activity()), this);
        // Registered before the explore listener: tracking must start before the first visit is counted.
        pm.registerEvents(new PlayerListener(this.tracking, this.dialogs.open(), this.menus, this.threads, this.collector), this);
        pm.registerEvents(new ExploreListener(this.tracking, biomes, this.threads), this);
        pm.registerEvents(new DeathListener(this.tracking, this.threads), this);
        pm.registerEvents(new MenuListener(this.menus, this.mainThread, this.getSLF4JLogger()), this);
        // Players already online (the plugin was loaded while the server runs; never on Folia).
        for (final Player player : Bukkit.getOnlinePlayers()) {
            this.tracking.join(player.getUniqueId(), player.getName(), player.getFirstPlayed());
            this.tracking.excludedByPermission(player.getUniqueId(), player.hasPermission(Permissions.EXCLUDED));
        }

        this.migrations = new StorageCommands(this, this.storage, this.dialogs, this.format, this.mainThread);
        final Leaderboards leaderboardsCache = this.boards;
        this.staff = new StaffActions(this.tracking, this.milestones, leaderboardsCache::invalidate, this.mainThread,
            this.async, this.getDataFolder(), System::currentTimeMillis, this.getSLF4JLogger());
        this.web = new WebExport(this.tracking, this.boards, this.milestones, this.async, this.getDataFolder(), System::currentTimeMillis,
            this.getPluginMeta().getVersion(), this.getSLF4JLogger());
        final WebPublisher publisher = new WebPublisher(this.tracking, this.boards, this.milestones, this.mainThread, this.async,
            System::currentTimeMillis, this.getSLF4JLogger(), this.getPluginMeta().getVersion());
        this.storage.watch(publisher);
        final SettingsInbox inbox = new SettingsInbox(this.tracking, this.mainThread, System::currentTimeMillis, this.getSLF4JLogger(),
            publisher::soon);
        final String version = this.getPluginMeta().getVersion();
        this.website = new Website(this.tracking, publisher, inbox, System::currentTimeMillis, this.getSLF4JLogger(),
            website -> new HttpTransport(website.url(), new Signer(website.secret()), System::currentTimeMillis, version));
        this.website.configure(loaded.website());
        final AdminCommands admin = new AdminCommands(this.staff, this.web, this.tracking, this.texts, this.dialogs, this.mainThread,
            this.async, this.getSLF4JLogger());
        this.command = new ProfileCommand(this, this.tracking, this.boards, this.texts, this.migrations, admin, this.menus, this.mainThread,
            this.threads, this.website);
        final ProfileCommand tree = this.command;
        this.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event ->
            event.registrar().register(tree.build(), "Stats: your playtime and profile, staff tools and admin commands."));

        this.placeholders = new Placeholders(this.tracking, this.boards, this.milestones, this.texts, this.mainThread, System::currentTimeMillis);
        this.hookPlaceholders(pm);

        this.startTasks(config);

        this.diagnostics = new Diagnostics(this, NAMESPACE, "/" + ProfileCommand.ROOT + " status", this.healthChecks());
        this.getSLF4JLogger().info(this.getPluginMeta().getName() + " " + this.getPluginMeta().getVersion() + " enabled.");
        this.diagnostics.startup();
    }

    /** Registers the %ostats_...% placeholders when PlaceholderAPI is installed (it is enabled before oStats: softdepend). */
    private void hookPlaceholders(final PluginManager pm) {
        if (!pm.isPluginEnabled("PlaceholderAPI")) {
            return;
        }
        try {
            this.placeholderHook = PapiHook.register(this.placeholders, this.getPluginMeta().getVersion(),
                String.join(", ", this.getPluginMeta().getAuthors()));
            if (this.placeholderHook == null) {
                this.getSLF4JLogger().warn("PlaceholderAPI refused the %ostats_...% placeholders; they are not available.");
            } else {
                this.getSLF4JLogger().info("Registered the %ostats_...% placeholders with PlaceholderAPI.");
            }
        } catch (final RuntimeException | LinkageError e) {
            this.getSLF4JLogger().warn("Could not register the placeholders with PlaceholderAPI (an incompatible version?): " + e);
        }
    }

    /** The tick (every second), the regular save and the history cleanup. Errors are logged, never thrown into the scheduler. */
    private void startTasks(final PluginConfig config) {
        this.cancelTasks();
        final long save = config.saveSeconds() * 20L;
        // All on the global thread (Paper: main thread), which owns oStats' state.
        this.tasks.add(this.threads.timer(() -> this.guarded("counting playtime", this.tracking::tick), 20L, 20L));
        this.tasks.add(this.threads.timer(() -> this.guarded("saving playtime", this.tracking::flushAll), save, save));
        this.tasks.add(this.threads.timer(() -> this.guarded("removing old history", this.tracking::pruneHistory), 20L * 30, PRUNE_TICKS));
        final long community = this.milestonesConfig.communityMinutes() * 1_200L;
        this.tasks.add(this.threads.timer(() -> this.guarded("checking the community goals", this.milestones::checkCommunity), 20L * 30,
            community));
        final ShopStats shops = this.shopStats;
        if (shops != null) {
            this.tasks.add(this.threads.timer(() -> this.guarded("reading the shops owned", shops::pollOwned), save, save));
        }
        // Does nothing while the website is off; decides itself when a publish or settings check is due.
        this.tasks.add(this.threads.timer(() -> this.guarded("updating the website", this.website::tick), 20L, 20L));
        if (config.webExportMinutes() > 0) {
            final long every = config.webExportMinutes() * 1_200L;
            this.tasks.add(this.threads.timer(() -> this.guarded("writing the JSON files", () -> {
                if (!this.storage.locked()) {
                    this.web.export(); // failures are logged by the export; one still running is skipped
                }
            }), every, every));
        }
    }

    private void cancelTasks() {
        for (final Threads.Repeating task : this.tasks) {
            task.cancel();
        }
        this.tasks.clear();
    }

    private void guarded(final String what, final Runnable task) {
        try {
            task.run();
        } catch (final RuntimeException e) {
            this.getSLF4JLogger().error("Error while " + what, e);
        }
    }

    /** The checks behind the startup summary and {@code /profile status}, in display order. */
    private HealthCheckRunner healthChecks() {
        final HealthCheckRunner runner = new HealthCheckRunner(NAMESPACE, this.getSLF4JLogger(), this.async);
        runner.register(new VersionCheck(NAMESPACE, this.getPluginMeta().getVersion(), Bukkit::getName, Bukkit::getMinecraftVersion));
        runner.register(new StorageCheck(NAMESPACE, this.storage));
        runner.register(new LanguagesCheck(NAMESPACE, this.translations));
        runner.register(new ConfigCheck(NAMESPACE, () -> this.configProblems));
        runner.register(new DependenciesCheck(NAMESPACE, this.getClass().getClassLoader(), () -> {
            final StorageSettings settings = this.storage.settings();
            return settings == null ? StorageType.SQLITE : settings.type();
        }));
        runner.register(new TrackingCheck(NAMESPACE, this.tracking));
        runner.register(new PlayersCheck(NAMESPACE, this.tracking.known(), this.storage::settings));
        runner.register(new MilestonesCheck(NAMESPACE, this.milestones));
        runner.register(new WebsiteCheck(NAMESPACE, () -> this.website));
        runner.register(new IntegrationsCheck(NAMESPACE, () -> this.placeholderHook != null,
            () -> this.getServer().getPluginManager().isPluginEnabled("oShops"), () -> this.shopsInstalled,
            () -> this.shopStats != null && this.shopStats.importing()));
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
        this.milestonesConfig = this.loadMilestones(this.milestonesConfig);
        problems.addAll(this.milestonesConfig.problems());
        this.configReadable = file.readable();
        final WebsiteConfig website = this.websiteSecret(WebsiteConfig.load(this.getConfig(), this.getSLF4JLogger()), file.readable());
        problems.addAll(website.problems());
        this.configProblems = List.copyOf(problems);
        return new Loaded(config, storageSettings, website, file.readable());
    }

    /**
     * The website is switched on without a secret: one is generated and saved to config.yml (the
     * admin copies it to the website). Never written into a file that can't be read.
     */
    private WebsiteConfig websiteSecret(final WebsiteConfig website, final boolean readable) {
        if (!website.enabled() || !website.secret().isEmpty() || !readable) {
            return website;
        }
        final String secret = Signer.newSecret();
        try {
            this.configFile.set("website.secret", secret);
        } catch (final IOException | InvalidConfigurationException e) {
            this.getSLF4JLogger().error("Could not save a new website.secret to config.yml; set one yourself (at least "
                + Signer.MIN_SECRET + " characters)", e);
            return website;
        }
        this.getConfig().set("website.secret", secret);
        this.getSLF4JLogger().info("Created website.secret in config.yml. Give the website the same value (OSTATS_SECRET), see the README.");
        return new WebsiteConfig(website.enabled(), website.url(), website.publicUrl(), secret, website.publishMinutes(), website.pollSeconds(),
            website.problems());
    }

    /**
     * Reads milestones.yml (created from the jar the first time; never changed after that). If it
     * can't be read, the milestones loaded before stay active (none on the first start).
     */
    private MilestonesConfig loadMilestones(final MilestonesConfig before) {
        final File file = new File(this.getDataFolder(), MilestonesConfig.FILE);
        if (!file.exists()) {
            try {
                this.saveResource(MilestonesConfig.FILE, false);
            } catch (final RuntimeException e) {
                this.getSLF4JLogger().warn("Could not create " + MilestonesConfig.FILE + ": " + e.getMessage());
            }
        }
        final YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.load(file);
        } catch (final IOException | InvalidConfigurationException e) {
            final ConfigProblem problem = ConfigProblem.unreadable(MilestonesConfig.FILE, String.valueOf(e.getMessage()).lines().findFirst().orElse(""));
            this.getSLF4JLogger().warn(MilestonesConfig.FILE + " can't be read (" + problem.value() + "). The milestones loaded before stay active "
                + "until it is fixed and the plugin is reloaded; the file was not changed.");
            return new MilestonesConfig(before.enabled(), before.types(), before.communityMinutes(), before.milestones(), before.goals(),
                List.of(problem));
        }
        return MilestonesConfig.load(yaml, this.getSLF4JLogger(), Main::knownItem);
    }

    /** Whether an item id like {@code minecraft:diamond} exists (for milestone icons). */
    private static boolean knownItem(final String id) {
        final NamespacedKey key = NamespacedKey.fromString(id);
        if (key == null) {
            return false;
        }
        try {
            return RegistryAccess.registryAccess().getRegistry(RegistryKey.ITEM).get(key) != null;
        } catch (final RuntimeException e) {
            return true; // no item registry here: the GUI falls back to the stat's icon
        }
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

    /** The health checks behind the startup summary, the reload reply and {@code /profile status}. */
    public Diagnostics diagnostics() {
        return this.diagnostics;
    }

    /** config.yml on disk, for changes made by commands (they keep the admin's comments). */
    public ConfigFile configFile() {
        return this.configFile;
    }

    /** The staff tools (for tests). */
    public StaffActions staff() {
        return this.staff;
    }

    /** The placeholder values (for tests). */
    public Placeholders placeholders() {
        return this.placeholders;
    }

    /** The JSON export (for tests). */
    public WebExport web() {
        return this.web;
    }

    /** The website connection (for tests). */
    public Website website() {
        return this.website;
    }

    /** The leaderboards (for tests and the status line). */
    public Leaderboards boards() {
        return this.boards;
    }

    /** Playtime tracking (used by the storage migration to write the counted time before it freezes writes). */
    public TrackingService tracking() {
        return this.tracking;
    }

    @Override
    public void onDisable() {
        // Each step on its own: one that fails is logged and the rest still runs, above all saving and closing the storage.
        this.disableStep("stop the tasks", this::cancelTasks);
        if (this.placeholderHook != null) {
            try {
                this.placeholderHook.run();
            } catch (final RuntimeException | LinkageError e) {
                this.getSLF4JLogger().warn("Could not unregister the placeholders: " + e);
            }
            this.placeholderHook = null;
        }
        if (this.dialogs != null) {
            this.disableStep("close the open dialogs", () -> this.dialogs.open().closeAll());
        }
        if (this.menus != null) {
            this.disableStep("close the open menus", this.menus::closeEverything);
        }
        if (this.translations != null) {
            this.disableStep("unload the lang files", this.translations::unload);
        }
        if (this.migrations != null) {
            this.disableStep("stop a running migration", this.migrations::cancelRunning); // the target is rolled back
        }
        if (this.storage != null) {
            // a cancelled migration leaves writes frozen; the last playtime must still be saved
            this.disableStep("unfreeze the storage", this.storage::unfreeze);
        }
        if (this.website != null) {
            this.disableStep("stop the website publisher", this.website::stop); // nothing more is sent; the next start sends everything
        }
        if (this.tracking != null) {
            this.disableStep("end the sessions", this.tracking::shutdown); // ends every session and queues the last writes
        }
        if (this.storage != null) {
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
     * {@code /profile reload}: checks the permission itself, since commands can also come from other
     * sources. Replies once the startup checks ran again ({@code reloaded} or
     * {@code reloaded-with-problems}).
     */
    public boolean reload(final CommandSender actor) {
        if (!Permissions.has(actor, Permissions.RELOAD)) {
            Texts.send(actor, Msg.of("ostats.common.no-permission"), Sounds.ERROR);
            return false;
        }
        if (this.storage.state() == StorageManager.State.MIGRATING) {
            Texts.send(actor, Msg.of("ostats.storage.busy"), Sounds.WARN);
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
     * Re-reads config.yml and the lang files. If the storage settings changed (or the storage was
     * locked), the new backend is opened off the game threads, the old one is flushed and closed, and
     * the online players are loaded from the new one; time counted but not saved yet goes to the new
     * one. The future completes on the global thread once that is done (right away when the storage
     * stays).
     */
    public CompletableFuture<Void> reload() {
        this.dialogs.open().closeAll();
        this.menus.closeEverything();
        final Loaded loaded = this.loadConfig();
        if (!loaded.readable()) {
            // Keep running exactly as before; the broken file is reported by the config check.
            this.getSLF4JLogger().warn("config.yml can't be read, so the settings loaded before stay active. Only the language files were reloaded.");
            this.translations.load(this.tracking.config().prefixName());
            return CompletableFuture.completedFuture(null);
        }
        final PluginConfig config = loaded.config().withShops(this.shopsInstalled);
        this.translations.load(config.prefixName());
        final String mainWorld = Bukkit.getWorlds().isEmpty() ? "world" : Bukkit.getWorlds().getFirst().getName();
        this.texts.format(new Format(NAMESPACE, config.zone(), mainWorld));
        this.collector.loadAdvancements();
        this.tracking.reload(config);
        this.boards.invalidate(); // switches, privacy defaults and minimums may have changed
        this.placeholders.clear();
        this.milestones.reload(this.milestonesConfig);
        final CompletableFuture<Void> settled = this.reopenStorage(loaded.storage(), false);
        this.website.configure(loaded.website());
        this.startTasks(config);
        return settled;
    }

    /**
     * Reopens the storage when its settings changed, it was locked, or {@code force} is set (after a
     * migration replaced the active backend's data). If it can't be opened the storage is locked
     * afterwards. Global thread; nothing waits for the storage (see {@link #reload()}).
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

    /** Global thread: reopens the storage when needed, then (back on the global thread) everything reads from the new one. */
    private CompletableFuture<Void> reopenStorage(final StorageSettings settings, final boolean force) {
        return this.storage.reopen(settings, force, this.async, this.mainThread).thenAccept(reopened -> {
            if (reopened) {
                this.tracking.storageChanged();
                this.boards.invalidate();
                this.placeholders.clear();
                this.milestones.storageChanged();
                if (this.shopStats != null) {
                    this.shopStats.start();
                }
            }
        });
    }
}
