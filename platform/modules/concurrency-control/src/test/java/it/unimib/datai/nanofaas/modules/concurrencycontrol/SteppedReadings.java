package it.unimib.datai.nanofaas.modules.concurrencycontrol;

import io.micrometer.core.instrument.MeterRegistry;
import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.metrics.MeterReadings;
import it.unimib.datai.nanofaas.metricsapi.MetricReading;
import it.unimib.datai.nanofaas.metricsapi.MetricReadings;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** The real readings of the metrics a test records, each five seconds after the one before. */
final class SteppedReadings implements MetricReadings {
    private final MeterReadings readings;
    private final FunctionCapacityRegistry capacity;
    private long nanos;

    SteppedReadings(MeterRegistry registry, FunctionCapacityRegistry capacity) {
        this.readings = new MeterReadings(registry, Map::of);
        this.capacity = capacity;
    }

    @Override
    public MetricReading now(Set<String> names) {
        nanos += 5_000_000_000L;
        var samples = readings.read(names);
        var generations = new HashMap<String, Long>();
        samples.keySet().forEach(series -> {
            String function = series.labels().get("function");
            generations.put(function, capacity.activeGeneration(function).id());
        });
        return new MetricReading(nanos, generations, samples);
    }
}
