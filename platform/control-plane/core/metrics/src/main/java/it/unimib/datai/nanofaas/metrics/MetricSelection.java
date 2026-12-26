package it.unimib.datai.nanofaas.metrics;

import it.unimib.datai.nanofaas.metricsapi.MetricDeclaration;
import it.unimib.datai.nanofaas.metricsapi.MetricLevel;
import it.unimib.datai.nanofaas.metricsapi.MetricProducer;
import it.unimib.datai.nanofaas.metricsapi.MetricReader;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Decides which metrics Prometheus is shown and which ones a module needs regardless. */
public final class MetricSelection {
    private static final String ALL = "all";

    private final MetricLevel profile;
    private final Map<String, Boolean> enable;
    private final Map<String, MetricDeclaration> declarations = new HashMap<>();
    private final Map<String, MetricDeclaration> functionDeclarations = new HashMap<>();
    private final Set<String> asked = new HashSet<>();

    /**
     * @param enable the {@code management.metrics.enable} settings
     */
    public MetricSelection(MetricLevel profile, Map<String, Boolean> enable,
                           List<MetricProducer> producers, List<MetricReader> readers) {
        this.profile = profile;
        this.enable = Map.copyOf(enable);
        for (MetricProducer producer : producers) {
            for (MetricDeclaration declaration : producer.metrics()) {
                var target = declaration.perFunction() ? functionDeclarations : declarations;
                MetricDeclaration other = target.put(declaration.name(), declaration);
                if (other != null && !other.equals(declaration)) {
                    throw new IllegalArgumentException(
                            "metric declared in two ways: " + other + " and " + declaration);
                }
            }
        }
        readers.forEach(reader -> asked.addAll(reader.current()));
    }

    /**
     * Whether Prometheus is shown a series. A setting that names the metric or its group wins over
     * the profile; {@code all} says nothing about one metric, so it can only hide the rest.
     */
    public boolean shown(String name, boolean perFunction) {
        Boolean chosen = nearest(enable, name);
        if (chosen != null) {
            return chosen;
        }
        if (Boolean.FALSE.equals(enable.get(ALL))) {
            return false;
        }
        MetricDeclaration declaration = declaration(name, perFunction);
        return profile.compareTo(declaration == null ? MetricLevel.ADVANCED : declaration.level()) >= 0;
    }

    /** Whether a module reads this metric. */
    public boolean asked(String name) {
        return asked.contains(name);
    }

    public boolean histogram(String name) {
        MetricDeclaration declaration = declaration(name, false);
        return declaration != null && declaration.histogramFrom() != null
                && profile.compareTo(declaration.histogramFrom()) >= 0;
    }

    public boolean declared(String name, boolean perFunction) {
        return declaration(name, perFunction) != null;
    }

    private MetricDeclaration declaration(String name, boolean perFunction) {
        MetricDeclaration own = perFunction ? nearest(functionDeclarations, name) : null;
        return own != null ? own : nearest(declarations, name);
    }

    /** The entry for the name or, failing that, for its closest dotted group, as in Spring. */
    private static <T> T nearest(Map<String, T> values, String name) {
        String group = name;
        while (true) {
            T value = values.get(group);
            int dot = group.lastIndexOf('.');
            if (value != null || dot < 0) {
                return value;
            }
            group = group.substring(0, dot);
        }
    }
}
