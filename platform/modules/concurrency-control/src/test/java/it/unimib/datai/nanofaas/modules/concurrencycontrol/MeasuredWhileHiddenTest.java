package it.unimib.datai.nanofaas.modules.concurrencycontrol;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import it.unimib.datai.nanofaas.controlplane.ControlPlaneApplication;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionService;
import it.unimib.datai.nanofaas.controlplaneapi.service.InvocationObservations;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Hiding a timer from Prometheus must not make the governor steer on zeros. */
@SpringBootTest(classes = ControlPlaneApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "management.metrics.enable.function_latency_ms=false",
                "nanofaas.registry.path=build/test-measured-while-hidden-functions.json"
        })
@AutoConfigureWebTestClient
class MeasuredWhileHiddenTest {
    @Autowired
    private WebTestClient client;
    @Autowired
    private FunctionService functions;
    @Autowired
    private InvocationObservations observations;
    @Autowired
    private PrometheusMeterRegistry registry;

    @Test
    void theGovernorStillSeesTheLatencyOfACall() throws Exception {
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
            client.post().uri("/v1/functions/hidden:invoke").contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("{\"input\": {}}").exchange().expectStatus().isOk();

            // the measures are recorded just after the response leaves
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                    assertThat(observations.snapshot("hidden").service().count()).isEqualTo(1));
            assertThat(registry.scrape()).contains("function_e2e_latency_ms_seconds_count")
                    .doesNotContain("function_latency_ms");
        } finally {
            function.stop(0);
        }
    }
}
