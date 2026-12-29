package it.unimib.datai.nanofaas.controlplane.config;

import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionService;
import it.unimib.datai.nanofaas.controlplane.dispatch.EchoDispatcher;
import it.unimib.datai.nanofaas.metrics.MeterReadings;
import it.unimib.datai.nanofaas.metricsapi.MetricReading;
import it.unimib.datai.nanofaas.metricsapi.Series;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** What a module reads by name is what Prometheus would get under that name. */
@Import(EchoDispatcher.class)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "nanofaas.metrics.profile=soak",
                "management.prometheus.metrics.export.enabled=true",
                "nanofaas.registry.path=build/test-metric-readings-functions.json",
                "management.server.port=0"
        })
@AutoConfigureWebTestClient
class MetricReadingsTest {
    private static final Pattern LINE = Pattern.compile("(\\w+)(?:\\{(.*)})? (\\S+)");
    private static final Pattern LABEL = Pattern.compile("(\\w+)=\"([^\"]*)\"");

    @Autowired
    private WebTestClient client;
    @Autowired
    private FunctionService functions;
    @Autowired
    private PrometheusMeterRegistry prometheus;
    @Autowired
    private MeterReadings readings;

    @Test
    void theyAreTheOnesOfTheScrape() {
        call();
        Map<Series, Double> scraped = scrape();
        var names = scraped.keySet().stream().map(Series::name).collect(Collectors.toSet());

        var read = readings.read(names);

        assertThat(read.keySet()).containsExactlyInAnyOrderElementsOf(scraped.keySet());
        // What changes by itself, like the memory in use, is not the same in two scrapes.
        Map<Series, Double> after = scrape();
        var still = scraped.keySet().stream()
                .filter(series -> !series.name().matches("(jvm|process|system)_.*"))
                .filter(series -> scraped.get(series).equals(after.get(series))).toList();
        assertThat(still)
                .anyMatch(series -> "echo".equals(series.labels().get("function")))
                .anyMatch(series -> !series.labels().containsKey("function") && scraped.get(series) > 0)
                .allSatisfy(series -> assertThat(read.get(series).value()).isEqualTo(scraped.get(series)));
    }

    @Test
    void aFunctionRegisteredAgainIsAnotherVersion() {
        var names = Set.of("function_dispatch_total");
        call();
        MetricReading first = readings.now(names);
        assertThat(first.generation("echo")).isNotNull();
        assertThat(first.sum("function_dispatch_total", Map.of("function", "echo"))).isPresent();

        functions.remove("echo");
        assertThat(readings.now(names).generation("echo")).isNull();
        assertThat(readings.now(names).sum("function_dispatch_total", Map.of("function", "echo"))).isEmpty();

        call();
        var again = readings.now(names);
        assertThat(again.generation("echo")).isNotEqualTo(first.generation("echo"));
        assertThat(again.since(first, "echo").perSecond("function_dispatch_total")).isEmpty();
    }

    private void call() {
        functions.remove("echo");
        functions.register(new FunctionSpec("echo", "local", null, Map.of(), null, 1000, 1, 10, 0, null,
                ExecutionMode.EXTERNAL, null, null, null));
        client.post().uri("/v1/functions/echo:invoke").bodyValue(new InvocationRequest("payload", Map.of()))
                .exchange().expectStatus().isOk();
    }

    private Map<Series, Double> scrape() {
        var found = new HashMap<Series, Double>();
        // Nobody reads a bucket by name, and jvm_info has labels to show but nothing to measure.
        prometheus.scrape().lines()
                .filter(line -> !line.startsWith("#") && !line.contains("_bucket{") && !line.startsWith("jvm_info{"))
                .forEach(line -> {
                    var parts = LINE.matcher(line);
                    assertThat(parts.matches()).as(line).isTrue();
                    var labels = new HashMap<String, String>();
                    if (parts.group(2) != null) {
                        LABEL.matcher(parts.group(2)).results().forEach(label -> labels.put(label.group(1), label.group(2)));
                    }
                    found.put(new Series(parts.group(1), labels), Double.valueOf(parts.group(3)));
                });
        return found;
    }
}
