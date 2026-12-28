package it.unimib.datai.nanofaas.controlplane.config;

import io.micrometer.core.instrument.Clock;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import it.unimib.datai.nanofaas.metrics.MetricSelection;
import it.unimib.datai.nanofaas.metrics.PrometheusExport;
import it.unimib.datai.nanofaas.metricsapi.MetricDeclaration;
import it.unimib.datai.nanofaas.metricsapi.MetricLevel;
import it.unimib.datai.nanofaas.metricsapi.MetricProducer;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static it.unimib.datai.nanofaas.metricsapi.MetricLevel.ADVANCED;
import static it.unimib.datai.nanofaas.metricsapi.MetricLevel.BASIC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class MetricsProfileConfigurationTest {
    private final MetricsProfileConfiguration configuration = new MetricsProfileConfiguration();

    /** The levels the cases below need. DeclaredMetricsTest checks the ones the platform declares. */
    private static final MetricProducer DECLARED = () -> List.of(
            MetricDeclaration.of("function_dispatch_total", BASIC),
            MetricDeclaration.of("function_cold_start_total", BASIC),
            MetricDeclaration.timer("function_latency_ms", BASIC, ADVANCED),
            MetricDeclaration.timer("function_completion_latency_ms", ADVANCED, ADVANCED),
            MetricDeclaration.timer("scheduler_switch_duration", BASIC, ADVANCED),
            MetricDeclaration.of("function_concurrency_controller_mode", ADVANCED),
            MetricDeclaration.of("sync_queue_depth", BASIC),
            MetricDeclaration.perFunction("sync_queue_depth", ADVANCED),
            MetricDeclaration.of("nanofaas_oneshot_epochs_total", BASIC),
            MetricDeclaration.of("nanofaas_oneshot_operational_seconds", BASIC),
            MetricDeclaration.of("nanofaas_oneshot_solver_seconds", BASIC),
            MetricDeclaration.of("nanofaas_oneshot_auction_seconds", BASIC),
            MetricDeclaration.of("p2p_peers", BASIC),
            MetricDeclaration.of("p2p_peers_active", BASIC),
            MetricDeclaration.of("p2p_peer_rtt_ms", BASIC));

    @Test
    void completionHistogramIsAvailableInAdvancedOnly() {
        PrometheusMeterRegistry advanced = prometheusFor(MetricLevel.ADVANCED);
        var idleMetrics = new it.unimib.datai.nanofaas.controlplane.service.Metrics(advanced, new it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry());
        idleMetrics.registerFunction("idle");
        assertThat(advanced.scrape().lines().anyMatch(line ->
                line.startsWith("function_completion_latency_ms_seconds_count{")
                        && line.contains("function=\"idle\"")
                        && line.contains("path=\"async\"")
                        && line.contains("outcome=\"success\"")
                        && line.matches(".* 0(?:\\.0)?$"))).isTrue();
        Timer.builder("function_completion_latency_ms")
                .tags("function", "echo", "path", "async", "outcome", "success")
                .register(advanced).record(80, TimeUnit.MILLISECONDS);
        assertThat(advanced.scrape()).contains("function_completion_latency_ms_seconds_bucket");
        PrometheusMeterRegistry basic = prometheusFor(MetricLevel.BASIC);
        Timer.builder("function_completion_latency_ms")
                .tags("function", "echo", "path", "async", "outcome", "success")
                .register(basic).record(80, TimeUnit.MILLISECONDS);
        assertThat(basic.scrape()).doesNotContain("function_completion_latency_ms_seconds");
    }

    @Test
    void oneShotAndPeerMetersKeepTheirPrometheusNamesInEveryProfile() {
        for (var profile : MetricLevel.values()) {
            var registry = prometheusFor(profile);
            try {
                registry.counter("nanofaas_oneshot_epochs_total", "status", "PREPARED").increment();
                registry.timer("nanofaas_oneshot_operational_seconds").record(1, TimeUnit.SECONDS);
                registry.timer("nanofaas_oneshot_solver_seconds").record(2, TimeUnit.SECONDS);
                registry.timer("nanofaas_oneshot_auction_seconds", "status", "DEADLINE")
                        .record(3, TimeUnit.SECONDS);
                Gauge.builder("p2p_peers", () -> 1).register(registry);
                Gauge.builder("p2p_peers_active", () -> 0).register(registry);
                Gauge.builder("p2p_peer_rtt_ms", () -> Double.NaN).tag("peer", "other").register(registry);

                String scrape = registry.scrape();
                assertThat(scrape).describedAs("profile %s", profile).contains(
                        "# TYPE nanofaas_oneshot_epochs_total counter",
                        "nanofaas_oneshot_epochs_total{status=\"PREPARED\"} 1.0",
                        "# TYPE nanofaas_oneshot_auction_seconds summary",
                        "nanofaas_oneshot_auction_seconds_count{status=\"DEADLINE\"} 1",
                        "nanofaas_oneshot_auction_seconds_sum{status=\"DEADLINE\"} 3.0",
                        "nanofaas_oneshot_auction_seconds_max{status=\"DEADLINE\"} 3.0",
                        "# TYPE p2p_peers gauge", "p2p_peers 1.0",
                        "# TYPE p2p_peers_active gauge", "p2p_peers_active 0.0",
                        "# TYPE p2p_peer_rtt_ms gauge", "p2p_peer_rtt_ms{peer=\"other\"} NaN");
                for (String timer : new String[]{"nanofaas_oneshot_operational_seconds",
                        "nanofaas_oneshot_solver_seconds"}) {
                    assertThat(scrape).contains("# TYPE " + timer + " summary",
                            timer + "_count 1", timer + "_sum ", timer + "_max ");
                }
                assertThat(scrape).doesNotContain("_bucket", "_seconds_seconds", "_total_total");
            } finally {
                registry.close();
            }
        }
    }

    @Test
    void basicKeepsOperationalMetricsAndDropsAdvancedMetrics() {
        SimpleMeterRegistry registry = registryFor(MetricLevel.BASIC);

        Counter.builder("function_dispatch_total").tag("function", "echo").register(registry);
        Counter.builder("function_cold_start_total").tag("function", "echo").register(registry);
        Gauge.builder("function_concurrency_controller_mode", () -> 1).register(registry);

        assertThat(registry.find("function_dispatch_total").counter()).isNotNull();
        // Cold starts moved into basic on 2026-08-23. On a FaaS they are the first
        // thing anyone asks when latency moves, they fire once per 250,000
        // dispatches at the rate measured here, and the counter costs 4.86ns. This
        // line used to assert the opposite.
        assertThat(registry.find("function_cold_start_total").counter()).isNotNull();
        assertThat(registry.find("function_concurrency_controller_mode").gauge()).isNull();
    }

    @Test
    void basicKeepsGlobalSyncQueueDepthAndDropsPerFunctionSeries() {
        SimpleMeterRegistry registry = registryFor(MetricLevel.BASIC);

        Gauge.builder("sync_queue_depth", () -> 1).tag("function", "").register(registry);
        Gauge.builder("sync_queue_depth", () -> 1).tag("function", "echo").register(registry);

        assertThat(registry.find("sync_queue_depth").tag("function", "").gauge()).isNotNull();
        assertThat(registry.find("sync_queue_depth").tag("function", "echo").gauge()).isNull();
    }

    @Test
    void advancedKeepsDetailedMetricsAndConfiguresFunctionTimerHistograms() {
        SimpleMeterRegistry registry = registryFor(MetricLevel.ADVANCED);
        Counter.builder("function_cold_start_total").tag("function", "echo").register(registry);

        Meter.Id timerId = new Meter.Id(
                "function_latency_ms", Tags.of("function", "echo"), null, null, Meter.Type.TIMER);
        DistributionStatisticConfig distribution = export(MetricLevel.ADVANCED)
                .configure(timerId, DistributionStatisticConfig.DEFAULT);

        assertThat(registry.find("function_cold_start_total").counter()).isNotNull();
        assertThat(distribution.isPercentileHistogram()).isTrue();
    }

    @Test
    void nonBasicPublishesTheSwitchDurationHistogramAndBasicDoesNot() {
        // The campaign freezes maxSwitchPauseP99Ms - 100 ms - against
        // scheduler_switch_duration, and a p99 has no series to be read from
        // without buckets. The timer carries no function tag and there is one
        // engine, so this histogram is a fixed bucket set rather than one scaled
        // by the number of functions, which is why it can be on at all.
        for (MetricLevel profile : List.of(MetricLevel.ADVANCED, MetricLevel.SOAK)) {
            PrometheusMeterRegistry registry = prometheusFor(profile);
            Timer.builder("scheduler_switch_duration").register(registry)
                    .record(1, TimeUnit.MILLISECONDS);

            String scrape = registry.scrape();
            assertThat(scrape)
                    .describedAs("under %s the p99 budget has no series behind it", profile)
                    .contains("scheduler_switch_duration_seconds_bucket{le=\"")
                    .contains("scheduler_switch_duration_seconds_bucket{le=\"+Inf\"");
        }

        PrometheusMeterRegistry basic = prometheusFor(MetricLevel.BASIC);
        Timer.builder("scheduler_switch_duration").register(basic)
                .record(1, TimeUnit.MILLISECONDS);

        // Basic keeps the timer and the maximum the soak's pause budget reads
        // today - what it does not get is the histogram, which is the narrowing.
        assertThat(basic.scrape())
                .describedAs("basic must not pay for buckets")
                .doesNotContain("scheduler_switch_duration_seconds_bucket{le=\"");
        assertThat(basic.find("scheduler_switch_duration").timer()).isNotNull();
        assertThat(basic.scrape()).contains("scheduler_switch_duration_seconds_max");
    }

    @Test
    void soakParsesCaseInsensitivelyAndUsesAdvancedHistogramConfiguration() {
        assertThat(configuration.metricsProfile("soak"))
                .isEqualTo(MetricLevel.SOAK);
        assertThat(configuration.metricsProfile("SoAk"))
                .isEqualTo(MetricLevel.SOAK);

        Meter.Id timerId = new Meter.Id(
                "function_latency_ms", Tags.of("function", "echo"), null, null, Meter.Type.TIMER);
        DistributionStatisticConfig advanced = export(MetricLevel.ADVANCED)
                .configure(timerId, DistributionStatisticConfig.DEFAULT);
        DistributionStatisticConfig soak = export(MetricLevel.SOAK)
                .configure(timerId, DistributionStatisticConfig.DEFAULT);

        assertThat(soak.isPercentileHistogram()).isEqualTo(advanced.isPercentileHistogram());
    }

    @Test
    void publishesActiveProfileAndRejectsUnknownValues() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MetricLevel profile = configuration.metricsProfile("AdVaNcEd");

        configuration.metricsProfileInfo(registry, profile);

        assertThat(registry.find("nanofaas_metrics_profile_info").tag("profile", "advanced").gauge())
                .extracting(Gauge::value)
                .isEqualTo(1.0);

        SimpleMeterRegistry soakRegistry = new SimpleMeterRegistry();
        configuration.metricsProfileInfo(
                soakRegistry, configuration.metricsProfile("soak"));
        assertThat(soakRegistry.find("nanofaas_metrics_profile_info").tag("profile", "soak").gauge())
                .extracting(Gauge::value)
                .isEqualTo(1.0);

        assertThatIllegalArgumentException()
                .isThrownBy(() -> configuration.metricsProfile("verbose"))
                .withMessageContaining("basic")
                .withMessageContaining("advanced");
    }

    private static PrometheusExport export(MetricLevel profile) {
        return new PrometheusExport(new MetricSelection(profile, Map.of(), List.of(DECLARED), List.of()), Set.of());
    }

    private static SimpleMeterRegistry registryFor(MetricLevel profile) {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        registry.config().meterFilter(export(profile));
        return registry;
    }

    private static PrometheusMeterRegistry prometheusFor(MetricLevel profile) {
        PrometheusExport export = export(profile);
        var registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT, export, Clock.SYSTEM);
        registry.config().meterFilter(export);
        return registry;
    }
}
