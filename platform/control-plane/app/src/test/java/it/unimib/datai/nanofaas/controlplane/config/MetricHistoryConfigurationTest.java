package it.unimib.datai.nanofaas.controlplane.config;

import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.controlplane.dispatch.EchoDispatcher;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionService;
import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;
import it.unimib.datai.nanofaas.deploymentproviderapi.ManagedDeploymentProvider;
import it.unimib.datai.nanofaas.metrics.FunctionUsageProducer;
import it.unimib.datai.nanofaas.metrics.MetricHistory;
import it.unimib.datai.nanofaas.metrics.MetricSampler;
import it.unimib.datai.nanofaas.metrics.MetricSelection;
import it.unimib.datai.nanofaas.metricsapi.MetricLevel;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MetricHistoryConfigurationTest {

    @Nested
    @Import(EchoDispatcher.class)
    @DirtiesContext
    @SpringBootTest(
            webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
            properties = {
                    // function_queue_wait_ms belongs to the advanced profile.
                    "nanofaas.metrics.keep=function_success_total,function_queue_wait_ms_seconds_count",
                    "nanofaas.registry.path=build/test-metric-history-functions.json",
                    "management.server.port=0"
            })
    @AutoConfigureWebTestClient
    class WithAMetricToKeep {
        @Autowired
        private WebTestClient client;
        @Autowired
        private FunctionService functions;
        @Autowired
        private MetricHistory history;
        @Autowired
        private MetricSampler sampler;

        @Test
        void itsReadingsAreKeptWithTheVersionOfTheFunction() {
            functions.remove("echo");
            functions.register(new FunctionSpec("echo", "local", null, Map.of(), null, 1000, 1, 10, 0, null,
                    ExecutionMode.EXTERNAL, null, null, null));
            client.post().uri("/v1/functions/echo:invoke").bodyValue(new InvocationRequest("payload", Map.of()))
                    .exchange().expectStatus().isOk();

            await().atMost(Duration.ofSeconds(20)).ignoreException(NoSuchElementException.class).untilAsserted(() -> {
                var rows = history.rows(List.of("function_success_total", "function_queue_wait_ms_seconds_count"),
                        Map.of("function", "echo"), MetricHistory.KEPT, MetricHistory.TICK);
                assertThat(rows).isNotEmpty();
                assertThat(rows.getLast().values()).doesNotContainNull();
                assertThat(rows.getLast().generation()).isPositive();
            });
            assertThat(threads(sampler)).isEqualTo(1);
        }
    }

    @Nested
    @DirtiesContext
    @SpringBootTest(properties = {
            "nanofaas.registry.path=build/test-no-metric-history-functions.json", "management.server.port=0"})
    class WithNothingToKeep {
        @Autowired
        private MetricSampler sampler;

        @Test
        void nothingRuns() {
            assertThat(threads(sampler)).isZero();
        }
    }

    /** Each reading costs a call to the backend, and the advanced profile shows it to Prometheus only. */
    @Nested
    @Import(Backend.class)
    @DirtiesContext
    @SpringBootTest(properties = {
            "nanofaas.metrics.profile=advanced", "management.prometheus.metrics.export.enabled=true",
            "nanofaas.registry.path=build/test-seen-usage-functions.json", "management.server.port=0"})
    class WithUsagePrometheusSees {
        @Autowired
        private MetricSampler sampler;

        @Test
        void functionsAreMeasured() {
            assertThat(threads(sampler)).isEqualTo(1);
        }
    }

    @Nested
    @Import(Backend.class)
    @DirtiesContext
    @SpringBootTest(properties = {
            "nanofaas.metrics.profile=advanced", "management.prometheus.metrics.export.enabled=true",
            "management.endpoints.web.exposure.include=health",
            "nanofaas.registry.path=build/test-unseen-usage-functions.json", "management.server.port=0"})
    class WithoutThePrometheusEndpoint {
        @Autowired
        private MetricSampler sampler;

        @Test
        void functionsAreNotMeasured() {
            assertThat(threads(sampler)).isZero();
        }
    }

    @TestConfiguration
    static class Backend {
        @Bean
        ManagedDeploymentProvider backend() {
            var provider = mock(ManagedDeploymentProvider.class);
            when(provider.backendId()).thenReturn("backend");
            return provider;
        }
    }

    @Test
    void whatChangesHowAFunctionPerformsIsAnotherConfiguration() {
        var generations = new FunctionCapacityRegistry();
        generations.register("f", 4);
        var before = configuration(generations, spec("image:1", 4, 1000));
        assertThat(configuration(generations, spec("image:1", 4, 9000))).isEqualTo(before);
        assertThat(configuration(generations, spec("image:2", 4, 1000))).isNotEqualTo(before);
        assertThat(configuration(generations, spec("image:1", 8, 1000))).isNotEqualTo(before);
    }

    private static MetricHistory.Configuration configuration(FunctionCapacityRegistry generations, FunctionSpec spec) {
        return MetricHistoryConfiguration.configurations(() -> List.of(RegisteredFunction.nonManaged(spec)), generations)
                .get("f");
    }

    private static FunctionSpec spec(String image, int concurrency, int timeoutMs) {
        return new FunctionSpec("f", image, null, Map.of(), null, timeoutMs, concurrency, 10, 0, "http://f",
                ExecutionMode.EXTERNAL, null, null, null);
    }

    @ParameterizedTest
    @CsvSource({
            "BASIC,    true,  '',                         '',                         false",
            "ADVANCED, true,  '',                         '',                         true",
            "ADVANCED, false, '',                         '',                         false",
            "ADVANCED, false, function_cpu_seconds_total, '',                         true",
            "BASIC,    true,  function_success_total,     '',                         false",
            "BASIC,    true,  function_cpu_seconds_total, '',                         true",
            "BASIC,    true,  '',                         function_replicas_measured, true"})
    void functionsAreMeasuredOnlyForAReader(MetricLevel profile, boolean exposed, String keep, String shown,
                                            boolean measured) {
        Map<String, Boolean> enable = shown.isEmpty() ? Map.of() : Map.of(shown, true);
        var selection = new MetricSelection(profile, enable, List.of(FunctionUsageProducer.declarations()), List.of());
        assertThat(MetricHistoryConfiguration.usageHasReaders(selection, exposed, Set.of(keep))).isEqualTo(measured);
    }

    @Test
    void hidingAllSixMetricsStopsTheReadings() {
        var hidden = FunctionUsageProducer.NAMES.stream().collect(Collectors.toMap(name -> name, _ -> false));
        var selection = new MetricSelection(MetricLevel.SOAK, hidden, List.of(FunctionUsageProducer.declarations()), List.of());
        assertThat(MetricHistoryConfiguration.usageHasReaders(selection, true, Set.of())).isFalse();
    }

    private static int threads(MetricSampler sampler) {
        return ((ThreadPoolExecutor) ReflectionTestUtils.getField(sampler, "timer")).getPoolSize();
    }
}
