package it.unimib.datai.nanofaas.modules.concurrencycontrol;

import it.unimib.datai.nanofaas.metricsapi.MetricReading;

/**
 * What a timer said about the cycle just ended. The total since startup would flatten exactly the
 * change a controller reacts to: a function that has served a million fast requests and is now slow
 * still reads fast.
 *
 * @param meanMs    mean duration, or 0 when nothing ended or nobody knows
 * @param perSecond how many ended in a second, or 0 likewise
 */
record LatencyInterval(double meanMs, double perSecond) {
    static final LatencyInterval UNKNOWN = new LatencyInterval(0, 0);

    private static final double MILLIS_PER_SECOND = 1000;

    static LatencyInterval of(MetricReading.Interval interval, String timer) {
        double mean = interval.mean(timer).orElse(0);
        return mean <= 0 ? UNKNOWN
                : new LatencyInterval(mean * MILLIS_PER_SECOND, interval.perSecond(timer + "_count").orElse(0));
    }
}
