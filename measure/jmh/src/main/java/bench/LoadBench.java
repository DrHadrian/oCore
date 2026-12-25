package bench;

import de.drhadrian.oStats.config.ConfigFile;
import de.drhadrian.oStats.text.Lang;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.configuration.file.YamlConfiguration;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.State;
import org.slf4j.helpers.NOPLogger;

import java.io.File;
import java.util.concurrent.TimeUnit;

/** Loading oStats' language files (367 keys, two languages) and config.yml, both already there and up to date. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class LoadBench {

    private Lang lang;
    private ConfigFile config;
    private String english;
    private String german;
    private YamlConfiguration englishYaml;
    private YamlConfiguration germanYaml;

    @org.openjdk.jmh.annotations.Setup(Level.Trial)
    public void files() {
        final File folder = Setup.tempFolder();
        this.lang = new Lang(Setup.plugin(folder), "ostats");
        this.lang.load("Stats");
        if (!this.lang.problems().isEmpty()) {
            throw new IllegalStateException(this.lang.problems().toString());
        }
        this.config = new ConfigFile(new File(folder, "config.yml"), Setup.resource("config.yml"), NOPLogger.NOP_LOGGER);
        this.config.update();
        this.english = Setup.resource("lang/en.yml");
        this.german = Setup.resource("lang/de.yml");
        this.englishYaml = Setup.yaml(this.english);
        this.germanYaml = Setup.yaml(this.german);
    }

    /** The whole load, as on start and on reload. */
    @Benchmark
    public void lang_load() {
        this.lang.load("Stats");
    }

    /** The share of reading YAML in it: Lang parses five files (en twice). */
    @Benchmark
    public int lang_share_yaml() {
        return Setup.yaml(this.english).getKeys(false).size() + Setup.yaml(this.english).getKeys(false).size()
            + Setup.yaml(this.english).getKeys(false).size() + Setup.yaml(this.german).getKeys(false).size()
            + Setup.yaml(this.german).getKeys(false).size();
    }

    /** The share of the trial parse of every text. */
    @Benchmark
    public int lang_share_trialParse() {
        final MiniMessage miniMessage = this.lang.miniMessage();
        int sum = 0;
        for (final YamlConfiguration yaml : new YamlConfiguration[]{this.englishYaml, this.germanYaml}) {
            for (final String key : yaml.getKeys(true)) {
                if (yaml.isString(key)) {
                    sum += miniMessage.deserialize(yaml.getString(key)).children().size();
                }
            }
        }
        return sum;
    }

    /** One walk through all keys, which Lang does several times per file. */
    @Benchmark
    public int lang_share_oneKeyWalk() {
        int leaves = 0;
        for (final String key : this.englishYaml.getKeys(true)) {
            if (!this.englishYaml.isConfigurationSection(key)) {
                leaves++;
            }
        }
        return leaves;
    }

    @Benchmark
    public Object config_update() {
        return this.config.update();
    }
}
