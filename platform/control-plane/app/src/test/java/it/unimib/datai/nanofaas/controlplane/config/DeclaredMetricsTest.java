package it.unimib.datai.nanofaas.controlplane.config;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.controlplane.dispatch.EchoDispatcher;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionService;
import it.unimib.datai.nanofaas.metrics.MeterReadings;
import it.unimib.datai.nanofaas.metrics.MetricSelection;
import it.unimib.datai.nanofaas.metricsapi.MetricLevel;
import it.unimib.datai.nanofaas.metricsapi.MetricProducer;
import it.unimib.datai.nanofaas.metricsapi.MetricReader;
import it.unimib.datai.nanofaas.metricsapi.Series;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** Runs with whichever modules the build selected, so it covers theirs too. */
@Import(EchoDispatcher.class)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "nanofaas.metrics.profile=soak",
                "nanofaas.registry.path=build/test-declared-metrics-functions.json",
                "management.server.port=0"
        })
@AutoConfigureWebTestClient
class DeclaredMetricsTest {
    @Autowired
    private WebTestClient client;
    @Autowired
    private FunctionService functions;
    @Autowired
    private MeterRegistry registry;
    @Autowired
    private MeterReadings readings;
    @Autowired(required = false)
    private List<MetricProducer> producers = List.of();
    @Autowired(required = false)
    private List<MetricReader> readers = List.of();

    @BeforeEach
    void callAFunction() {
        functions.remove("echo");
        functions.register(new FunctionSpec("echo", "local", null, Map.of(), null, 1000, 1, 10, 0, null,
                ExecutionMode.EXTERNAL, null, null, null));
        client.post().uri("/v1/functions/echo:invoke").bodyValue(new InvocationRequest("payload", Map.of()))
                .exchange().expectStatus().isOk();
    }

    @Test
    void everyMetricDeclaresItsLevelWhereItIsPublished() {
        MetricSelection selection = selection(MetricLevel.BASIC);

        Set<String> undeclared = registry.getMeters().stream()
                .map(Meter::getId)
                .filter(id -> !selection.declared(id.getName(), perFunction(id)))
                .map(Meter.Id::toString)
                .collect(Collectors.toCollection(TreeSet::new));

        assertThat(undeclared)
                .as("metrics without a level: declare them in a MetricProducer next to their registration")
                .isEmpty();
    }

    @Test
    void everyMetricAModuleReadsExists() {
        Set<String> asked = readers.stream().flatMap(reader -> reader.current().stream()).collect(Collectors.toSet());

        assertThat(readings.read(asked).keySet().stream().map(Series::name).collect(Collectors.toSet())).isEqualTo(asked);
    }

    /** The HPA rules of the platform chart read these from Prometheus: hide one and scaling stops. */
    @Test
    void whatTheHpaReadsIsInEveryProfile() {
        MetricSelection basic = selection(MetricLevel.BASIC);

        assertThat(List.of("function_dispatch_total", "function_inFlight", "function_queue_depth"))
                .allMatch(name -> !registered(name) || basic.shown(name, true));
        assertThat(basic.shown("function_dispatch_total", true)).isTrue();
    }

    private static boolean perFunction(Meter.Id id) {
        String function = id.getTag("function");
        return function != null && !function.isEmpty();
    }

    private boolean registered(String name) {
        return registry.find(name).meter() != null;
    }

    private MetricSelection selection(MetricLevel profile) {
        return new MetricSelection(profile, Map.of(), producers);
    }
}
