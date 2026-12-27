package it.unimib.datai.nanofaas.metricsapi;

import java.util.OptionalDouble;

/** The value of a series at one moment. A counter only grows, until what it counts starts again. */
public record Sample(double value, boolean counter) {
    /** How much a counter grew. Empty, never zero, when that is not known. */
    public static OptionalDouble increase(Sample earlier, Sample later) {
        if (earlier == null || later == null || !earlier.counter || !later.counter) {
            return OptionalDouble.empty();
        }
        double increase = later.value - earlier.value;
        return increase >= 0 && increase < Double.POSITIVE_INFINITY
                ? OptionalDouble.of(increase) : OptionalDouble.empty();
    }
}
