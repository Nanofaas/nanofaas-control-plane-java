package it.unimib.datai.nanofaas.metricsapi;

import java.util.Set;

/**
 * Names the metrics someone inside the control plane reads. They are measured whatever Prometheus
 * is shown, so hiding one never leaves a control loop without its input.
 *
 * <p>In Spring, publish it from a {@code static} bean method: it is read before the meter registry
 * exists.</p>
 */
@FunctionalInterface
public interface MetricReader {
    /** The names a module asks {@link MetricReadings} for. */
    Set<String> current();
}
