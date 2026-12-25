package de.drhadrian.oModControl.check;

import de.drhadrian.oModControl.protocol.Entry;
import de.drhadrian.oModControl.protocol.Protocol;
import de.drhadrian.oModControl.protocol.ProtocolException;
import org.jspecify.annotations.Nullable;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * One connection's conversation with the client mod, from its {@code HELLO} to the last part of its
 * report. Messages arrive on network threads, the login waits on another, so every method is
 * synchronized and the result is a future.
 */
public final class Session {

    /** More messages than a complete conversation needs: the connection is misbehaving. */
    static final int MAX_MESSAGES = Protocol.MAX_PARTS + 4;
    /** Entries over all parts. */
    static final int MAX_ENTRIES = 2_000;

    private static final SecureRandom RANDOM = new SecureRandom();

    private final long created;
    private final CompletableFuture<List<Entry>> report = new CompletableFuture<>();
    private Protocol.@Nullable Hello hello;
    private byte @Nullable [] nonce;
    private @Nullable List<Entry>[] parts;
    private int received;
    private int messages;

    public Session(final long created) {
        this.created = created;
    }

    public long created() {
        return this.created;
    }

    /** Completes with every reported entry, or fails with a {@link ProtocolException} saying what was wrong. */
    public CompletableFuture<List<Entry>> report() {
        return this.report;
    }

    public synchronized Protocol.@Nullable Hello hello() {
        return this.hello;
    }

    /**
     * Handles one message from the client. Returns the answer to send back (the challenge after a
     * hello), if any. A message that breaks the protocol fails {@link #report()}; everything after
     * that is ignored.
     */
    public synchronized Optional<Protocol.Message> receive(final byte[] data, final long ruleVersion) {
        if (this.report.isDone()) {
            return Optional.empty();
        }
        if (++this.messages > MAX_MESSAGES) {
            return this.fail("too many messages");
        }
        final Protocol.Message message;
        try {
            message = Protocol.decode(data);
        } catch (final ProtocolException e) {
            return this.fail(e.getMessage());
        }
        return switch (message) {
            case Protocol.Hello h -> {
                if (this.hello != null) {
                    yield this.fail("a second hello");
                }
                this.hello = h;
                final byte[] fresh = new byte[Protocol.NONCE_BYTES];
                RANDOM.nextBytes(fresh);
                this.nonce = fresh;
                yield Optional.of(new Protocol.Challenge(fresh, ruleVersion));
            }
            case Protocol.Report r -> this.part(r);
            case Protocol.Challenge c -> this.fail("a challenge from the client");
            case Protocol.Verdict v -> this.fail("a verdict from the client");
        };
    }

    @SuppressWarnings("unchecked")
    private Optional<Protocol.Message> part(final Protocol.Report r) {
        if (this.nonce == null) {
            return this.fail("a report before the hello");
        }
        if (!MessageDigest.isEqual(this.nonce, r.nonce())) {
            return this.fail("a report with the wrong code");
        }
        if (this.parts == null) {
            this.parts = new List[r.parts()];
        } else if (this.parts.length != r.parts()) {
            return this.fail("parts of different reports");
        }
        if (this.parts[r.part()] != null) {
            return this.fail("part " + r.part() + " twice");
        }
        this.parts[r.part()] = r.entries();
        this.received++;
        if (this.received == this.parts.length) {
            final List<Entry> all = new ArrayList<>();
            for (final List<Entry> part : this.parts) {
                all.addAll(part);
            }
            if (all.size() > MAX_ENTRIES) {
                return this.fail(all.size() + " entries");
            }
            this.report.complete(List.copyOf(all));
        }
        return Optional.empty();
    }

    private Optional<Protocol.Message> fail(final String reason) {
        this.report.completeExceptionally(new ProtocolException(reason));
        return Optional.empty();
    }
}
