package it.unimib.datai.nanofaas.metrics;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.config.MeterFilterReply;
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig;
import io.micrometer.prometheusmetrics.PrometheusNamingConvention;
import io.prometheus.metrics.model.registry.PrometheusRegistry;
import io.prometheus.metrics.model.registry.PrometheusScrapeRequest;
import io.prometheus.metrics.model.snapshots.CounterSnapshot;
import io.prometheus.metrics.model.snapshots.CounterSnapshot.CounterDataPointSnapshot;
import io.prometheus.metrics.model.snapshots.DataPointSnapshot;
import io.prometheus.metrics.model.snapshots.DistributionDataPointSnapshot;
import io.prometheus.metrics.model.snapshots.GaugeSnapshot;
import io.prometheus.metrics.model.snapshots.GaugeSnapshot.GaugeDataPointSnapshot;
import io.prometheus.metrics.model.snapshots.HistogramSnapshot;
import io.prometheus.metrics.model.snapshots.MetricSnapshot;
import io.prometheus.metrics.model.snapshots.MetricSnapshots;
import io.prometheus.metrics.model.snapshots.SummarySnapshot;
import it.unimib.datai.nanofaas.metrics.MetricHistory.Sample;
import it.unimib.datai.nanofaas.metrics.MetricHistory.Series;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Shows Prometheus the metrics the profile includes. The others are not recorded, unless a module
 * reads them: those are recorded and left out of what Prometheus gets.
 */
public final class PrometheusExport extends PrometheusRegistry implements MeterFilter {
    private static final Logger log = LoggerFactory.getLogger(PrometheusExport.class);

    private static final String FUNCTION = "function";

    /** What a name Prometheus gets may add to the family it belongs to. */
    private static final Set<String> READ_SUFFIXES = Set.of("", "_total", "_count", "_sum", "_max", "_seconds");

    private record Hidden(String family, boolean perFunction) { }

    private final MetricSelection selection;
    private final Set<String> kept;
    private final PrometheusNamingConvention naming = new PrometheusNamingConvention();
    private final Set<Hidden> hidden = ConcurrentHashMap.newKeySet();
    /** Timers of the tasks running now: their count and sum also go down. */
    private final Set<String> running = ConcurrentHashMap.newKeySet();
    private final Set<String> undeclared = ConcurrentHashMap.newKeySet();

    /**
     * Records what the profile shows, what the modules read and what the history keeps.
     *
     * @param kept the metrics of the history, under the names Prometheus gets
     */
    public PrometheusExport(MetricSelection selection, Set<String> kept) {
        this.selection = selection;
        this.kept = Set.copyOf(kept);
    }

    /** Neutral leaves a recorded metric to the other filters, such as the limit on HTTP tags. */
    @Override
    public MeterFilterReply accept(Meter.Id id) {
        String name = id.getName();
        boolean perFunction = perFunction(id.getTag(FUNCTION));
        if (!selection.declared(name, perFunction) && undeclared.add(name)) {
            log.warn("Metric {} declares no level: it is shown from the advanced profile", name);
        }
        String family = naming.name(name, id.getType(), id.getBaseUnit());
        if (id.getType() == Meter.Type.LONG_TASK_TIMER) {
            running.add(family);
        }
        if (selection.shown(name, perFunction)) {
            return MeterFilterReply.NEUTRAL;
        }
        if (!selection.asked(name) && !kept(family)) {
            return MeterFilterReply.DENY;
        }
        hidden.add(new Hidden(family, perFunction));
        for (String suffix : alsoWrittenAs(id.getType())) {
            hidden.add(new Hidden(family + suffix, perFunction));
        }
        return MeterFilterReply.NEUTRAL;
    }

    /** What Micrometer appends to the name after this filter has run. */
    private static List<String> alsoWrittenAs(Meter.Type type) {
        return switch (type) {
            case COUNTER -> List.of();
            case GAUGE -> List.of("_seconds");
            case TIMER, LONG_TASK_TIMER, DISTRIBUTION_SUMMARY -> List.of("_max");
            case OTHER -> List.of("_sum", "_max", "_value", "_active_count", "_duration_sum");
        };
    }

    private boolean kept(String family) {
        return kept.stream().anyMatch(name -> name.startsWith(family)
                && READ_SUFFIXES.contains(name.substring(family.length())));
    }

    @Override
    public DistributionStatisticConfig configure(Meter.Id id, DistributionStatisticConfig config) {
        String name = id.getName();
        if (!selection.histogram(name) || !selection.shown(name, perFunction(id.getTag(FUNCTION)))) {
            return config;
        }
        return DistributionStatisticConfig.builder().percentilesHistogram(true).build().merge(config);
    }

    @Override
    public MetricSnapshots scrape(PrometheusScrapeRequest request) {
        return visible(super.scrape(request));
    }

    @Override
    public MetricSnapshots scrape(Predicate<String> names, PrometheusScrapeRequest request) {
        return visible(super.scrape(names, request));
    }

    /**
     * The current value of these metrics, shown or not. The others are not even evaluated.
     *
     * @param names as Prometheus gets them, so {@code _count}, {@code _sum} and {@code _max} for a timer
     */
    public Map<Series, Sample> read(Set<String> names) {
        var families = new HashSet<String>();
        for (String name : names) {
            READ_SUFFIXES.stream().filter(name::endsWith)
                    .forEach(suffix -> families.add(name.substring(0, name.length() - suffix.length())));
        }
        var found = new HashMap<Series, Sample>();
        for (MetricSnapshot family : super.scrape(families::contains, null)) {
            String name = family.getMetadata().getPrometheusName();
            for (DataPointSnapshot point : family.getDataPoints()) {
                switch (point) {
                    case GaugeDataPointSnapshot gauge -> add(found, names, name, point, gauge.getValue(), false);
                    case CounterDataPointSnapshot counter ->
                            add(found, names, name + "_total", point, counter.getValue(), true);
                    case DistributionDataPointSnapshot times -> {
                        boolean counter = !running.contains(name);
                        add(found, names, name + "_count", point, times.getCount(), counter);
                        add(found, names, name + "_sum", point, times.getSum(), counter);
                    }
                    default -> {
                        // The meters of the core have no other kind of point.
                    }
                }
            }
        }
        return found;
    }

    private static void add(Map<Series, Sample> found, Set<String> names, String name, DataPointSnapshot point,
                            double value, boolean counter) {
        if (names.contains(name)) {
            var labels = new HashMap<String, String>();
            point.getLabels().forEach(label -> labels.put(label.getName(), label.getValue()));
            found.put(new Series(name, labels), new Sample(value, counter));
        }
    }

    private MetricSnapshots visible(MetricSnapshots all) {
        return hidden.isEmpty() ? all
                : new MetricSnapshots(all.stream().map(this::visible).filter(Objects::nonNull).toList());
    }

    /** A total and the series of single functions may share a name, and only one of them be hidden. */
    private MetricSnapshot visible(MetricSnapshot family) {
        var metadata = family.getMetadata();
        String name = metadata.getPrometheusName();
        if (family.getDataPoints().stream().allMatch(point -> hidden(name, point))) {
            return null;
        }
        return switch (family) {
            case GaugeSnapshot gauge -> new GaugeSnapshot(metadata, visible(name, gauge.getDataPoints()));
            case CounterSnapshot counter -> new CounterSnapshot(metadata, visible(name, counter.getDataPoints()));
            case SummarySnapshot summary -> new SummarySnapshot(metadata, visible(name, summary.getDataPoints()));
            case HistogramSnapshot histogram -> new HistogramSnapshot(
                    histogram.isGaugeHistogram(), metadata, visible(name, histogram.getDataPoints()));
            default -> family;
        };
    }

    private <T extends DataPointSnapshot> List<T> visible(String family, List<T> points) {
        return points.stream().filter(point -> !hidden(family, point)).toList();
    }

    private boolean hidden(String family, DataPointSnapshot point) {
        return hidden.contains(new Hidden(family, perFunction(point.getLabels().get(FUNCTION))));
    }

    private static boolean perFunction(String function) {
        return function != null && !function.isEmpty();
    }
}
