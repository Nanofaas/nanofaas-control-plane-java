package it.unimib.datai.nanofaas.modules.p2pdiscovery;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import it.unimib.datai.nanofaas.metrics.MeterReadings;
import it.unimib.datai.nanofaas.metricsapi.MetricReading;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;
import static it.unimib.datai.nanofaas.modules.p2pdiscovery.NodeInformation.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NodeInformationCollectorTest {
    @Test void catalogChangesAndWorkloadUseRealSourcesWithoutExposingEnvironmentOrEndpoints() {
        var registered = new java.util.concurrent.CopyOnWriteArrayList<it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction>();
        var spec = new it.unimib.datai.nanofaas.common.model.FunctionSpec("fn", "example:latest", List.of(),
                java.util.Map.of("SECRET", "hidden"), null, 1000, 1, 1, 0, null,
                it.unimib.datai.nanofaas.common.model.ExecutionMode.EXTERNAL, null, null, null, null);
        var workloads = mock(it.unimib.datai.nanofaas.controlplaneapi.capacity.WorkloadMetricsSource.class);
        when(workloads.queueDepth("fn")).thenReturn(7);
        when(workloads.inFlight("fn")).thenReturn(2);
        when(workloads.effectiveConcurrency("fn")).thenReturn(3);
        when(workloads.dispatchableBacklog("fn")).thenReturn(5);
        var c = new NodeInformationCollector(() -> registered, workloads, null, names -> MetricReading.NONE,
                Clock.systemUTC(), () -> new NodeInformationCollector.EnvironmentMemory(-1, -1));
        registered.add(it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction.nonManaged(spec));
        assertThat(c.collectFunctions().data()).containsExactly(new FunctionInfo("fn", "EXTERNAL", "example:latest", null));
        assertThat(c.collectResources().data().functions()).containsExactly(new FunctionLoad("fn", 7, 2, 3, 5));
        registered.clear();
        assertThat(c.collectFunctions().data()).isEmpty();
        assertThat(c.collectResources().data().functions()).isEmpty();
    }

    @Test void missingSourcesAreNotEmptySuccesses() {
        var c = new NodeInformationCollector(null, null, null, names -> MetricReading.NONE, Clock.systemUTC(),
                () -> new NodeInformationCollector.EnvironmentMemory(100, 25));
        assertThat(c.collectImages(Duration.ofSeconds(2)).reasonCode()).isEqualTo("NO_PROVIDER");
        assertThat(c.collectFunctions().status()).isEqualTo(Status.UNAVAILABLE);
        assertThat(c.collectResources().data().environmentMemoryUsedBytes()).isEqualTo(75);
        assertThat(c.collectResources().status()).isEqualTo(Status.PARTIAL);
    }

    @Test void actualZerosArePreservedAndUnsupportedGaugesRemainNull() {
        var meters = new SimpleMeterRegistry();
        Gauge.builder("system.cpu.usage", () -> 0).register(meters);
        Gauge.builder("process.cpu.usage", () -> Double.NaN).register(meters);
        var c = new NodeInformationCollector(List::of, null, null, new MeterReadings(meters, Map::of), Clock.systemUTC(),
                () -> new NodeInformationCollector.EnvironmentMemory(100, 100));
        assertThat(c.collectFunctions().status()).isEqualTo(Status.AVAILABLE);
        assertThat(c.collectFunctions().data()).isEmpty();
        ResourceInfo r = c.collectResources().data();
        assertThat(r.environmentCpuRatio()).isZero();
        assertThat(r.environmentMemoryUsedBytes()).isZero();
        assertThat(r.processCpuRatio()).isNull();
        assertThat(r.jvmHeapUsedBytes()).isNull();
    }

    @Test void theHeapIsTheSumOfItsPools() {
        var meters = new SimpleMeterRegistry();
        memory(meters, "jvm.memory.used", "heap", "eden", 3);
        memory(meters, "jvm.memory.used", "heap", "old", 4);
        memory(meters, "jvm.memory.used", "nonheap", "metaspace", 90);
        memory(meters, "jvm.memory.max", "heap", "old", 100);
        Gauge.builder("process.cpu.usage", () -> 0.25).register(meters);
        ResourceInfo r = resources(meters);
        assertThat(r.jvmHeapUsedBytes()).isEqualTo(7);
        assertThat(r.jvmHeapMaxBytes()).isEqualTo(100);
        assertThat(r.processCpuRatio()).isEqualTo(0.25);
    }

    @Test void whatIsNotAMeasureIsAbsentAndNotZero() {
        var meters = new SimpleMeterRegistry();
        Gauge.builder("system.cpu.usage", () -> 1.5).register(meters);
        Gauge.builder("process.cpu.usage", () -> -1).register(meters);
        memory(meters, "jvm.memory.max", "heap", "eden", -1);
        memory(meters, "jvm.memory.max", "heap", "old", 100);
        ResourceInfo r = resources(meters);
        assertThat(r.environmentCpuRatio()).isNull();
        assertThat(r.processCpuRatio()).isNull();
        assertThat(r.jvmHeapMaxBytes()).isNull();
    }

    private static void memory(SimpleMeterRegistry meters, String name, String area, String pool, double bytes) {
        Gauge.builder(name, () -> bytes).baseUnit("bytes").tag("area", area).tag("id", pool).register(meters);
    }

    private static ResourceInfo resources(SimpleMeterRegistry meters) {
        return new NodeInformationCollector(null, null, null, new MeterReadings(meters, Map::of), Clock.systemUTC(),
                () -> new NodeInformationCollector.EnvironmentMemory(100, 25)).collectResources().data();
    }
}
