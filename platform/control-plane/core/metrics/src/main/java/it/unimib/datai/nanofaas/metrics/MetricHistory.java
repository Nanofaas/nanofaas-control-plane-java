package it.unimib.datai.nanofaas.metrics;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The last ten minutes of the metrics someone asked to keep, one reading every five seconds.
 *
 * <p>A tick is a multiple of {@link #TICK} since the epoch. What was not read is unknown, never
 * zero, and two versions of a function are never compared.</p>
 */
public final class MetricHistory {
    public static final Duration TICK = Duration.ofSeconds(5);
    public static final Duration USAGE_TICK = Duration.ofSeconds(15);
    public static final Duration KEPT = Duration.ofMinutes(10);
    /** A reading later than this belongs to no tick: a row of 15 seconds would be wrong by more than 5%. */
    static final Duration LATE = Duration.ofMillis(750);

    private static final Logger log = LoggerFactory.getLogger(MetricHistory.class);
    private static final String FUNCTION = "function";
    private static final int MAX_SERIES = 5000;
    private static final int KEPT_TICKS = ticks(KEPT);
    /** Rows start on multiples of their step, so the oldest one can begin a whole step earlier. */
    private static final int SLOTS = 2 * KEPT_TICKS;

    /** One time series, under the name Prometheus is given. An empty label is no label. */
    public record Series(String name, Map<String, String> labels) {
        public Series {
            labels = Map.copyOf(withoutEmpty(labels));
        }
    }

    public record Sample(double value, boolean counter) { }

    /**
     * What makes two readings of the same function comparable.
     *
     * @param settings anything else that changes how it performs, such as its image; only compared
     */
    public record Configuration(long generation, BigDecimal cpuLimit, Integer memoryLimitMiB, Object settings) {
        public Configuration {
            cpuLimit = cpuLimit == null ? null : cpuLimit.stripTrailingZeros();
        }
    }

    /**
     * What happened between two readings.
     *
     * @param generation the version of the function, null for a metric of no function
     * @param values     one for each name: the increase of a counter, the last reading of any other
     *                   metric, null when unknown
     */
    public record Row(Instant from, Instant to, Long generation, boolean configurationChanged, List<Double> values) {
        public Row {
            values = Collections.unmodifiableList(values);
        }
    }

    private static final class Readings {
        private final double[] values = new double[SLOTS];
        private boolean counter;
        private long written;

        private Readings() {
            Arrays.fill(values, Double.NaN);
        }
    }

    private final Map<String, Map<Map<String, String>, Readings>> byName = new HashMap<>();
    private final long[] ticks = new long[SLOTS];
    private final List<Map<String, Configuration>> functions = new ArrayList<>(Collections.nCopies(SLOTS, Map.of()));
    private long first = -1;
    private long last = -1;
    private int size;
    private boolean full;

    /**
     * Ticks only grow: one that is not after the last is ignored, so the past never changes. Only a
     * clock set back beyond the whole history starts it again.
     */
    public synchronized void record(long tick, Map<Series, Sample> samples, Map<String, Configuration> functionsNow) {
        if (tick <= last - KEPT_TICKS) {
            log.warn("The clock went back: the metrics history starts again");
            byName.clear();
            size = 0;
            Arrays.fill(ticks, -1);
            first = -1;
            last = -1;
        }
        if (tick <= last) {
            return;
        }
        int slot = slot(tick);
        byName.values().removeIf(byLabels -> {
            byLabels.values().removeIf(readings -> {
                readings.values[slot] = Double.NaN;
                boolean old = tick - readings.written >= KEPT_TICKS;
                size -= old ? 1 : 0;
                return old;
            });
            return byLabels.isEmpty();
        });
        samples.forEach((series, sample) -> {
            Readings readings = readings(series);
            if (readings != null) {
                readings.values[slot] = sample.value();
                readings.counter = sample.counter();
                readings.written = tick;
            }
        });
        Map<String, Configuration> before = last < 0 ? Map.of() : functions.get(slot(last));
        functions.set(slot, before.equals(functionsNow) ? before : Map.copyOf(functionsNow));
        ticks[slot] = tick;
        first = first < 0 ? tick : first;
        last = tick;
    }

    private Readings readings(Series series) {
        var byLabels = byName.get(series.name());
        Readings known = byLabels == null ? null : byLabels.get(series.labels());
        if (known != null) {
            return known;
        }
        if (size >= MAX_SERIES) {
            if (!full) {
                full = true;
                log.warn("The metrics history already keeps {} series: {} and any other new one is left out",
                        MAX_SERIES, series);
            }
            return null;
        }
        size++;
        var created = new Readings();
        byName.computeIfAbsent(series.name(), name -> new HashMap<>()).put(series.labels(), created);
        return created;
    }

    /**
     * The rows of {@code period} up to the last reading, from the oldest. Each starts on a multiple
     * of {@code step}, so the same row asked twice has the same values.
     *
     * @throws NoSuchElementException   when no name has a series with these labels
     * @throws IllegalArgumentException when a name has several, and names the labels to add
     */
    public synchronized List<Row> rows(List<String> names, Map<String, String> labels, Duration period, Duration step) {
        Map<String, String> asked = withoutEmpty(labels);
        List<Readings> columns = names.stream().map(name -> series(name, asked)).toList();
        if (columns.stream().allMatch(Objects::isNull)) {
            throw new NoSuchElementException("No reading of " + String.join(", ", names) + " with labels "
                    + new TreeMap<>(asked));
        }
        int length = ticks(step);
        long end = last / length * length;
        var rows = new ArrayList<Row>();
        for (long from = end - (long) ticks(period) / length * length; from < end; from += length) {
            if (from >= first) {
                rows.add(row(from, from + length, columns, asked.get(FUNCTION)));
            }
        }
        return rows;
    }

    private Row row(long from, long to, List<Readings> columns, String function) {
        Configuration end = null;
        boolean sameVersion = true;
        boolean sameLimits = true;
        boolean read = false;
        for (long tick = from; function != null && tick <= to; tick++) {
            if (ticks[slot(tick)] != tick) {
                continue;
            }
            Configuration now = functions.get(slot(tick)).get(function);
            if (read) {
                sameVersion &= Objects.equals(generation(end), generation(now));
                sameLimits &= Objects.equals(end, now);
            }
            read = true;
            end = now;
        }
        var values = new ArrayList<Double>(columns.size());
        for (Readings column : columns) {
            values.add(column == null ? null : value(column, from, to, sameVersion));
        }
        return new Row(at(from), at(to), generation(end), !(sameVersion && sameLimits), values);
    }

    private Double value(Readings readings, long from, long to, boolean sameVersion) {
        double value = at(readings, to);
        if (readings.counter) {
            double increase = value - at(readings, from);
            value = sameVersion && increase >= 0 ? increase : Double.NaN;
        }
        return Double.isFinite(value) ? value : null;
    }

    private double at(Readings readings, long tick) {
        return ticks[slot(tick)] == tick ? readings.values[slot(tick)] : Double.NaN;
    }

    /** The series with exactly these labels or, failing that, the only one that has them all. */
    private Readings series(String name, Map<String, String> asked) {
        var byLabels = byName.getOrDefault(name, Map.of());
        Readings exact = byLabels.get(asked);
        if (exact != null) {
            return exact;
        }
        var candidates = byLabels.keySet().stream()
                .filter(labels -> labels.entrySet().containsAll(asked.entrySet())).toList();
        if (candidates.isEmpty()) {
            return null;
        }
        var only = candidates.getFirst();
        if (candidates.size() == 1 && Objects.equals(only.get(FUNCTION), asked.get(FUNCTION))) {
            return byLabels.get(only);
        }
        var missing = new TreeSet<String>();
        candidates.forEach(labels -> missing.addAll(labels.keySet()));
        missing.removeIf(label -> candidates.stream().map(labels -> labels.get(label)).distinct().count() == 1
                && !(label.equals(FUNCTION) && !asked.containsKey(FUNCTION)));
        throw new IllegalArgumentException(name + " has more than one series: add " + String.join(" or ", missing));
    }

    private static Long generation(Configuration configuration) {
        return configuration == null ? null : configuration.generation();
    }

    private static Map<String, String> withoutEmpty(Map<String, String> labels) {
        if (!labels.containsValue("")) {
            return labels;
        }
        var present = new HashMap<>(labels);
        present.values().removeIf(String::isEmpty);
        return present;
    }

    private static Instant at(long tick) {
        return Instant.EPOCH.plus(TICK.multipliedBy(tick));
    }

    private static int slot(long tick) {
        return (int) (tick % SLOTS);
    }

    static int ticks(Duration duration) {
        return (int) duration.dividedBy(TICK);
    }
}
