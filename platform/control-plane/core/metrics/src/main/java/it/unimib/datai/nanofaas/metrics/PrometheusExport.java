package it.unimib.datai.nanofaas.metrics;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.config.MeterFilterReply;
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig;
import io.micrometer.prometheusmetrics.PrometheusNamingConvention;
import io.prometheus.metrics.model.registry.PrometheusRegistry;
import io.prometheus.metrics.model.registry.PrometheusScrapeRequest;
import io.prometheus.metrics.model.snapshots.DataPointSnapshot;
import io.prometheus.metrics.model.snapshots.GaugeSnapshot;
import io.prometheus.metrics.model.snapshots.MetricSnapshot;
import io.prometheus.metrics.model.snapshots.MetricSnapshots;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

    private record Series(String family, boolean perFunction) { }

    private final MetricSelection selection;
    private final PrometheusNamingConvention naming = new PrometheusNamingConvention();
    private final Set<Series> hidden = ConcurrentHashMap.newKeySet();
    private final Set<String> undeclared = ConcurrentHashMap.newKeySet();

    public PrometheusExport(MetricSelection selection) {
        this.selection = selection;
    }

    /** Neutral leaves a shown metric to the other filters, such as the limit on HTTP tags. */
    @Override
    public MeterFilterReply accept(Meter.Id id) {
        String name = id.getName();
        boolean perFunction = perFunction(id.getTag("function"));
        if (!selection.declared(name, perFunction) && undeclared.add(name)) {
            log.warn("Metric {} declares no level: it is shown from the advanced profile", name);
        }
        if (selection.shown(name, perFunction)) {
            return MeterFilterReply.NEUTRAL;
        }
        if (!selection.asked(name)) {
            return MeterFilterReply.DENY;
        }
        String family = naming.name(name, id.getType(), id.getBaseUnit());
        hidden.add(new Series(family, perFunction));
        switch (id.getType()) {
            case TIMER, LONG_TASK_TIMER, DISTRIBUTION_SUMMARY -> hidden.add(new Series(family + "_max", perFunction));
            default -> { }
        }
        return MeterFilterReply.ACCEPT;
    }

    @Override
    public DistributionStatisticConfig configure(Meter.Id id, DistributionStatisticConfig config) {
        String name = id.getName();
        if (!selection.histogram(name) || !selection.shown(name, perFunction(id.getTag("function")))) {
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

    private MetricSnapshots visible(MetricSnapshots all) {
        return hidden.isEmpty() ? all
                : new MetricSnapshots(all.stream().map(this::visible).filter(Objects::nonNull).toList());
    }

    /** Only gauges mix a total and one series per function under a name; the rest go whole. */
    private MetricSnapshot visible(MetricSnapshot family) {
        String name = family.getMetadata().getPrometheusName();
        if (family instanceof GaugeSnapshot gauge) {
            var kept = gauge.getDataPoints().stream().filter(point -> !hidden(name, point)).toList();
            return kept.isEmpty() ? null : new GaugeSnapshot(gauge.getMetadata(), kept);
        }
        return family.getDataPoints().stream().allMatch(point -> hidden(name, point)) ? null : family;
    }

    private boolean hidden(String family, DataPointSnapshot point) {
        return hidden.contains(new Series(family, perFunction(point.getLabels().get("function"))));
    }

    private static boolean perFunction(String function) {
        return function != null && !function.isEmpty();
    }
}
