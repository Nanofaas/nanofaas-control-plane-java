package it.unimib.datai.nanofaas.metricsapi;

import java.util.List;
import java.util.stream.Stream;

/**
 * Declares the metrics someone registers, next to the code that registers them. A metric nobody
 * declares is shown from {@link MetricLevel#ADVANCED}.
 *
 * <p>In Spring, publish it from a {@code static} bean method: it is read before the meter registry
 * exists.</p>
 */
@FunctionalInterface
public interface MetricProducer {
    List<MetricDeclaration> metrics();

    /** Metrics that share a level and have no histogram. */
    static MetricProducer of(MetricLevel level, String... names) {
        List<MetricDeclaration> metrics = Stream.of(names).map(name -> MetricDeclaration.of(name, level)).toList();
        return () -> metrics;
    }
}
