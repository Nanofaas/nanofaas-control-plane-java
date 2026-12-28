package it.unimib.datai.nanofaas.metricsapi;

import java.util.Objects;

/**
 * What a producer says about one of its metrics.
 *
 * @param name the name it is registered with ({@code function_latency_ms}, {@code jvm.gc.pause}),
 *     which {@code management.metrics.enable} uses too; a dotted name also covers the names below it
 * @param perFunction whether this is only about the series of one function, when they are more
 *     detailed than the total published under the same name
 * @param level the first profile that shows it
 * @param histogramFrom the first profile that also shows its histogram, or null for none
 */
public record MetricDeclaration(
        String name, boolean perFunction, MetricLevel level, MetricLevel histogramFrom) {

    public MetricDeclaration {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(level, "level");
    }

    public static MetricDeclaration of(String name, MetricLevel level) {
        return new MetricDeclaration(name, false, level, null);
    }

    public static MetricDeclaration perFunction(String name, MetricLevel level) {
        return new MetricDeclaration(name, true, level, null);
    }

    public static MetricDeclaration timer(String name, MetricLevel level, MetricLevel histogramFrom) {
        return new MetricDeclaration(name, false, level, histogramFrom);
    }
}
