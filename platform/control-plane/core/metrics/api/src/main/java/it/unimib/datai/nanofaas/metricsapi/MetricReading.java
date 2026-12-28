package it.unimib.datai.nanofaas.metricsapi;

import java.util.HashMap;
import java.util.Map;
import java.util.OptionalDouble;

/** What some metrics said at one moment. What was not read is unknown, never zero. */
public final class MetricReading {
    /** The reading before the first one. */
    public static final MetricReading NONE = new MetricReading(0, Map.of(), Map.of());

    private static final double NANOS_PER_SECOND = 1e9;

    private final long nanos;
    private final Map<String, Long> generations;
    private final Map<Series, Sample> samples;
    /** The series of each function, added up under their name whatever other labels they have. */
    private final Map<String, Map<String, Sample>> functions = new HashMap<>();

    /**
     * @param nanos       when, on a clock that never goes back
     * @param generations the version of each registered function
     */
    public MetricReading(long nanos, Map<String, Long> generations, Map<Series, Sample> samples) {
        this.nanos = nanos;
        this.generations = Map.copyOf(generations);
        this.samples = Map.copyOf(samples);
        this.samples.forEach((series, sample) -> {
            String function = series.labels().get("function");
            if (function != null) {
                functions.computeIfAbsent(function, any -> new HashMap<>()).merge(series.name(), sample,
                        (a, b) -> new Sample(a.value() + b.value(), a.counter() && b.counter()));
            }
        });
    }

    /** The version of a function, null when it is not registered. */
    public Long generation(String function) {
        return generations.get(function);
    }

    /**
     * The series of this name with these labels, added up. Empty when there is none, or one is not a
     * measure: a gauge that fails is not a number, and the JVM says -1 for what it does not know.
     */
    public OptionalDouble sum(String name, Map<String, String> labels) {
        var values = samples.entrySet().stream()
                .filter(sample -> sample.getKey().name().equals(name)
                        && sample.getKey().labels().entrySet().containsAll(labels.entrySet()))
                .mapToDouble(sample -> sample.getValue().value()).toArray();
        double sum = 0;
        for (double value : values) {
            sum += value >= 0 ? value : Double.NaN;
        }
        return values.length > 0 && Double.isFinite(sum) ? OptionalDouble.of(sum) : OptionalDouble.empty();
    }

    private Sample sample(String function, String name) {
        return functions.getOrDefault(function, Map.of()).get(name);
    }

    /** What a function did between an earlier reading and this one. */
    public Interval since(MetricReading earlier, String function) {
        return new Interval(earlier, this, function);
    }

    /** Two versions of a function are never compared: everything between them is unknown. */
    public static final class Interval {
        private final MetricReading earlier;
        private final MetricReading later;
        private final String function;
        private final boolean comparable;

        private Interval(MetricReading earlier, MetricReading later, String function) {
            this.earlier = earlier;
            this.later = later;
            this.function = function;
            Long version = later.generation(function);
            this.comparable = version != null && version.equals(earlier.generation(function))
                    && later.nanos > earlier.nanos;
        }

        /** How much a counter grew in a second: zero when nothing happened. */
        public OptionalDouble perSecond(String counter) {
            var increase = increase(counter);
            return increase.isEmpty() ? increase
                    : OptionalDouble.of(increase.getAsDouble() * NANOS_PER_SECOND / (later.nanos - earlier.nanos));
        }

        /** How long what ended took on average, in the unit of the timer. Empty also when nothing ended. */
        public OptionalDouble mean(String timer) {
            var count = increase(timer + "_count");
            var sum = increase(timer + "_sum");
            return count.isEmpty() || sum.isEmpty() || count.getAsDouble() == 0
                    ? OptionalDouble.empty() : OptionalDouble.of(sum.getAsDouble() / count.getAsDouble());
        }

        private OptionalDouble increase(String counter) {
            return comparable ? Sample.increase(earlier.sample(function, counter), later.sample(function, counter))
                    : OptionalDouble.empty();
        }
    }
}
