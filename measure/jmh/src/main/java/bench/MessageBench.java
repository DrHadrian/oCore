package bench;

import de.drhadrian.oStats.text.Format;
import de.drhadrian.oStats.text.Lang;
import de.drhadrian.oStats.text.Msg;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.kyori.adventure.translation.GlobalTranslator;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.State;

import java.time.Duration;
import java.time.ZoneId;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Showing messages: what the server does for every viewer. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class MessageBench {

    /** Language stores of other plugins registered next to ours: 0 = alone, 6 = all seven plugins. */
    @Param({"0", "6"})
    public int otherPlugins;

    private final Locale locale = Locale.GERMANY;
    private final Format format = new Format("ostats", ZoneId.of("Europe/Berlin"), "world");
    private Lang lang;
    private String plainValue;

    @org.openjdk.jmh.annotations.Setup(Level.Trial)
    public void load() {
        this.lang = new Lang(Setup.plugin(Setup.tempFolder()), "ostats");
        this.lang.load("Stats");
        Setup.otherPlugins(this.otherPlugins);
        this.plainValue = Setup.yaml(Setup.resource("lang/de.yml")).getString("ostats.common.no-permission");
        final String shown = PlainTextComponentSerializer.plainText().serialize(this.render_withoutArguments());
        if (!shown.equals("Stats » Dazu hast du keine Berechtigung.")) {
            throw new IllegalStateException("not translated: " + shown);
        }
    }

    @Benchmark
    public Component render_withoutArguments() {
        return GlobalTranslator.render(Msg.of("ostats.common.no-permission"), this.locale);
    }

    /** Only the MiniMessage parse of the same text, to see its share. */
    @Benchmark
    public Component parse_withoutArguments() {
        return this.lang.miniMessage().deserialize(this.plainValue);
    }

    /** A leaderboard page as /profile top shows it: ten lines with rank, name and value. */
    @Benchmark
    public int page_leaderboard() {
        int sum = 0;
        for (int i = 1; i <= 10; i++) {
            sum += GlobalTranslator.render(Msg.of("ostats.top.line",
                Argument.component("rank", this.format.integer(i, this.locale)),
                Argument.component("player", Component.text("Player" + i)),
                Argument.component("value", this.format.duration(Duration.ofSeconds(9_000_000L / i), this.locale))), this.locale).children().size();
        }
        return sum;
    }

    /** %ostats_playtime%: formatted, rendered and made plain text, for every player on every refresh of a tab list. */
    @Benchmark
    public String placeholder_playtime() {
        return PlainTextComponentSerializer.plainText().serialize(
            GlobalTranslator.render(this.format.duration(Duration.ofSeconds(9_000_000L), this.locale), this.locale));
    }
}
