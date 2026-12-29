package it.unimib.datai.nanofaas.metrics;

import io.micrometer.core.instrument.Clock;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.LongTaskTimer;
import io.micrometer.core.instrument.Measurement;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Statistic;
import io.micrometer.core.instrument.TimeGauge;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import it.unimib.datai.nanofaas.metricsapi.Sample;
import it.unimib.datai.nanofaas.metricsapi.Series;
import it.unimib.datai.nanofaas.metricsapi.MetricDeclaration;
import it.unimib.datai.nanofaas.metricsapi.MetricLevel;
import it.unimib.datai.nanofaas.metricsapi.MetricProducer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static it.unimib.datai.nanofaas.metricsapi.MetricLevel.ADVANCED;
import static it.unimib.datai.nanofaas.metricsapi.MetricLevel.BASIC;
import static it.unimib.datai.nanofaas.metricsapi.MetricLevel.SOAK;
import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class PrometheusExportTest {
    private static final Map<String, String> ECHO = Map.of("function", "echo");
    private static final MetricProducer DECLARED = () -> List.of(
            MetricDeclaration.of("calls_total", BASIC),
            MetricDeclaration.of("target", ADVANCED),
            MetricDeclaration.of("depth", BASIC),
            MetricDeclaration.perFunction("depth", ADVANCED),
            MetricDeclaration.of("jobs_total", BASIC),
            MetricDeclaration.perFunction("jobs_total", SOAK),
            MetricDeclaration.timer("wait_ms", BASIC, ADVANCED),
            MetricDeclaration.perFunction("wait_ms", SOAK),
            MetricDeclaration.timer("latency_ms", BASIC, ADVANCED));

    @Test
    void aMetricOnlyAModuleReadsIsRecordedAndNotShown() {
        var registry = registry(BASIC, Map.of(), "target");
        Gauge target = Gauge.builder("target", () -> 3).tag("function", "echo").register(registry);

        assertThat(target.value()).isEqualTo(3);
        assertThat(registry.find("target").gauge()).isSameAs(target);
        assertThat(registry.scrape()).doesNotContain("target");
    }

    @Test
    void aMetricNobodyWantsIsNotRecorded() {
        var registry = registry(BASIC, Map.of());
        Gauge.builder("target", () -> 3).register(registry);

        assertThat(registry.getMeters()).isEmpty();
    }

    @Test
    void switchingAMetricOffHidesItsMaximumButKeepsItForTheModuleThatReadsIt() {
        var registry = registry(ADVANCED, Map.of("latency_ms", false, "calls_total", false),
                "latency_ms_seconds_count", "calls_total");
        Timer latency = Timer.builder("latency_ms").tag("function", "echo").register(registry);
        latency.record(Duration.ofMillis(5));
        Counter.builder("calls_total").register(registry).increment();

        assertThat(latency.count()).isEqualTo(1);
        assertThat(registry.get("calls_total").counter().count()).isEqualTo(1);
        assertThat(registry.scrape()).isBlank();
        assertThat(registry.scrape("text/plain", Set.of("latency_ms_seconds_max"))).isBlank();
        assertThat(latency.takeSnapshot().histogramCounts()).as("buckets nobody can see").isEmpty();
    }

    @Test
    void switchingEverythingOffLeavesTheModulesTheirReadings() {
        var registry = registry(ADVANCED, Map.of("all", false), "latency_ms_seconds_count");
        Timer latency = Timer.builder("latency_ms").register(registry);
        latency.record(Duration.ofMillis(5));
        Counter.builder("calls_total").register(registry).increment();

        assertThat(latency.count()).isEqualTo(1);
        assertThat(registry.find("calls_total").counter()).isNull();
        assertThat(registry.scrape()).isBlank();
    }

    @Test
    void hidingOneSeriesPerFunctionKeepsTheTotalUnderTheSameName() {
        var registry = registry(BASIC, Map.of(), "depth");
        Gauge.builder("depth", () -> 7).tag("function", "").register(registry);
        Gauge.builder("depth", () -> 2).tag("function", "echo").register(registry);

        assertThat(registry.find("depth").gauges()).hasSize(2);
        assertThat(registry.scrape()).contains("depth{function=\"\"} 7.0").doesNotContain("echo");
    }

    @Test
    void hidingOneSeriesPerFunctionWorksForEveryTypeOfMetric() {
        var registry = registry(ADVANCED, Map.of(), "jobs_total", "wait_ms_seconds_count");
        for (String function : List.of("", "echo")) {
            Counter.builder("jobs_total").tag("function", function).register(registry).increment();
            Timer.builder("wait_ms").tag("function", function).register(registry).record(Duration.ofMillis(5));
        }

        assertThat(registry.get("jobs_total").tag("function", "echo").counter().count()).isEqualTo(1);
        assertThat(registry.scrape())
                .contains("jobs_total{function=\"\"} 1.0", "wait_ms_seconds_count{function=\"\"} 1",
                        "wait_ms_seconds_max{function=\"\"}", "wait_ms_seconds_bucket{function=\"\"")
                .doesNotContain("echo");
    }

    @Test
    void aHiddenMetricLeavesNothingBehindWhateverNamesItIsWrittenUnder() {
        var registry = registry(BASIC, Map.of("all", false), "uptime_seconds", "custom");
        TimeGauge.builder("uptime", () -> 5, TimeUnit.SECONDS).register(registry);
        Meter.builder("custom", Meter.Type.OTHER, Stream.of(Statistic.values())
                .map(statistic -> new Measurement(() -> 1.0, statistic)).toList()).register(registry);

        assertThat(registry.getMeters()).hasSize(2);
        assertThat(registry.scrape()).isBlank();
    }

    @Test
    void aSettingShowsMoreThanTheProfile() {
        var registry = registry(BASIC, Map.of("target", true));
        Gauge.builder("target", () -> 3).register(registry);

        assertThat(registry.scrape()).contains("target 3.0");
    }

    @Test
    void aRecordedMetricStaysUnderTheLimitsOfTheOtherFiltersShownOrNot() {
        for (var registry : List.of(registry(BASIC, Map.of()),
                registry(BASIC, Map.of("calls_total", false), "calls_total"))) {
            allowOneUri(registry);
        }
    }

    private static void allowOneUri(PrometheusMeterRegistry registry) {
        registry.config().meterFilter(MeterFilter.maximumAllowableTags("calls_total", "uri", 1, MeterFilter.deny()));
        for (String uri : List.of("/a", "/b")) {
            Counter.builder("calls_total").tag("uri", uri).register(registry).increment();
        }

        assertThat(registry.find("calls_total").counters()).hasSize(1);
    }

    @Test
    void anUndeclaredMetricAppearsFromAdvancedAndIsReportedOnce(CapturedOutput output) {
        for (MetricLevel profile : List.of(BASIC, ADVANCED)) {
            var registry = registry(profile, Map.of());
            Gauge.builder("stranger", () -> 1).tag("function", "a").register(registry);
            Gauge.builder("stranger", () -> 1).tag("function", "b").register(registry);

            assertThat(registry.scrape().contains("stranger")).isEqualTo(profile == ADVANCED);
        }
        assertThat(output.getOut().split("stranger", -1)).as("one line for each registry").hasSize(3);
    }

    @Test
    void aHiddenMetricIsKeptAndStaysHidden() {
        var kept = Set.of("latency_ms_seconds_sum", "calls_total", "target", "uptime_seconds");
        var registry = registry(export(BASIC, Map.of("all", false), kept));
        Timer.builder("latency_ms").tag("function", "echo").register(registry).record(Duration.ofSeconds(2));
        Counter.builder("calls_total").register(registry).increment();
        Gauge.builder("target", () -> 4).register(registry);
        TimeGauge.builder("uptime", () -> 5, TimeUnit.SECONDS).register(registry);
        Gauge.builder("depth", () -> 1).register(registry);

        assertThat(new MeterReadings(registry, Map::of).read(kept)).isEqualTo(Map.of(
                new Series("latency_ms_seconds_sum", ECHO), new Sample(2, true),
                new Series("calls_total", Map.of()), new Sample(1, true),
                new Series("target", Map.of()), new Sample(4, false),
                new Series("uptime_seconds", Map.of()), new Sample(5, false)));
        assertThat(registry.find("depth").gauge()).as("nobody asked for it").isNull();
        assertThat(registry.scrape()).isBlank();
    }

    private static PrometheusMeterRegistry registry(MetricLevel profile, Map<String, Boolean> enable, String... read) {
        return registry(export(profile, enable, Set.of(read)));
    }

    private static PrometheusExport export(MetricLevel profile, Map<String, Boolean> enable, Set<String> kept) {
        return new PrometheusExport(new MetricSelection(profile, enable, List.of(DECLARED)), kept);
    }

    private static PrometheusMeterRegistry registry(PrometheusExport export) {
        var registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT, export, Clock.SYSTEM);
        registry.config().meterFilter(export);
        return registry;
    }
}
