package de.drhadrian.oModControl.storage;

import org.slf4j.Logger;

import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Copies every record from one backend to another and proves the copy is complete. Blocking: run it
 * on its own thread, never the global thread. The source is only read; the target is backed up first
 * (if it has data), filled inside its import (one SQL transaction, or in memory for YAML), verified
 * record by record, and only then committed. Any problem rolls the target back.
 */
public final class StorageMigrator {

    public static final int BATCH_SIZE = 500;

    /** What was copied. {@code backup} says where the target's old data went. */
    public record Result(Map<String, Long> counts, long total, String backup, Duration duration) {
    }

    @FunctionalInterface
    public interface Progress {
        void copied(long done, long total);
    }

    private final Logger logger;
    private final int batchSize;

    public StorageMigrator(final Logger logger) {
        this(logger, BATCH_SIZE);
    }

    StorageMigrator(final Logger logger, final int batchSize) {
        this.logger = logger;
        this.batchSize = batchSize;
    }

    /**
     * @param cancelled checked between batches; when it returns true the migration stops and rolls back
     */
    public Result migrate(final StorageBackend source, final StorageBackend target, final Progress progress,
                          final BooleanSupplier cancelled) throws StorageException {
        final long start = System.nanoTime();
        final long total;
        final String backup;
        try {
            total = source.countAll().join();
            final long existing = target.countAll().join();
            backup = existing > 0 ? target.backup("before-migration").join() : "not needed, the target was empty";
            target.beginImport().join();
        } catch (final RuntimeException e) {
            throw new StorageException(StorageException.reason(e), e);
        }
        final Map<String, Long> counts = new LinkedHashMap<>();
        try {
            long done = 0;
            for (final RecordType<?> type : RecordType.ALL) {
                final long copied = this.copy(source, target, type, done, total, progress, cancelled);
                counts.put(type.name(), copied);
                done += copied;
            }
            for (final RecordType<?> type : RecordType.ALL) {
                this.verify(source, target, type, cancelled);
            }
            target.commitImport().join();
        } catch (final StorageException | RuntimeException e) {
            try {
                target.rollbackImport().join();
            } catch (final RuntimeException rollback) {
                e.addSuppressed(rollback);
                this.logger.error("Rolling back the storage migration failed too", rollback);
            }
            throw e instanceof final StorageException se ? se : new StorageException(StorageException.reason(e), e);
        }
        return new Result(counts, total, backup, Duration.ofNanos(System.nanoTime() - start));
    }

    private <R> long copy(final StorageBackend source, final StorageBackend target, final RecordType<R> type, final long doneBefore,
                          final long total, final Progress progress, final BooleanSupplier cancelled) throws StorageException {
        final long expected = source.count(type).join();
        long copied = 0;
        while (true) {
            if (cancelled.getAsBoolean()) {
                throw new StorageException("the migration was cancelled");
            }
            final List<R> batch = source.read(type, (int) copied, this.batchSize).join();
            if (batch.isEmpty()) {
                break;
            }
            target.importBatch(type, batch).join();
            copied += batch.size();
            progress.copied(doneBefore + copied, total);
            if (batch.size() < this.batchSize) {
                break;
            }
        }
        if (copied != expected) {
            throw new StorageException("could read only " + copied + " of " + expected + " " + type
                + " from " + source.type().displayName() + " (unreadable entries, see the log)");
        }
        return copied;
    }

    /**
     * Compares counts, then every record's checksum. Both sides are read in key order; records that
     * arrive in a different order wait in a map until their partner shows up.
     */
    private <R> void verify(final StorageBackend source, final StorageBackend target, final RecordType<R> type,
                            final BooleanSupplier cancelled) throws StorageException {
        final long sourceCount = source.count(type).join();
        final long targetCount = target.count(type).join();
        if (sourceCount != targetCount) {
            throw new StorageException("verification failed: " + source.type().displayName() + " has " + sourceCount + " " + type
                + ", " + target.type().displayName() + " has " + targetCount);
        }
        final Map<String, byte[]> waitingFromSource = new HashMap<>();
        final Map<String, byte[]> waitingFromTarget = new HashMap<>();
        for (int offset = 0; offset < sourceCount; offset += this.batchSize) {
            if (cancelled.getAsBoolean()) {
                throw new StorageException("the migration was cancelled");
            }
            final List<R> fromSource = source.read(type, offset, this.batchSize).join();
            final List<R> fromTarget = target.read(type, offset, this.batchSize).join();
            for (final R record : fromSource) {
                match(type, type.key(record), type.checksum(record), waitingFromTarget, waitingFromSource);
            }
            for (final R record : fromTarget) {
                match(type, type.key(record), type.checksum(record), waitingFromSource, waitingFromTarget);
            }
        }
        if (!waitingFromSource.isEmpty() || !waitingFromTarget.isEmpty()) {
            final String key = !waitingFromSource.isEmpty() ? waitingFromSource.keySet().iterator().next()
                : waitingFromTarget.keySet().iterator().next();
            throw new StorageException("verification failed: " + type + " entry " + key + " is missing on one side");
        }
    }

    private static <R> void match(final RecordType<R> type, final String key, final byte[] checksum,
                                  final Map<String, byte[]> otherSide, final Map<String, byte[]> thisSide) throws StorageException {
        final byte[] partner = otherSide.remove(key);
        if (partner == null) {
            thisSide.put(key, checksum);
        } else if (!Arrays.equals(partner, checksum)) {
            throw new StorageException("verification failed: " + type + " entry " + key + " differs after copying");
        }
    }
}
