package de.drhadrian.oStats.health;

import de.drhadrian.oStats.stats.TrackingService;
import de.drhadrian.oStats.storage.StorageManager;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;

/**
 * Playtime tracking: players online, players whose last data is still waiting to be written, and
 * whether the last saves worked. Reads only the service's state (global thread).
 */
public final class TrackingCheck implements HealthCheck {

    private final String namespace;
    private final TrackingService tracking;

    public TrackingCheck(final String namespace, final TrackingService tracking) {
        this.namespace = namespace;
        this.tracking = tracking;
    }

    @Override
    public String id() {
        return "tracking";
    }

    @Override
    public Result run() {
        final Component value = Component.translatable(this.namespace + ".status.tracking-value",
            Argument.string("online", String.valueOf(this.tracking.onlineCount())),
            Argument.string("waiting", String.valueOf(this.tracking.waitingCount())));
        if (this.tracking.failedSaves() > 0) {
            return Result.warn(value, Component.translatable(this.namespace + ".status.tracking-save-failed",
                Argument.string("count", String.valueOf(this.tracking.failedSaves())),
                Argument.string("reason", this.tracking.lastSaveError())));
        }
        if (this.tracking.storage().state() != StorageManager.State.READY) {
            return Result.warn(value, Component.translatable(this.namespace + ".status.tracking-paused"));
        }
        return Result.ok(value);
    }
}
