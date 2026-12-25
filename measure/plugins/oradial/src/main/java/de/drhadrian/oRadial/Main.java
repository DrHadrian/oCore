package de.drhadrian.oRadial;

import de.drhadrian.oRadial.command.Permissions;
import de.drhadrian.oRadial.command.RadialCommand;
import de.drhadrian.oRadial.config.ConfigFile;
import de.drhadrian.oRadial.config.ConfigProblem;
import de.drhadrian.oRadial.config.PluginConfig;
import de.drhadrian.oRadial.health.ConfigCheck;
import de.drhadrian.oRadial.health.DependenciesCheck;
import de.drhadrian.oRadial.health.Diagnostics;
import de.drhadrian.oRadial.health.HealthCheckRunner;
import de.drhadrian.oRadial.health.LanguagesCheck;
import de.drhadrian.oRadial.health.MenuCheck;
import de.drhadrian.oRadial.health.VersionCheck;
import de.drhadrian.oRadial.menu.DisplayMenuViews;
import de.drhadrian.oRadial.menu.MenuListener;
import de.drhadrian.oRadial.menu.MenuService;
import de.drhadrian.oRadial.menu.MenuViews;
import de.drhadrian.oRadial.text.Lang;
import de.drhadrian.oRadial.text.Msg;
import de.drhadrian.oRadial.text.Texts;
import de.drhadrian.oRadial.ui.Sounds;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

// Not final: MockBukkit subclasses the plugin class in tests.
public class Main extends JavaPlugin {

    /** Namespace for lang keys, permissions and the translation store. */
    public static final String NAMESPACE = "oradial";

    /** Where code runs (Paper and Folia); see {@link Threads}. */
    private final Threads threads = new Threads(this);
    private ConfigFile configFile;
    private List<ConfigProblem> configProblems = List.of();
    private Lang translations;
    private MenuService menus;
    private Diagnostics diagnostics;

    @Override
    public void onEnable() {
        Threads.install(this.threads);
        this.configFile = new ConfigFile(new File(this.getDataFolder(), "config.yml"), this.bundledConfig(), this.getSLF4JLogger());
        final PluginConfig config = this.loadConfig();
        this.translations = new Lang(this, NAMESPACE);
        this.translations.load(config.prefixName());

        final Lang lang = this.translations;
        this.menus = new MenuService(this.threads, this.views(), this.getSLF4JLogger(), lang::miniMessage,
            name -> this.getServer().getPluginManager().isPluginEnabled(name), config.menu());
        this.getServer().getPluginManager().registerEvents(new MenuListener(this.menus, this.getSLF4JLogger()), this);

        final RadialCommand command = new RadialCommand(this, this.threads);
        this.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event ->
            event.registrar().register(command.build(), "Radial menus: help, info and admin commands."));

        this.diagnostics = new Diagnostics(this, NAMESPACE, "/" + RadialCommand.ROOT + " status", this.healthChecks());
        this.getSLF4JLogger().info(this.getPluginMeta().getName() + " " + this.getPluginMeta().getVersion() + " enabled.");
        this.diagnostics.startup();
    }

    /** The entities menus are shown with; tests replace them (MockBukkit can't run display entities fully). */
    protected MenuViews views() {
        return new DisplayMenuViews(this, this.threads);
    }

    @Override
    public void onDisable() {
        if (this.menus != null) {
            this.disableStep("close the open menus", this.menus::closeAll);
        }
        if (this.translations != null) {
            this.disableStep("unload the lang files", this.translations::unload);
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
     * {@code /radial reload}: checks the permission itself, since commands can also come from other
     * sources. Replies once the startup checks ran again.
     */
    public boolean reload(final CommandSender actor) {
        if (!Permissions.has(actor, Permissions.RELOAD)) {
            Texts.send(actor, Msg.of("oradial.common.no-permission"), Sounds.ERROR);
            return false;
        }
        this.reload();
        this.getSLF4JLogger().info(actor.getName() + " reloaded the configuration.");
        this.diagnostics.afterReload(actor);
        return true;
    }

    /** Re-reads config.yml and the lang files; open menus are closed. */
    public void reload() {
        final PluginConfig config = this.loadConfig();
        this.translations.load(config.prefixName());
        this.menus.settings(config.menu());
    }

    /** The player menus (for tests and the status). */
    public MenuService menus() {
        return this.menus;
    }

    /** The health checks behind the startup summary, the reload reply and {@code /radial status}. */
    public Diagnostics diagnostics() {
        return this.diagnostics;
    }

    private HealthCheckRunner healthChecks() {
        final HealthCheckRunner runner = new HealthCheckRunner(NAMESPACE, this.getSLF4JLogger(), this.threads.async());
        runner.register(new VersionCheck(NAMESPACE, this.getPluginMeta().getVersion(), Bukkit::getName, Bukkit::getMinecraftVersion));
        runner.register(new LanguagesCheck(NAMESPACE, this.translations));
        runner.register(new ConfigCheck(NAMESPACE, () -> this.configProblems));
        runner.register(new DependenciesCheck(NAMESPACE, this.menus, this.getServer().getPluginManager()));
        runner.register(new MenuCheck(NAMESPACE, this.menus));
        return runner;
    }

    /**
     * Updates config.yml (adds new settings, migrates older layouts after a backup) and reads it.
     * A file that can't be read leaves everything on the bundled defaults (reported by the config check).
     */
    private PluginConfig loadConfig() {
        final ConfigFile.Result file = this.configFile.update();
        final YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.loadFromString(file.readable()
                ? Files.readString(new File(this.getDataFolder(), "config.yml").toPath(), StandardCharsets.UTF_8)
                : this.bundledConfig());
        } catch (final IOException | InvalidConfigurationException e) {
            this.getSLF4JLogger().warn("config.yml can't be read (" + e.getMessage() + "), using the defaults.");
            try {
                yaml.loadFromString(this.bundledConfig());
            } catch (final InvalidConfigurationException broken) {
                throw new IllegalStateException("The bundled config.yml is broken", broken);
            }
        }
        final PluginConfig config = PluginConfig.load(yaml, this.getSLF4JLogger(), Main::knownItem);
        final List<ConfigProblem> problems = new ArrayList<>(file.problems());
        problems.addAll(config.problems());
        this.configProblems = List.copyOf(problems);
        return config;
    }

    /** Whether an item id like {@code minecraft:name_tag} exists. */
    private static boolean knownItem(final String id) {
        final NamespacedKey key = NamespacedKey.fromString(id);
        if (key == null) {
            return false;
        }
        try {
            return RegistryAccess.registryAccess().getRegistry(RegistryKey.ITEM).get(key) != null;
        } catch (final RuntimeException e) {
            return true; // no item registry here: the menu falls back to paper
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
}
