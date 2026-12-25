package de.drhadrian.oPACServerBridge.health;

import java.time.Duration;
import java.util.List;

/** The results of one run, in registration order. Shared class: keep it identical in all plugins. */
public record HealthReport(List<Entry> entries, Duration duration) {

    public record Entry(String id, HealthCheck.Result result) {
    }

    public HealthReport {
        entries = List.copyOf(entries);
    }

    public long count(final HealthCheck.State state) {
        return this.entries.stream().filter(e -> e.result().state() == state).count();
    }

    /** Entries that are not OK. */
    public List<Entry> problems() {
        return this.entries.stream().filter(e -> e.result().state() != HealthCheck.State.OK).toList();
    }
}
