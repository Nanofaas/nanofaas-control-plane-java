package it.unimib.datai.nanofaas.controlplane.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Set;

/**
 * Metrics whose last ten minutes are kept.
 *
 * @param keep the names Prometheus gets, such as {@code function_latency_ms_seconds_sum}; nothing is
 *             read or kept while it is empty
 */
@ConfigurationProperties("nanofaas.metrics")
public record MetricHistoryProperties(Set<String> keep) {
    public MetricHistoryProperties {
        keep = keep == null ? Set.of() : Set.copyOf(keep);
    }
}
