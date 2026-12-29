package it.unimib.datai.nanofaas.modules.concurrencycontrol;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import it.unimib.datai.nanofaas.controlplane.ControlPlaneApplication;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionService;
import it.unimib.datai.nanofaas.metricsapi.MetricReading;
import it.unimib.datai.nanofaas.metricsapi.MetricReadings;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** What Prometheus is shown must not change what the governor steers on. */
class MeasuredWhileHiddenTest {

    @Nested
    @DirtiesContext
    @AutoConfigureWebTestClient
    @SpringBootTest(classes = ControlPlaneApplication.class,
            webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
            properties = {
                    "management.metrics.enable.function_latency_ms=false",
                    "nanofaas.registry.path=build/test-measured-while-hidden-functions.json"
            })
    class WithTheTimerHidden extends Calls {
        @Test
        void theGovernorStillSeesTheLatencyOfACall() throws Exception {
            theLatencyOfACallIsRead();
            assertThat(prometheus.getObject().scrape()).contains("function_e2e_latency_ms_seconds_count")
                    .doesNotContain("function_latency_ms");
        }
    }

    @Nested
    @DirtiesContext
    @AutoConfigureWebTestClient
    @SpringBootTest(classes = ControlPlaneApplication.class,
            webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
            properties = {
                    "management.prometheus.metrics.export.enabled=false",
                    "management.metrics.tags.region=eu",
                    "nanofaas.registry.path=build/test-measured-while-off-functions.json"
            })
    class WithoutPrometheusAndWithALabelOnEveryMetric extends Calls {
        @Test
        void theGovernorStillSeesTheLatencyOfACall() throws Exception {
            assertThat(prometheus.getIfAvailable()).isNull();
            theLatencyOfACallIsRead();
        }
    }

    @Nested
    @DirtiesContext
    @AutoConfigureWebTestClient
    @SpringBootTest(classes = ControlPlaneApplication.class,
            webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
            properties = {
                    "management.defaults.metrics.export.enabled=false",
                    "nanofaas.registry.path=build/test-measured-without-exports-functions.json"
            })
    class WithEveryExportOff extends Calls {
        @Test
        void theGovernorStillSeesTheLatencyOfACall() throws Exception {
            assertThat(prometheus.getIfAvailable()).isNull();
            theLatencyOfACallIsRead();
        }
    }

    abstract static class Calls {
        @Autowired
        private WebTestClient client;
        @Autowired
        private FunctionService functions;
        @Autowired
        private MetricReadings readings;
        @Autowired
        ObjectProvider<PrometheusMeterRegistry> prometheus;

        void theLatencyOfACallIsRead() throws Exception {
            HttpServer function = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            function.createContext("/", exchange -> {
                exchange.sendResponseHeaders(200, 2);
                exchange.getResponseBody().write("{}".getBytes());
                exchange.close();
            });
            function.start();
            try {
                functions.remove("hidden");
                client.post().uri("/v1/functions").contentType(MediaType.APPLICATION_JSON).bodyValue("""
                        {"name": "hidden", "image": "example/hidden:1", "executionMode": "EXTERNAL",
                         "endpointUrl": "http://127.0.0.1:%d/"}
                        """.formatted(function.getAddress().getPort())).exchange().expectStatus().isCreated();
                MetricReading before = readings.now(ConcurrencyGovernor.READS);
                client.post().uri("/v1/functions/hidden:invoke").contentType(MediaType.APPLICATION_JSON)
                        .bodyValue("{\"input\": {}}").exchange().expectStatus().isOk();

                // the measures are recorded just after the response leaves
                await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                    var interval = readings.now(ConcurrencyGovernor.READS).since(before, "hidden");
                    assertThat(LatencyInterval.of(interval, ConcurrencyGovernor.SERVICE).meanMs()).isPositive();
                    assertThat(LatencyInterval.of(interval, ConcurrencyGovernor.END_TO_END).perSecond()).isPositive();
                });
            } finally {
                function.stop(0);
            }
        }
    }
}
