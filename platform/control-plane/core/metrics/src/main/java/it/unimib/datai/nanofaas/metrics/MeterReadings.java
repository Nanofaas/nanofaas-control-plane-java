package it.unimib.datai.nanofaas.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.FunctionTimer;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.LongTaskTimer;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.TimeGauge;
import io.micrometer.core.instrument.Timer;
import io.micrometer.prometheusmetrics.PrometheusNamingConvention;
import it.unimib.datai.nanofaas.metricsapi.MetricReading;
import it.unimib.datai.nanofaas.metricsapi.MetricReadings;
import it.unimib.datai.nanofaas.metricsapi.Sample;
import it.unimib.datai.nanofaas.metricsapi.Series;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;

/**
 * Reads metrics from the registry they are recorded in, not from what is exported: a decision does
 * not change when Prometheus is shown less, or nothing.
 */
public final class MeterReadings implements MetricReadings {
    /** What a name Prometheus gets may add to the family it belongs to. */
    static final Set<String> SUFFIXES = Set.of("", "_total", "_count", "_sum", "_max", "_seconds");

    private static final TimeUnit UNIT = TimeUnit.SECONDS;

    private record Family(String name, Meter.Type type, String unit) { }

    private final Supplier<List<Meter>> meters;
    private final Supplier<Map<String, Long>> generations;
    private final PrometheusNamingConvention naming = new PrometheusNamingConvention();
    /** A few names, each recorded for every function. */
    private final Map<Family, String> families = new ConcurrentHashMap<>();

    /**
     * @param generations the version of each registered function
     */
    public MeterReadings(MeterRegistry registry, Supplier<Map<String, Long>> generations) {
        this.meters = registry::getMeters;
        this.generations = generations;
    }

    @Override
    public MetricReading now(Set<String> names) {
        var versions = new HashMap<>(generations.get());
        long nanos = System.nanoTime();
        var samples = read(names);
        // Of a function registered again meanwhile, nobody knows which version was read.
        versions.entrySet().retainAll(generations.get().entrySet());
        return new MetricReading(nanos, versions, samples);
    }

    /** The current value of these metrics. The others are not even evaluated. */
    public Map<Series, Sample> read(Set<String> names) {
        var asked = new HashSet<String>();
        for (String name : names) {
            SUFFIXES.stream().filter(name::endsWith)
                    .forEach(suffix -> asked.add(name.substring(0, name.length() - suffix.length())));
        }
        var found = new Found(names);
        for (Meter meter : meters.get()) {
            Meter.Id id = meter.getId();
            String family = families.computeIfAbsent(new Family(id.getName(), id.getType(), id.getBaseUnit()),
                    it -> naming.name(it.name(), it.type(), it.unit()));
            if (asked.contains(family)) {
                read(meter, family, found);
            }
        }
        return found.samples;
    }

    private void read(Meter meter, String family, Found found) {
        found.id = meter.getId();
        switch (meter) {
            case Counter counter -> found.add(family + "_total", true, counter::count);
            case FunctionCounter counter -> found.add(family + "_total", true, counter::count);
            case Timer timer -> {
                found.add(family + "_count", true, timer::count);
                found.add(family + "_sum", true, () -> timer.totalTime(UNIT));
                found.add(family + "_max", false, () -> timer.max(UNIT));
            }
            case FunctionTimer timer -> {
                found.add(family + "_count", true, timer::count);
                found.add(family + "_sum", true, () -> timer.totalTime(UNIT));
            }
            case DistributionSummary summary -> {
                found.add(family + "_count", true, summary::count);
                found.add(family + "_sum", true, summary::totalAmount);
                found.add(family + "_max", false, summary::max);
            }
            // These count the tasks running now, so they also go down.
            case LongTaskTimer tasks -> {
                found.add(family + "_count", false, tasks::activeTasks);
                found.add(family + "_sum", false, () -> tasks.duration(UNIT));
                found.add(family + "_max", false, () -> tasks.max(UNIT));
            }
            case TimeGauge gauge -> found.add(family, false, () -> gauge.value(UNIT));
            case Gauge gauge -> found.add(family, false, gauge::value);
            default -> {
                // The control plane has no meter of another kind.
            }
        }
    }

    private final class Found {
        private final Set<String> names;
        private final Map<Series, Sample> samples = new HashMap<>();
        private Meter.Id id;

        private Found(Set<String> names) {
            this.names = names;
        }

        private void add(String name, boolean counter, DoubleSupplier value) {
            if (names.contains(name)) {
                var labels = new HashMap<String, String>();
                id.getConventionTags(naming).forEach(tag -> labels.put(tag.getKey(), tag.getValue()));
                samples.put(new Series(name, labels), new Sample(value.getAsDouble(), counter));
            }
        }
    }
}
