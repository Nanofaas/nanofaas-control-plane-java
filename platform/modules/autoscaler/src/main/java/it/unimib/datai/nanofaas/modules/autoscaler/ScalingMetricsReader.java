package it.unimib.datai.nanofaas.modules.autoscaler;

import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.ScalingMetric;
import it.unimib.datai.nanofaas.controlplaneapi.capacity.WorkloadMetricsSource;
import it.unimib.datai.nanofaas.metricsapi.MetricReading;
import it.unimib.datai.nanofaas.metricsapi.MetricReadings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.OptionalDouble;
import java.util.Set;

public class ScalingMetricsReader {
    private static final Logger log = LoggerFactory.getLogger(ScalingMetricsReader.class);

    private static final String DISPATCHED = "function_dispatch_total";
    static final Set<String> READS = Set.of(DISPATCHED);

    private final WorkloadMetricsSource scalingMetricsSource;
    private final MetricReadings readings;
    private MetricReading earlier = MetricReading.NONE;
    private MetricReading latest = MetricReading.NONE;

    public ScalingMetricsReader(WorkloadMetricsSource scalingMetricsSource, MetricReadings readings) {
        this.scalingMetricsSource = scalingMetricsSource;
        this.readings = readings;
    }

    /** Once at the start of a cycle: a rate is what changed since the previous one. */
    void refresh() {
        earlier = latest;
        latest = readings.now(READS);
    }

    /** Empty when nobody knows, as in the first cycle, or the first one of another version of the function. */
    public OptionalDouble readMetric(String functionName, ScalingMetric metric) {
        return switch (metric.type()) {
            case "queue_depth" -> OptionalDouble.of(scalingMetricsSource.queueDepth(functionName));
            case "in_flight" -> OptionalDouble.of(scalingMetricsSource.inFlight(functionName));
            case "rps" -> latest.since(earlier, functionName).perSecond(DISPATCHED);
            default -> {
                log.warn("Unknown metric type '{}' for function {}, returning 0", metric.type(), functionName);
                yield OptionalDouble.of(0);
            }
        };
    }

    /** Whether nobody knows the request rate that this function scales on. */
    boolean isUnknown(FunctionSpec spec) {
        List<ScalingMetric> metrics = spec.scalingConfig().metrics();
        return metrics != null && metrics.stream()
                .anyMatch(metric -> "rps".equals(metric.type()) && readMetric(spec.name(), metric).isEmpty());
    }

    public boolean hasPendingWork(String functionName) {
        return scalingMetricsSource.queueDepth(functionName) > 0
                || scalingMetricsSource.inFlight(functionName) > 0;
    }
}
