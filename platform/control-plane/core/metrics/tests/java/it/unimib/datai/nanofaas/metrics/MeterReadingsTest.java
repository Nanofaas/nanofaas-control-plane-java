package it.unimib.datai.nanofaas.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.FunctionTimer;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.LongTaskTimer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.TimeGauge;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import it.unimib.datai.nanofaas.metricsapi.MetricReading;
import it.unimib.datai.nanofaas.metricsapi.Sample;
import it.unimib.datai.nanofaas.metricsapi.Series;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** Modules decide on these values, so they are the same whatever the metrics are exported to. */
class MeterReadingsTest {
    private static final Map<String, String> ECHO = Map.of("function", "echo");

    static Stream<MeterRegistry> registries() {
        return Stream.of(new PrometheusMeterRegistry(PrometheusConfig.DEFAULT), new SimpleMeterRegistry());
    }

    @ParameterizedTest
    @MethodSource("registries")
    void metricsAreReadUnderTheNamesPrometheusGets(MeterRegistry registry) {
        Counter.builder("calls_total").tag("path", "sync").register(registry).increment(3);
        Gauge.builder("depth", () -> 7).tag("function", "").register(registry);
        Timer latency = Timer.builder("latency_ms").tag("function", "echo").register(registry);
        latency.record(Duration.ofMillis(500));
        latency.record(Duration.ofMillis(1500));

        assertThat(read(registry, "calls_total", "depth", "latency_ms_seconds_count", "latency_ms_seconds_sum",
                "latency_ms_seconds_max")).isEqualTo(Map.of(
                new Series("calls_total", Map.of("path", "sync")), new Sample(3, true),
                new Series("depth", Map.of()), new Sample(7, false),
                new Series("latency_ms_seconds_count", ECHO), new Sample(2, true),
                new Series("latency_ms_seconds_sum", ECHO), new Sample(2, true),
                new Series("latency_ms_seconds_max", ECHO), new Sample(1.5, false)));
        assertThat(read(registry, "latency_ms_seconds_sum").keySet())
                .containsExactly(new Series("latency_ms_seconds_sum", ECHO));
    }

    @ParameterizedTest
    @MethodSource("registries")
    void everyKindOfMeterIsRead(MeterRegistry registry) {
        Gauge.builder("jvm.memory.used", () -> 5).baseUnit("bytes").tag("area", "heap").register(registry);
        TimeGauge.builder("uptime", () -> 5000, TimeUnit.MILLISECONDS).register(registry);
        FunctionCounter.builder("evictions", this, it -> 6).register(registry);
        FunctionTimer.builder("pauses", this, it -> 2, it -> 3000, TimeUnit.MILLISECONDS).register(registry);
        DistributionSummary.builder("sizes").baseUnit("bytes").register(registry).record(8);

        var names = Set.of("jvm_memory_used_bytes", "uptime_seconds", "evictions_total", "pauses_seconds_count",
                "pauses_seconds_sum", "sizes_bytes_count", "sizes_bytes_sum", "sizes_bytes_max");
        assertThat(new MeterReadings(registry, Map::of).read(names)).isEqualTo(Map.of(
                new Series("jvm_memory_used_bytes", Map.of("area", "heap")), new Sample(5, false),
                new Series("uptime_seconds", Map.of()), new Sample(5, false),
                new Series("evictions_total", Map.of()), new Sample(6, true),
                new Series("pauses_seconds_count", Map.of()), new Sample(2, true),
                new Series("pauses_seconds_sum", Map.of()), new Sample(3, true),
                new Series("sizes_bytes_count", Map.of()), new Sample(1, true),
                new Series("sizes_bytes_sum", Map.of()), new Sample(8, true),
                new Series("sizes_bytes_max", Map.of()), new Sample(8, false)));
    }

    /** They go up and down with the tasks: their increase would mean nothing. */
    @ParameterizedTest
    @MethodSource("registries")
    void theTasksRunningNowAreNotACounter(MeterRegistry registry) {
        LongTaskTimer.builder("requests.active").register(registry).start();

        var read = read(registry, "requests_active_seconds_count", "requests_active_seconds_sum");
        assertThat(read).hasSize(2);
        assertThat(read).containsEntry(new Series("requests_active_seconds_count", Map.of()), new Sample(1, false));
        assertThat(read.values()).noneMatch(Sample::counter);
    }

    @ParameterizedTest
    @MethodSource("registries")
    void gaugesNobodyAsksForAreNotEvaluated(MeterRegistry registry) {
        var evaluations = new AtomicInteger();
        Gauge.builder("depth", evaluations::incrementAndGet).register(registry);
        Counter.builder("calls_total").register(registry).increment();
        evaluations.set(0);

        assertThat(read(registry, "calls_total")).hasSize(1);
        assertThat(evaluations).hasValue(0);
    }

    @Test
    void aFunctionRegisteredAgainDuringAReadingHasNoVersion() {
        var versions = new ArrayDeque<>(List.of(Map.of("f", 1L, "g", 1L), Map.of("f", 2L, "g", 1L)));
        MetricReading reading = new MeterReadings(new SimpleMeterRegistry(), versions::poll).now(Set.of("calls_total"));

        assertThat(reading.generation("f")).isNull();
        assertThat(reading.generation("g")).isEqualTo(1);
    }

    @Test
    void twoReadingsSayWhatHappenedMeanwhile() {
        var registry = new SimpleMeterRegistry();
        Counter calls = Counter.builder("calls_total").tag("function", "echo").register(registry);
        var readings = new MeterReadings(registry, () -> Map.of("echo", 1L));
        var before = readings.now(Set.of("calls_total"));
        assertThat(readings.now(Set.of("calls_total")).since(before, "echo").perSecond("calls_total")).hasValue(0);
        calls.increment();
        assertThat(readings.now(Set.of("calls_total")).since(before, "echo").perSecond("calls_total").orElseThrow())
                .isPositive();
    }

    @Test
    void readingNeverCreatesAMetric() {
        var registry = new SimpleMeterRegistry();
        assertThat(read(registry, "calls_total")).isEmpty();
        assertThat(registry.getMeters()).isEmpty();
    }

    private static Map<Series, Sample> read(MeterRegistry registry, String... names) {
        return new MeterReadings(registry, Map::of).read(Set.of(names));
    }
}
