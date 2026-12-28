package it.unimib.datai.nanofaas.metrics;

import it.unimib.datai.nanofaas.metrics.FunctionUsageProducer.Reading;
import it.unimib.datai.nanofaas.metrics.MetricHistory.Configuration;
import it.unimib.datai.nanofaas.metricsapi.Sample;
import it.unimib.datai.nanofaas.metricsapi.Series;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.InstantSource;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongFunction;
import java.util.function.Supplier;

/** Reads the metrics to keep at every tick of the clock, one reading at a time. */
public final class MetricSampler implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(MetricSampler.class);
    private static final long TICK_MILLIS = MetricHistory.TICK.toMillis();
    private static final int USAGE_TICKS = MetricHistory.ticks(MetricHistory.USAGE_TICK);

    private final InstantSource clock;
    private final ScheduledExecutorService timer;
    private final MetricHistory history;
    private final Supplier<Map<Series, Sample>> readings;
    private final LongFunction<Reading> usage;
    private final Supplier<Map<String, Configuration>> functions;
    private long last = -1;

    /**
     * Owns {@code timer} and stops it with {@link #close}.
     *
     * @param usage     what the functions use, for the tick it is given, every {@link MetricHistory#USAGE_TICK}
     *                  only: Kubernetes measures it no more often, and other backends would not be
     *                  comparable with it
     * @param functions the registered functions, with what makes their readings comparable
     */
    public MetricSampler(InstantSource clock, ScheduledExecutorService timer, MetricHistory history,
                         Supplier<Map<Series, Sample>> readings, LongFunction<Reading> usage,
                         Supplier<Map<String, Configuration>> functions) {
        this.clock = clock;
        this.timer = timer;
        this.history = history;
        this.readings = readings;
        this.usage = usage;
        this.functions = functions;
    }

    @SuppressWarnings("FutureReturnValueIgnored") // Closing stops the timer.
    public void start() {
        timer.schedule(this::run, TICK_MILLIS - clock.millis() % TICK_MILLIS, TimeUnit.MILLISECONDS);
    }

    private void run() {
        long tick = clock.millis() / TICK_MILLIS;
        try {
            // A timer may fire just before its tick, or long after it when the computer was suspended.
            if (tick != last && clock.millis() % TICK_MILLIS <= MetricHistory.LATE.toMillis()) {
                last = tick;
                Map<String, Configuration> registered = functions.get();
                var samples = new HashMap<>(readings.get());
                if (tick % USAGE_TICKS == 0) {
                    Reading used = usage.apply(tick);
                    samples.putAll(used.known().getOrDefault(tick, Map.of()));
                    history.complete(used.known(), used.awaited());
                }
                history.record(tick, samples, registered);
            }
        } catch (RuntimeException e) {
            log.warn("The metrics history missed a reading: {}", e.toString());
        } finally {
            start();
        }
    }

    @Override
    public void close() {
        timer.shutdownNow();
    }
}
