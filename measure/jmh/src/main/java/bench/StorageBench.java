package bench;

import de.drhadrian.oStats.storage.StorageManager;
import de.drhadrian.oStats.storage.StorageSettings;
import org.bukkit.configuration.file.YamlConfiguration;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.slf4j.helpers.NOPLogger;

import java.util.concurrent.TimeUnit;

/** oStats builds a new wrapper object on every access to a repository. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class StorageBench {

    private StorageManager storage;

    @org.openjdk.jmh.annotations.Setup(Level.Trial)
    public void open() {
        final YamlConfiguration config = new YamlConfiguration();
        config.set("storage.type", "yaml");
        this.storage = new StorageManager(NOPLogger.NOP_LOGGER);
        if (!this.storage.open(StorageSettings.load(config, Setup.tempFolder(), NOPLogger.NOP_LOGGER))) {
            throw new IllegalStateException(this.storage.lockReason());
        }
    }

    @TearDown(Level.Trial)
    public void close() {
        this.storage.close();
    }

    @Benchmark
    public Object now_repositoryAccess() {
        return this.storage.stats();
    }

    @Benchmark
    public Object now_backendAccess() {
        return this.storage.backend();
    }
}
