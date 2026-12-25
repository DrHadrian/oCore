package de.drhadrian.oModControl.check;

import de.drhadrian.oModControl.log.ActionLog;
import de.drhadrian.oModControl.log.Actor;
import de.drhadrian.oModControl.log.LogLine;
import de.drhadrian.oModControl.storage.RecordType;
import de.drhadrian.oModControl.storage.RuleRecord;
import de.drhadrian.oModControl.storage.StateRecord;
import de.drhadrian.oModControl.storage.StorageException;
import de.drhadrian.oModControl.storage.StorageManager;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;

/**
 * Changes the rules. Runs on the global thread, which owns them: each change is applied to the
 * in-memory rules at once (so the next login sees it), the rule version is raised, both are saved
 * in order on the storage thread, the downloads are looked up again, and the change is logged.
 * If saving fails, the rules are read back from the storage, so memory never claims more than
 * is stored.
 */
public final class RuleService {

    /** Why a change was refused. */
    public enum Refusal {
        /** A storage migration is running. */
        BUSY,
        /** The storage is locked. */
        UNAVAILABLE
    }

    private final CheckService checks;
    private final StorageManager storage;
    private final ActionLog log;
    private final Executor async;
    private final LongSupplier clock;
    private final Logger logger;
    /** Runs after every change (the modpack follows the rules). */
    private volatile Runnable afterChange = () -> { };

    public RuleService(final CheckService checks, final StorageManager storage, final ActionLog log, final Executor async, final LongSupplier clock,
                       final Logger logger) {
        this.checks = checks;
        this.storage = storage;
        this.log = log;
        this.async = async;
        this.clock = clock;
        this.logger = logger;
    }

    /** Sets what runs after every change, on the global thread. */
    public void afterChange(final Runnable listener) {
        this.afterChange = listener;
    }

    /** Null when changes are possible right now, otherwise why not. */
    public @Nullable Refusal refusal() {
        return switch (this.storage.state()) {
            case READY -> null;
            case MIGRATING -> Refusal.BUSY;
            case LOCKED -> Refusal.UNAVAILABLE;
        };
    }

    /**
     * Sets the decision about a subject; an existing minimum version stays. Returns the new rule,
     * or null when changes aren't possible ({@link #refusal()}).
     */
    public @Nullable RuleRecord set(final Actor actor, final String subject, final String name, final Decision decision) {
        if (this.refusal() != null) {
            return null;
        }
        final RuleRecord old = this.checks.rules().get(subject);
        final RuleRecord rule = new RuleRecord(subject, name, decision.configName(), old == null ? null : old.minVersion(),
            old == null ? 0 : old.minPublished(), old == null ? 0 : old.graceUntil(), actor.id(), actor.name(), this.clock.getAsLong());
        this.save(List.of(rule), null);
        this.log.log("RULE_SET", actor, null, LogLine.details("subject", subject, "name", LogLine.playerText(name), "decision", decision.configName(),
            "before", old == null ? "none" : old.decision()));
        return rule;
    }

    /** One decision in {@link #setAll}. */
    public record Wanted(String subject, String name, Decision decision) {
    }

    /**
     * Sets many decisions at once (an import): one rule version, one look-up of the downloads.
     * Rules that already have the decision stay as they are. Returns the rules that changed, or
     * null when changes aren't possible.
     */
    public @Nullable List<RuleRecord> setAll(final Actor actor, final List<Wanted> wanted) {
        if (this.refusal() != null) {
            return null;
        }
        final RuleSet current = this.checks.rules();
        final Map<String, RuleRecord> changed = new java.util.LinkedHashMap<>();
        for (final Wanted want : wanted) {
            final RuleRecord old = changed.containsKey(want.subject()) ? changed.get(want.subject()) : current.get(want.subject());
            if (old != null && RuleSet.decision(old) == want.decision()) {
                continue;
            }
            changed.put(want.subject(), new RuleRecord(want.subject(), want.name(), want.decision().configName(), old == null ? null : old.minVersion(),
                old == null ? 0 : old.minPublished(), old == null ? 0 : old.graceUntil(), actor.id(), actor.name(), this.clock.getAsLong()));
        }
        if (changed.isEmpty()) {
            return List.of();
        }
        this.save(List.copyOf(changed.values()), null);
        for (final RuleRecord rule : changed.values()) {
            final RuleRecord old = current.get(rule.subject());
            this.log.log("RULE_SET", actor, null, LogLine.details("subject", rule.subject(), "name", LogLine.playerText(rule.name()), "decision",
                rule.decision(), "before", old == null ? "none" : old.decision()));
        }
        return List.copyOf(changed.values());
    }

    /** Removes a rule. Returns the removed rule, or null when there was none or changes aren't possible. */
    public @Nullable RuleRecord remove(final Actor actor, final String subject) {
        if (this.refusal() != null) {
            return null;
        }
        final RuleRecord old = this.checks.rules().get(subject);
        if (old == null) {
            return null;
        }
        this.save(List.of(), subject);
        this.log.log("RULE_REMOVED", actor, null, LogLine.details("subject", subject, "name", LogLine.playerText(old.name()), "decision",
            old.decision()));
        return old;
    }

    /**
     * Sets (or with {@code version} null clears) the oldest allowed version of a project rule.
     *
     * @param published  when that version was published (epoch ms)
     * @param graceUntil until when older versions are still let in (epoch ms), 0 for none
     * @return the changed rule, or null when there is no rule or changes aren't possible
     */
    public @Nullable RuleRecord minVersion(final Actor actor, final String subject, final @Nullable String version, final String versionNumber,
                                           final long published, final long graceUntil) {
        if (this.refusal() != null) {
            return null;
        }
        final RuleRecord old = this.checks.rules().get(subject);
        if (old == null) {
            return null;
        }
        final RuleRecord rule = new RuleRecord(subject, old.name(), old.decision(), version, version == null ? 0 : published,
            version == null ? 0 : graceUntil, actor.id(), actor.name(), this.clock.getAsLong());
        this.save(List.of(rule), null);
        if (version == null) {
            this.log.log("MIN_VERSION_CLEARED", actor, null, LogLine.details("subject", subject, "name", LogLine.playerText(old.name())));
        } else {
            this.log.log("MIN_VERSION_SET", actor, null, LogLine.details("subject", subject, "name", LogLine.playerText(old.name()), "version",
                versionNumber, "version-id", version, "grace-until", graceUntil == 0 ? "none" : Instant.ofEpochMilli(graceUntil).toString()));
        }
        return rule;
    }

    /** Applies a change in memory, then saves it and the new rule version in order. */
    private void save(final List<RuleRecord> puts, final @Nullable String removed) {
        final RuleSet before = this.checks.rules();
        final Map<String, RuleRecord> next = new HashMap<>(before.rules());
        for (final RuleRecord put : puts) {
            next.put(put.subject(), put);
        }
        if (removed != null) {
            next.remove(removed);
        }
        final long version = before.version() + 1;
        this.checks.replaceRules(new RuleSet(version, next));
        final CompletableFuture<?> write = removed == null ? this.storage.table(RecordType.RULES).putAll(puts)
            : this.storage.table(RecordType.RULES).remove(removed);
        final CompletableFuture<Void> stamp = this.storage.table(RecordType.STATE)
            .put(new StateRecord(CheckService.RULE_VERSION, Long.toString(version)));
        CompletableFuture.allOf(write, stamp).whenComplete((ignored, error) -> {
            if (error != null) {
                this.logger.error("Could not save a rule change (" + StorageException.reason(error) + "); reading the rules back from the storage.");
                this.async.execute(this.checks::load);
            }
        });
        this.checks.refreshInstalls();
        this.afterChange.run();
    }
}
