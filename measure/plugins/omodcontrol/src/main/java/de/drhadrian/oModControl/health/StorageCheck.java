package de.drhadrian.oModControl.health;

import de.drhadrian.oModControl.storage.StorageBackend;
import de.drhadrian.oModControl.storage.StorageException;
import de.drhadrian.oModControl.storage.StorageManager;
import de.drhadrian.oModControl.storage.StorageSettings;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The active backend, whether it answers, how fast, and its schema version. Read-only, and never
 * shows connection details or credentials.
 */
public final class StorageCheck implements HealthCheck {

    /** Slower round trips than this are reported as a warning. */
    static final Duration SLOW = Duration.ofMillis(500);
    private static final long TIMEOUT_SECONDS = 10;

    private final String namespace;
    private final StorageManager storage;

    public StorageCheck(final String namespace, final StorageManager storage) {
        this.namespace = namespace;
        this.storage = storage;
    }

    @Override
    public String id() {
        return "storage";
    }

    @Override
    public boolean blocking() {
        return true;
    }

    @Override
    public Result run() throws InterruptedException {
        final StorageSettings settings = this.storage.settings();
        final Component name = settings == null
            ? Component.translatable(this.namespace + ".status.storage-unknown")
            : Component.text(settings.type().displayName());
        final StorageManager.State state = this.storage.state();
        if (state == StorageManager.State.LOCKED) {
            return Result.fail(name, Component.translatable(this.namespace + ".status.storage-locked",
                Argument.string("reason", this.storage.lockReason())));
        }
        final StorageBackend backend;
        try {
            backend = this.storage.backend();
        } catch (final IllegalStateException e) { // closed between the two calls (reload)
            return Result.fail(name, Component.translatable(this.namespace + ".status.storage-locked",
                Argument.string("reason", this.storage.lockReason())));
        }
        final Duration ping;
        try {
            ping = backend.ping().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (final ExecutionException e) {
            return Result.fail(name, Component.translatable(this.namespace + ".status.storage-unreachable",
                Argument.string("reason", StorageException.reason(e))));
        } catch (final TimeoutException e) {
            return Result.fail(name, Component.translatable(this.namespace + ".status.storage-timeout",
                Argument.string("seconds", String.valueOf(TIMEOUT_SECONDS))));
        }
        final Component value = Component.translatable(this.namespace + ".status.storage-value",
            Argument.component("type", name),
            Argument.string("schema", String.valueOf(backend.formatVersion())),
            Argument.component("time", Component.translatable(this.namespace + ".format.millisecond",
                Argument.string("value", String.valueOf(ping.toMillis())))));
        if (state == StorageManager.State.MIGRATING) {
            return Result.warn(value, Component.translatable(this.namespace + ".status.storage-migrating"));
        }
        if (ping.compareTo(SLOW) > 0) {
            return Result.warn(value, Component.translatable(this.namespace + ".status.storage-slow"));
        }
        return Result.ok(value);
    }
}
