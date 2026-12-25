package de.drhadrian.oPACServerBridge.health;

import de.drhadrian.oPACServerBridge.Main;
import de.drhadrian.oPACServerBridge.storage.StorageConfig;
import de.drhadrian.oPACServerBridge.text.Msg;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.Bukkit;

import java.util.concurrent.Callable;

/**
 * The startup and status checks of this plugin, in the order of the status lines: the shared version and language
 * checks, and this plugin's storage, config, logging and dependency checks.
 */
public final class PluginChecks {
    public static final int CONFIG_VERSION = 2;

    private PluginChecks() {
    }

    public static void register(HealthCheckRunner runner, Main plugin) {
        runner.register(new VersionCheck(Main.NS, plugin.getPluginMeta().getVersion(), Bukkit::getName,
                Bukkit::getMinecraftVersion));

        // Talks to the database: slow (status only) and blocking (runs off the game threads).
        runner.register(simple("storage", false, true, () -> {
            String name = StorageConfig.displayName(plugin.backend().type());
            try {
                plugin.backend().ping();
            } catch (java.io.IOException e) {
                return HealthCheck.Result.fail(Component.text(name), Msg.of("opacbridge.status.reason.storage-unreachable",
                        Argument.string("detail", String.valueOf(e.getMessage()))));
            }
            int failures = plugin.consecutiveSaveFailures();
            if (failures > 0) {
                return HealthCheck.Result.warn(Component.text(name), Msg.of("opacbridge.status.reason.storage-failing",
                        Argument.string("count", Integer.toString(failures))));
            }
            return HealthCheck.Result.ok(Msg.of("opacbridge.status.value.reachable").append(Component.text(" · " + name)));
        }));

        runner.register(new LanguagesCheck(Main.NS, plugin.lang()));

        runner.register(simple("config", true, false, () -> {
            int found = plugin.getConfig().getInt("config-version", 1);
            Component value = Component.text("v" + found);
            java.util.List<String> problems = plugin.configProblems();
            if (!problems.isEmpty()) {
                return HealthCheck.Result.warn(value, Msg.of("opacbridge.status.reason.config-problems",
                        Argument.string("count", Integer.toString(problems.size())),
                        Argument.string("first", problems.get(0))));
            }
            return found == CONFIG_VERSION ? HealthCheck.Result.ok(value)
                    : HealthCheck.Result.warn(value, Msg.of("opacbridge.status.reason.config-outdated",
                    Argument.string("found", Integer.toString(found)),
                    Argument.string("expected", Integer.toString(CONFIG_VERSION))));
        }));

        runner.register(simple("logging", true, false, () -> {
            var log = plugin.claimLog();
            int keepDays = plugin.config().logKeepDays();
            Component value = Msg.of(log.filesEnabled() ? "opacbridge.status.value.logging-files-on"
                            : "opacbridge.status.value.logging-files-off")
                    .append(Component.text(" · "))
                    .append(Msg.of(log.historyEnabled() ? "opacbridge.status.value.logging-history-on"
                            : "opacbridge.status.value.logging-history-off"))
                    .append(Component.text(" · "))
                    .append(keepDays > 0 ? Msg.of("opacbridge.status.value.logging-kept-days",
                            Argument.string("days", Integer.toString(keepDays)))
                            : Msg.of("opacbridge.status.value.logging-kept-forever"))
                    .append(Component.text(" · "))
                    .append(Msg.of("opacbridge.status.value.logging-coreprotect"));
            return HealthCheck.Result.ok(value);
        }));

        runner.register(simple("dependencies", true, false, () -> {
            String type = plugin.backend().type();
            return switch (type) {
                case "sqlite" -> driver("org.sqlite.JDBC", "bundled", plugin);
                case "mysql" -> driver("org.mariadb.jdbc.Driver", "library", plugin);
                default -> HealthCheck.Result.ok(Msg.of("opacbridge.status.value.none"));
            };
        }));
    }

    private static HealthCheck.Result driver(String className, String valueKey, Main plugin) {
        Component value = Msg.of("opacbridge.status.value." + valueKey);
        try {
            Class.forName(className, false, plugin.getClass().getClassLoader());
            return HealthCheck.Result.ok(value);
        } catch (ClassNotFoundException e) {
            return HealthCheck.Result.fail(value, Msg.of("opacbridge.status.reason.driver-missing"));
        }
    }

    private static HealthCheck simple(String id, boolean fast, boolean blocking, Callable<HealthCheck.Result> body) {
        return new HealthCheck() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public boolean fast() {
                return fast;
            }

            @Override
            public boolean blocking() {
                return blocking;
            }

            @Override
            public Result run() throws Exception {
                return body.call();
            }
        };
    }
}
