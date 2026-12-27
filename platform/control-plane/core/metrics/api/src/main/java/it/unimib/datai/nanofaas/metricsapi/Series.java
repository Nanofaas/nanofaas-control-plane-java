package it.unimib.datai.nanofaas.metricsapi;

import java.util.HashMap;
import java.util.Map;

/** One time series, under the name Prometheus is given. An empty label is no label. */
public record Series(String name, Map<String, String> labels) {
    public Series {
        labels = Map.copyOf(withoutEmpty(labels));
    }

    public static Map<String, String> withoutEmpty(Map<String, String> labels) {
        if (!labels.containsValue("")) {
            return labels;
        }
        var present = new HashMap<>(labels);
        present.values().removeIf(String::isEmpty);
        return present;
    }
}
