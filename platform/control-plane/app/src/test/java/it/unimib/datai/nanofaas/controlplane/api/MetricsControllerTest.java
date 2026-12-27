package it.unimib.datai.nanofaas.controlplane.api;

import it.unimib.datai.nanofaas.controlplane.config.MetricHistoryProperties;
import it.unimib.datai.nanofaas.controlplane.service.RateLimiter;
import it.unimib.datai.nanofaas.metrics.MetricHistory;
import it.unimib.datai.nanofaas.metrics.MetricHistory.Configuration;
import it.unimib.datai.nanofaas.metrics.MetricHistory.Sample;
import it.unimib.datai.nanofaas.metrics.MetricHistory.Series;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.webflux.test.autoconfigure.WebFluxTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@WebFluxTest(controllers = MetricsController.class,
        properties = "nanofaas.metrics.keep=function_success_total,function_dispatch_total,queue_depth,function_cpu_seconds_total")
@Import({GlobalExceptionHandler.class, RateLimiter.class, MetricHistory.class})
@EnableConfigurationProperties(MetricHistoryProperties.class)
class MetricsControllerTest {
    private static final long T = Instant.parse("2026-12-27T14:05:00Z").getEpochSecond() / 5;

    @Autowired
    private WebTestClient client;
    @Autowired
    private MetricHistory history;

    @Test
    void rowsOfOneFunction() {
        fill();
        client.get().uri("/v1/metrics?name=function_success_total&name=queue_depth&function=word-stats"
                        + "&period=10m&step=15s").exchange()
                .expectStatus().isOk().expectBody().json("""
                        {"labels": {"function": "word-stats"},
                         "names": ["function_success_total", "queue_depth"],
                         "rows": [
                           {"from": "2026-12-27T14:05:00Z", "to": "2026-12-27T14:05:15Z", "generation": 7,
                            "configurationChanged": false, "values": [178.0, null]},
                           {"from": "2026-12-27T14:05:15Z", "to": "2026-12-27T14:05:30Z", "generation": 7,
                            "configurationChanged": true, "values": [181.0, null]}]}
                        """, JsonCompareMode.STRICT);
    }

    @Test
    void aMetricOfNoFunctionHasNoGeneration() {
        fill();
        client.get().uri("/v1/metrics?name=queue_depth&period=15s").exchange()
                .expectStatus().isOk().expectBody().json("""
                        {"labels": {}, "names": ["queue_depth"], "rows": [
                           {"from": "2026-12-27T14:05:15Z", "to": "2026-12-27T14:05:30Z",
                            "configurationChanged": false, "values": [6.0]}]}
                        """, JsonCompareMode.STRICT);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "function=f                                          | name",
            "name                                                | name",
            "name=function_success_total&name=other_total        | nanofaas.metrics.keep",
            "name=function_success_total&step=7s                 | step",
            "name=function_success_total&step=0s                 | step",
            "name=function_success_total&step=1h                 | step",
            "name=function_success_total&step=99999999999999s    | step",
            "name=function_cpu_seconds_total&step=5s             | 15s",
            "name=function_success_total&step=5s&step=10s        | step",
            "name=function_success_total&period=11m              | period",
            "name=function_success_total&period=10s              | period",
            "name=function_success_total&function=a&function=b   | function",
            "name=function_dispatch_total&function=word-stats    | path"})
    void aRequestThatCannotBeAnsweredSaysWhy(String query, String reason) {
        fill();
        client.get().uri("/v1/metrics?" + query).exchange().expectStatus().isBadRequest().expectBody()
                .jsonPath("$.error").isEqualTo("BAD_REQUEST")
                .jsonPath("$.message").<String>value(message -> assertThat(message).contains(reason));
    }

    @Test
    void moreThanTwentyNamesAreRefused() {
        client.get().uri("/v1/metrics?" + "name=queue_depth&".repeat(21)).exchange().expectStatus().isBadRequest();
    }

    @Test
    void labelsNoSeriesHasAreNotFound() {
        fill();
        client.get().uri("/v1/metrics?name=function_success_total&function=nobody").exchange()
                .expectStatus().isNotFound().expectBody().jsonPath("$.error").isEqualTo("NOT_FOUND");
    }

    /** The history ignores a tick it already has, so every test may call this. */
    private void fill() {
        for (int i = 0; i <= 6; i++) {
            var samples = new HashMap<Series, Sample>();
            samples.put(series("function_success_total"), new Sample(i < 4 ? 100 + i * 178 / 3.0 : 278 + (i - 3) * 181 / 3.0, true));
            samples.put(new Series("queue_depth", Map.of("function", "")), new Sample(i, false));
            for (String path : new String[]{"sync", "async"}) {
                samples.put(new Series("function_dispatch_total", Map.of("function", "word-stats", "path", path)),
                        new Sample(i, true));
            }
            var limits = new Configuration(7, i < 5 ? BigDecimal.ONE : BigDecimal.TWO, 512, "image:1");
            history.record(T + i, samples, Map.of("word-stats", limits));
        }
    }

    private static Series series(String name) {
        return new Series(name, Map.of("function", "word-stats"));
    }
}
