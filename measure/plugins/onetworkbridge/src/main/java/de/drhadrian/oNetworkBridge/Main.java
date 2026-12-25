package de.drhadrian.oNetworkBridge;

import de.drhadrian.oNetworkBridge.command.BridgeCommand;
import de.drhadrian.oNetworkBridge.command.Permissions;
import de.drhadrian.oNetworkBridge.config.BridgeConfig;
import de.drhadrian.oNetworkBridge.config.ConfigFile;
import de.drhadrian.oNetworkBridge.countdown.CountdownListener;
import de.drhadrian.oNetworkBridge.countdown.CountdownService;
import de.drhadrian.oNetworkBridge.countdown.CountdownView;
import de.drhadrian.oNetworkBridge.countdown.PlayerCountdownView;
import de.drhadrian.oNetworkBridge.countdown.ProxyNotifier;
import de.drhadrian.oNetworkBridge.health.ConfigCheck;
import de.drhadrian.oNetworkBridge.health.CountdownCheck;
import de.drhadrian.oNetworkBridge.health.DependenciesCheck;
import de.drhadrian.oNetworkBridge.health.Diagnostics;
import de.drhadrian.oNetworkBridge.health.HealthCheckRunner;
import de.drhadrian.oNetworkBridge.health.LanguagesCheck;
import de.drhadrian.oNetworkBridge.health.ProxyCheck;
import de.drhadrian.oNetworkBridge.health.VersionCheck;
import de.drhadrian.oNetworkBridge.proxy.Codec;
import de.drhadrian.oNetworkBridge.proxy.ProxyLink;
import de.drhadrian.oNetworkBridge.proxy.ProxyListener;
import de.drhadrian.oNetworkBridge.proxy.RequestAuth;
import de.drhadrian.oNetworkBridge.text.Format;
import de.drhadrian.oNetworkBridge.text.Lang;
import de.drhadrian.oNetworkBridge.text.Msg;
import de.drhadrian.oNetworkBridge.text.Texts;
import de.drhadrian.oNetworkBridge.ui.Sounds;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.ZoneId;
import java.util.List;

/**
 * oNetworkBridge: runs the restart countdown players see on this Paper/Folia server and tells
 * oNetwork on the Velocity proxy what the server is about to do.
 *
 * <p>Not final: MockBukkit loads a generated subclass of the plugin class.
 */
public class Main extends JavaPlugin implements BridgeCommand.Host {

    public static final String NAMESPACE = "onetworkbridge";

    private final Threads threads = new Threads(this);
    private ConfigFile configFile;
    /** Replaced as a whole on reload (global thread); read from any thread. */
    private volatile BridgeConfig config = BridgeConfig.defaults(List.of());
    private volatile Format format = new Format(NAMESPACE, ZoneId.systemDefault(), "world");
    private Lang lang;
    private CountdownService countdowns;
    private CountdownView view = CountdownView.NONE;
    private Diagnostics diagnostics;
    private BridgeCommand command;
    private ProxyLink link;
    /** Replaced with the config (global thread); read on players' threads by the link. */
    private volatile RequestAuth auth = RequestAuth.of(null, "", "");

    @Override
    public void onEnable() {
        Threads.install(this.threads);
        this.configFile = new ConfigFile(new File(this.getDataFolder(), "config.yml"), this.bundledConfig(), this.getSLF4JLogger());
        this.config = this.loadConfig();
        this.auth = this.requestAuth(this.config);
        final String mainWorld = Bukkit.getWorlds().isEmpty() ? "world" : Bukkit.getWorlds().getFirst().getName();
        this.format = new Format(NAMESPACE, ZoneId.systemDefault(), mainWorld);
        this.lang = new Lang(this, NAMESPACE);
        this.lang.load(this.config.prefixName());

        this.link = new ProxyLink(this.getSLF4JLogger(), this.getPluginMeta().getVersion(), () -> this.config, () -> this.auth,
            Bukkit::getOnlinePlayers, this.outbox(), this.threads.global(), System::currentTimeMillis);
        this.view = new PlayerCountdownView(this.threads, () -> this.config, () -> this.format, Bukkit::getOnlinePlayers, Bukkit::getPlayer);
        this.countdowns = new CountdownService(this.getSLF4JLogger(), System::nanoTime, System::currentTimeMillis, this.threads::timer,
            Bukkit::shutdown, () -> this.config, this.view, this.proxyNotifier(this.link), CountdownService::newId);
        this.link.countdowns(this.countdowns);
        this.getServer().getPluginManager().registerEvents(
            new CountdownListener(this, this.threads, this.countdowns, this::serverIsStopping), this);
        final ProxyListener proxyListener = new ProxyListener(this.link);
        this.getServer().getPluginManager().registerEvents(proxyListener, this);
        this.getServer().getMessenger().registerOutgoingPluginChannel(this, Codec.CHANNEL);
        this.getServer().getMessenger().registerIncomingPluginChannel(this, Codec.CHANNEL, proxyListener);

        final BridgeCommand command = new BridgeCommand(this, this.countdowns, () -> this.format, this.threads, this.getSLF4JLogger());
        this.command = command;
        this.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event ->
            event.registrar().register(command.build(), "oNetworkBridge: restart countdown and the link to oNetwork"));

        final HealthCheckRunner runner = new HealthCheckRunner(NAMESPACE, this.getSLF4JLogger(), this.threads.async());
        this.registerChecks(runner);
        this.diagnostics = new Diagnostics(this, NAMESPACE, "/" + BridgeCommand.ROOT + " status", runner);
        this.diagnostics.startup();
        this.getSLF4JLogger().info(this.getPluginMeta().getName() + " " + this.getPluginMeta().getVersion() + " enabled.");
    }

    /** What the countdown tells the proxy: the link to oNetwork; tests record it instead. */
    /** How the link puts a message on a player's connection; tests record instead. */
    protected ProxyLink.Outbox outbox() {
        return (carrier, bytes) -> carrier.sendPluginMessage(this, Codec.CHANNEL, bytes);
    }

    protected ProxyNotifier proxyNotifier(final ProxyLink link) {
        return link;
    }

    /** The request secret: the environment variable wins over proxy.secret in config.yml. */
    private RequestAuth requestAuth(final BridgeConfig config) {
        return RequestAuth.of(System.getenv(RequestAuth.ENV), config.secret(), config.serverName());
    }

    /** Where the secret came from, for status: never the secret itself. */
    public String secretSource() {
        return RequestAuth.source(System.getenv(RequestAuth.ENV), this.config.secret());
    }

    /** Whether the server is stopping; tests override it (MockBukkit doesn't implement {@code isStopping}). */
    protected boolean serverIsStopping() {
        return this.getServer().isStopping();
    }

    /** The standard checks plus the plugin's own; tests may add to them. */
    protected void registerChecks(final HealthCheckRunner runner) {
        runner.register(new VersionCheck(NAMESPACE, this.getPluginMeta().getVersion(), Bukkit::getName, Bukkit::getMinecraftVersion));
        runner.register(new ConfigCheck(NAMESPACE, () -> this.config.problems()));
        runner.register(new LanguagesCheck(NAMESPACE, this.lang));
        runner.register(new DependenciesCheck(NAMESPACE));
        runner.register(new ProxyCheck(NAMESPACE, this.link, () -> this.auth, this::secretSource, () -> Bukkit.getOnlinePlayers().size()));
        runner.register(new CountdownCheck(NAMESPACE, this.countdowns, () -> this.config, () -> this.format, System::currentTimeMillis));
    }

    @Override
    public void onDisable() {
        // Each step on its own: one that fails is logged and the rest still runs.
        if (this.countdowns != null) {
            this.disableStep("stop the countdown", this.countdowns::shutdown);
        }
        if (this.lang != null) {
            this.disableStep("unload the lang files", this.lang::unload);
        }
        Threads.install(null);
    }

    private void disableStep(final String what, final Runnable step) {
        try {
            step.run();
        } catch (final RuntimeException | LinkageError e) {
            this.getSLF4JLogger().error("Could not " + what + " while disabling; the rest goes on.", e);
        }
    }

    // ------------------------------------------------------------------ config

    private String bundledConfig() {
        try (InputStream in = this.getResource("config.yml")) {
            if (in == null) {
                throw new IllegalStateException("config.yml is missing from the jar");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new IllegalStateException("The bundled config.yml can't be read", e);
        }
    }

    /** Creates, updates and reads config.yml; an unreadable file means the defaults (reported, never overwritten). */
    private BridgeConfig loadConfig() {
        final ConfigFile.Result result = this.configFile.update();
        if (!result.readable()) {
            return BridgeConfig.defaults(result.problems());
        }
        final YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.loadFromString(Files.readString(new File(this.getDataFolder(), "config.yml").toPath(), StandardCharsets.UTF_8));
        } catch (final IOException | InvalidConfigurationException e) {
            this.getSLF4JLogger().error("config.yml can't be read after the update; using the defaults", e);
            return BridgeConfig.defaults(result.problems());
        }
        final BridgeConfig loaded = BridgeConfig.load(yaml, this.getSLF4JLogger());
        if (result.problems().isEmpty()) {
            return loaded;
        }
        final List<de.drhadrian.oNetworkBridge.config.ConfigProblem> all = new java.util.ArrayList<>(result.problems());
        all.addAll(loaded.problems());
        return new BridgeConfig(loaded.prefixName(), loaded.serverName(), loaded.announceAt(), loaded.bossBar(), loaded.title(),
            loaded.titleFromSeconds(), loaded.sound(), loaded.endAction(), loaded.shutdownDelaySeconds(), loaded.secret(), all);
    }

    // ------------------------------------------------------------------ BridgeCommand.Host

    @Override
    public String pluginName() {
        return this.getPluginMeta().getName();
    }

    @Override
    public String version() {
        return this.getPluginMeta().getVersion();
    }

    @Override
    public List<String> authors() {
        final List<String> authors = this.getPluginMeta().getAuthors();
        return authors == null ? List.of() : authors;
    }

    /**
     * {@code /bridge reload}: config and lang files (a running countdown keeps going with the new
     * display settings), then the startup checks again, which answer the sender. Global thread.
     */
    @Override
    public void reload(final CommandSender sender) {
        if (!Permissions.has(sender, Permissions.RELOAD)) {
            Texts.send(sender, Msg.of("onetworkbridge.common.no-permission"), Sounds.ERROR);
            return;
        }
        this.config = this.loadConfig();
        final RequestAuth auth = this.requestAuth(this.config);
        if (!auth.sameSettings(this.auth)) {
            this.auth = auth;
            this.link.settingsChanged();
        }
        this.lang.load(this.config.prefixName());
        this.getSLF4JLogger().info("Reloaded by " + sender.getName() + ".");
        this.diagnostics.afterReload(sender);
    }

    @Override
    public void status(final CommandSender sender) {
        this.diagnostics.status(sender);
    }

    // ------------------------------------------------------------------ for tests

    public CountdownService countdowns() {
        return this.countdowns;
    }

    public BridgeConfig settings() {
        return this.config;
    }

    public Diagnostics diagnostics() {
        return this.diagnostics;
    }

    public Threads threads() {
        return this.threads;
    }

    public BridgeCommand command() {
        return this.command;
    }

    public ProxyLink link() {
        return this.link;
    }

    public RequestAuth requestAuth() {
        return this.auth;
    }
}
