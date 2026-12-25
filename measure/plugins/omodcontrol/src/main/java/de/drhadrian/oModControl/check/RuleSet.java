package de.drhadrian.oModControl.check;

import de.drhadrian.oModControl.storage.RuleRecord;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Every rule, at one moment: an immutable snapshot, safe to read from any thread (logins are
 * checked on async threads). A change makes a new snapshot with a higher {@link #version()}.
 *
 * @param version the rule version; raised with every change, sent to clients
 * @param rules   by subject ({@code project:...}, {@code file:...}, {@code mod:...})
 */
public record RuleSet(long version, Map<String, RuleRecord> rules) {

    public static final RuleSet EMPTY = new RuleSet(0, Map.of());

    public RuleSet {
        rules = Map.copyOf(rules);
    }

    public static RuleSet of(final long version, final Collection<RuleRecord> rules) {
        return new RuleSet(version, rules.stream().collect(Collectors.toMap(RuleRecord::subject, Function.identity(), (a, b) -> b)));
    }

    public @Nullable RuleRecord get(final String subject) {
        return this.rules.get(subject);
    }

    public @Nullable RuleRecord project(final String projectId) {
        return this.rules.get(RuleRecord.PROJECT + projectId);
    }

    public @Nullable RuleRecord file(final String sha512) {
        return this.rules.get(RuleRecord.FILE + sha512);
    }

    public @Nullable RuleRecord mod(final String modId) {
        return this.rules.get(RuleRecord.MOD + modId);
    }

    /** The decision of a rule; a stored value this version doesn't know counts as blocked (the safe side). */
    public static Decision decision(final RuleRecord rule) {
        final Decision decision = Decision.parse(rule.decision());
        return decision == null ? Decision.BLOCKED : decision;
    }

    /** Rules with this decision, in a stable order. */
    public List<RuleRecord> with(final Decision decision) {
        return this.rules.values().stream().filter(r -> decision(r) == decision).sorted((a, b) -> a.subject().compareTo(b.subject())).toList();
    }

    public int size() {
        return this.rules.size();
    }
}
