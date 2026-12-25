package bench;

import de.drhadrian.oStats.Threads;
import de.drhadrian.oStats.text.Format;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.State;

import java.text.NumberFormat;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** One value formatted the way the plugins do it now, and the bare JDK work with a formatter that is kept. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class FormatBench {

    private static final ZoneId ZONE = ZoneId.of("Europe/Berlin");
    private final Locale locale = Locale.GERMANY; // what a German client sends
    private final Format format = new Format("ostats", ZONE, "world");
    private final Instant instant = Instant.ofEpochSecond(1_766_660_400L);
    private final Duration duration = Duration.ofSeconds(7_512);
    private long number = 1_234_567L;
    private double decimal = 1_234.56;

    private final NumberFormat prototype = NumberFormat.getIntegerInstance(this.locale);
    private final ThreadLocal<NumberFormat> perThread = ThreadLocal.withInitial(() -> NumberFormat.getIntegerInstance(this.locale));
    private final DateTimeFormatter date = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(this.locale).withZone(ZONE);
    private final Threads threads = new Threads(Setup.plugin(null));

    @Benchmark
    public Object now_integer() {
        return this.format.integer(this.number, this.locale);
    }

    @Benchmark
    public Object now_decimal() {
        return this.format.decimal(this.decimal, this.locale);
    }

    @Benchmark
    public Object now_percent() {
        return this.format.percent(0.45, this.locale);
    }

    @Benchmark
    public Object now_date() {
        return this.format.date(this.instant, this.locale);
    }

    @Benchmark
    public Object now_dateTime() {
        return this.format.dateTime(this.instant, this.locale);
    }

    @Benchmark
    public Object now_duration() {
        return this.format.duration(this.duration, this.locale);
    }

    @Benchmark
    public Object jdk_integer_newEachTime() {
        return NumberFormat.getIntegerInstance(this.locale).format(this.number);
    }

    @Benchmark
    public Object jdk_integer_cloneOfKept() {
        return ((NumberFormat) this.prototype.clone()).format(this.number);
    }

    @Benchmark
    public Object jdk_integer_onePerThread() {
        return this.perThread.get().format(this.number);
    }

    @Benchmark
    public Object jdk_date_newEachTime() {
        return DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(this.locale).withZone(ZONE).format(this.instant);
    }

    @Benchmark
    public Object jdk_date_kept() {
        return this.date.format(this.instant);
    }

    @Benchmark
    public Object now_threads_global() {
        return this.threads.global();
    }
}
