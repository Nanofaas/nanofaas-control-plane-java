package it.unimib.datai.nanofaas.controlplane.config;

import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.controlplane.dispatch.EchoDispatcher;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionService;
import it.unimib.datai.nanofaas.metrics.MetricHistory;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Each case closes its context, so a thread of one is never seen by the other. */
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
            assertThat(threads()).isTrue();
        }
    }

    @Nested
    @DirtiesContext
    @SpringBootTest(properties = {
            "nanofaas.registry.path=build/test-no-metric-history-functions.json", "management.server.port=0"})
    class WithNothingToKeep {
        @Test
        void nothingRuns() {
            assertThat(threads()).isFalse();
        }
    }

    private static boolean threads() {
        return Thread.getAllStackTraces().keySet().stream()
                .anyMatch(thread -> thread.getName().equals(MetricHistoryConfiguration.THREAD));
    }
}
