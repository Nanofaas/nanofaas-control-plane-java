package it.unimib.datai.nanofaas.modules.autoscaler;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import it.unimib.datai.nanofaas.common.model.ScalingMetric;
import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.controlplane.service.Metrics;
import it.unimib.datai.nanofaas.controlplaneapi.capacity.WorkloadMetricsSource;
import it.unimib.datai.nanofaas.metrics.MeterReadings;
import it.unimib.datai.nanofaas.metricsapi.MetricReading;
import it.unimib.datai.nanofaas.metricsapi.Sample;
import it.unimib.datai.nanofaas.metricsapi.Series;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigureAfter;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.OptionalDouble;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ScalingMetricsReaderTest {
    private static final long SECOND = 1_000_000_000L;

    @Test
    void configurationRunsAfterEitherQueueProvider() {
        assertThat(AutoscalerConfiguration.class.getAnnotation(AutoConfigureAfter.class).name())
                .containsExactlyInAnyOrder(
                        "it.unimib.datai.nanofaas.modules.asyncqueue.AsyncQueueConfiguration",
                        "it.unimib.datai.nanofaas.modules.syncqueue.SyncQueueConfiguration"
                );
    }

    @Mock
    private WorkloadMetricsSource scalingMetricsSource;

    private final Deque<MetricReading> readings = new ArrayDeque<>();
    private ScalingMetricsReader reader;

    @BeforeEach
    void setUp() {
        reader = new ScalingMetricsReader(scalingMetricsSource, names -> readings.removeFirst());
    }

    @Test
    void pendingWorkIncludesBothQueuedAndExecutingRequests() {
        assertThat(reader.hasPendingWork("echo")).isFalse();
        when(scalingMetricsSource.queueDepth("echo")).thenReturn(1);
        assertThat(reader.hasPendingWork("echo")).isTrue();
        when(scalingMetricsSource.queueDepth("echo")).thenReturn(0);
        when(scalingMetricsSource.inFlight("echo")).thenReturn(1);
        assertThat(reader.hasPendingWork("echo")).isTrue();
        when(scalingMetricsSource.inFlight("echo")).thenReturn(0);
        assertThat(reader.hasPendingWork("echo")).isFalse();
    }

    @Test
    void readMetricQueueDepth() {
        when(scalingMetricsSource.queueDepth("echo")).thenReturn(7);

        assertThat(reader.readMetric("echo", new ScalingMetric("queue_depth", "5", null))).hasValue(7.0);
    }

    @Test
    void readMetricQueueDepthReturnsZeroWhenQueueNotFound() {
        when(scalingMetricsSource.queueDepth("echo")).thenReturn(0);

        assertThat(reader.readMetric("echo", new ScalingMetric("queue_depth", "5", null))).hasValue(0.0);
    }

    @Test
    void readMetricInFlight() {
        when(scalingMetricsSource.inFlight("echo")).thenReturn(3);

        assertThat(reader.readMetric("echo", new ScalingMetric("in_flight", "4", null))).hasValue(3.0);
    }

    /** Nobody will ever measure it: unknown would keep the replicas up for good. */
    @Test
    void readMetricUnknownTypeReturnsZero() {
        assertThat(reader.readMetric("echo", new ScalingMetric("unknown_metric", "10", null))).hasValue(0.0);
    }

    @Test
    void theRateIsWhatWasDispatchedSinceThePreviousCycle() {
        readings.add(dispatched(5, 1L, 300));
        readings.add(dispatched(10, 1L, 310));
        readings.add(dispatched(15, 1L, 310));

        reader.refresh();
        assertThat(rps()).as("the first cycle has nothing to compare with").isEmpty();
        reader.refresh();
        assertThat(rps()).hasValue(2);
        assertThat(rps()).as("as often as it is asked in one cycle").hasValue(2);
        reader.refresh();
        assertThat(rps()).hasValue(0);
    }

    @Test
    void theRateOfAnotherVersionOfTheFunctionIsNotKnownYet() {
        readings.add(dispatched(5, 1L, 1));
        readings.add(dispatched(10, 2L, 9));
        readings.add(dispatched(15, 2L, 19));
        readings.add(new MetricReading(20 * SECOND, Map.of(), Map.of()));

        reader.refresh();
        reader.refresh();
        assertThat(rps()).isEmpty();
        reader.refresh();
        assertThat(rps()).hasValue(2);
        reader.refresh();
        assertThat(rps()).as("removed").isEmpty();
    }

    @Test
    void theRateIsTheOneOfWhatTheControlPlaneRecords() {
        var registry = new SimpleMeterRegistry();
        var metrics = new Metrics(registry, new FunctionCapacityRegistry());
        reader = new ScalingMetricsReader(scalingMetricsSource, new MeterReadings(registry, () -> Map.of("echo", 1L)));
        metrics.registerFunction("echo");
        metrics.dispatch("echo");

        long start = System.nanoTime();
        reader.refresh();
        long read = System.nanoTime();
        for (int i = 0; i < 10; i++) {
            metrics.dispatch("echo");
        }
        long dispatched = System.nanoTime();
        reader.refresh();
        long end = System.nanoTime();

        assertThat(rps().orElseThrow())
                .isBetween(10.0 * SECOND / (end - start), 10.0 * SECOND / (dispatched - read));
    }

    private OptionalDouble rps() {
        return reader.readMetric("echo", new ScalingMetric("rps", "1", null));
    }

    private static MetricReading dispatched(int second, long version, double total) {
        return new MetricReading(second * SECOND, Map.of("echo", version), Map.of(
                new Series("function_dispatch_total", Map.of("function", "echo")), new Sample(total, true)));
    }
}
