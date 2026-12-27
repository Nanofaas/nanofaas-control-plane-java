package it.unimib.datai.nanofaas.metricsapi;

import java.util.Set;

/**
 * Where a module reads the metrics it named with a {@link MetricReader}.
 *
 * <p>To know what happened meanwhile, keep the last reading and ask the next one
 * {@link MetricReading#since}.</p>
 */
@FunctionalInterface
public interface MetricReadings {
    /**
     * What these metrics say now, for every function, whether Prometheus is shown them or not.
     *
     * @param names as Prometheus gets them, so {@code _count} and {@code _sum} for a timer
     */
    MetricReading now(Set<String> names);
}
