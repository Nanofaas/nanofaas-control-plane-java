package it.unimib.datai.nanofaas.controlplane.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import it.unimib.datai.nanofaas.metrics.MetricHistory;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Rows of metrics read at the same moments; the values of a row follow the order of the names. */
public record MetricsResponse(Map<String, String> labels, List<String> names, List<Row> rows) {
    public MetricsResponse {
        labels = Map.copyOf(labels);
        names = List.copyOf(names);
        rows = List.copyOf(rows);
    }

    /** A null value is unknown; the generation is absent for a metric of no function. */
    public record Row(Instant from, Instant to, @JsonInclude(JsonInclude.Include.NON_NULL) Long generation,
                      boolean configurationChanged, List<Double> values) {
        public Row {
            values = Collections.unmodifiableList(values);
        }

        static Row from(MetricHistory.Row row) {
            return new Row(row.from(), row.to(), row.generation(), row.configurationChanged(), row.values());
        }
    }
}
