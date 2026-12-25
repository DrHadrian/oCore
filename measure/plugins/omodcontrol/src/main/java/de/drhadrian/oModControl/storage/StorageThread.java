package de.drhadrian.oModControl.storage;

import org.slf4j.Logger;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** The one thread a backend runs every operation on, in submission order. */
public final class StorageThread {

    @FunctionalInterface
    public interface Task {
        void run() throws Exception;
    }

    @FunctionalInterface
    public interface Query<T> {
        T get() throws Exception;
    }

    private final Logger logger;
    private final ExecutorService executor;

    public StorageThread(final String name, final Logger logger) {
        this.logger = logger;
        this.executor = Executors.newSingleThreadExecutor(r -> {
            final Thread thread = new Thread(r, name);
            thread.setDaemon(true);
            return thread;
        });
    }

    public CompletableFuture<Void> run(final String what, final Task task) {
        return this.supply(what, () -> {
            task.run();
            return null;
        });
    }

    /** Runs the query; failures are logged with what was being done and complete the future exceptionally. */
    public <T> CompletableFuture<T> supply(final String what, final Query<T> query) {
        final CompletableFuture<T> result = new CompletableFuture<>();
        try {
            this.executor.execute(() -> {
                try {
                    result.complete(query.get());
                } catch (final Exception | LinkageError e) {
                    this.logger.error("Storage error while " + what, e);
                    result.completeExceptionally(e);
                }
            });
        } catch (final java.util.concurrent.RejectedExecutionException e) {
            this.logger.warn("Storage is closed, dropped: " + what);
            result.completeExceptionally(new StorageException("the storage is closed"));
        }
        return result;
    }

    /** Waits for queued work (up to 15 s), then stops the thread. */
    public void shutdown() {
        this.executor.shutdown();
        try {
            if (!this.executor.awaitTermination(15, TimeUnit.SECONDS)) {
                this.logger.warn("The storage queue did not finish in time; some writes may be lost.");
                this.executor.shutdownNow();
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
