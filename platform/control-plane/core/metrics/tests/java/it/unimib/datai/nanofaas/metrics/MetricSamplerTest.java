package it.unimib.datai.nanofaas.metrics;

import it.unimib.datai.nanofaas.metrics.FunctionUsageProducer.Reading;
import it.unimib.datai.nanofaas.metricsapi.Sample;
import it.unimib.datai.nanofaas.metricsapi.Series;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongFunction;

import static java.time.Duration.ofMinutes;
import static java.time.Duration.ofSeconds;
import static org.assertj.core.api.Assertions.assertThat;

class MetricSamplerTest {
    private static final Instant T = Instant.parse("2026-12-27T14:05:00Z");
    private static final Series MEMORY = new Series("memory", Map.of());

    private final MetricHistory history = new MetricHistory();
    private final AtomicInteger calls = new AtomicInteger();
    private final Hand timer = new Hand();
    private final List<Instant> usageReadAt = new ArrayList<>();
    private Instant now = T.plusMillis(1300);
    private RuntimeException failure;
    private LongFunction<Reading> usage = tick -> new Reading(Map.of(tick, Map.of(MEMORY, new Sample(7, false))), Map.of());
    private final MetricSampler sampler = new MetricSampler(() -> now, timer, history, () -> {
        if (failure != null) {
            throw failure;
        }
        return Map.of(new Series("calls_total", Map.of()), new Sample(calls.addAndGet(10), true));
    }, tick -> {
        usageReadAt.add(now);
        return usage.apply(tick);
    }, Map::of);

    @Test
    void readingsFallOnMultiplesOfFiveSeconds() {
        sampler.start();
        assertThat(timer.delays).containsExactly(3700L);

        fire(T.plusSeconds(5).plusMillis(20));
        fire(T.plusSeconds(10));
        assertThat(timer.delays).containsExactly(3700L, 4980L, 5000L);
        assertThat(rows()).containsExactly(10.0);
        assertThat(history.rows(List.of("calls_total"), Map.of(), ofMinutes(10), ofSeconds(5)).getFirst().to())
                .isEqualTo(T.plusSeconds(10));
    }

    @Test
    void aTimerThatFiresEarlyWaitsForItsTick() {
        sampler.start();
        fire(T.plusSeconds(5));
        fire(T.plusSeconds(10).minusMillis(2));
        assertThat(calls).as("the reading of this tick is already there").hasValue(10);
        assertThat(timer.delays).endsWith(2L);
        fire(T.plusSeconds(10));
        assertThat(rows()).containsExactly(10.0);
    }

    @Test
    void aPauseLeavesItsTicksUnknown() {
        sampler.start();
        fire(T.plusSeconds(5));
        fire(T.plusSeconds(10));
        fire(T.plusSeconds(20).plusMillis(500));
        fire(T.plusSeconds(25));
        assertThat(rows()).containsExactly(10.0, null, null, 10.0);
    }

    /** Its values would be those of another moment: a row would cover less time than it says. */
    @Test
    void aTickReachedTooLateIsSkipped() {
        sampler.start();
        fire(T.plusSeconds(5));
        fire(T.plusSeconds(10).plusMillis(900));
        assertThat(calls).hasValue(10);
        assertThat(timer.delays).endsWith(4100L);
        fire(T.plusSeconds(15));
        assertThat(rows()).containsExactly(null, null);
    }

    @Test
    void theClockGoingBackChangesNothing() {
        sampler.start();
        fire(T.plusSeconds(5));
        fire(T.plusSeconds(10));
        fire(T);
        fire(T.plusSeconds(15));
        assertThat(rows()).containsExactly(10.0, 20.0);
    }

    @Test
    void aFailedReadingDoesNotStopTheNextOnes() {
        sampler.start();
        failure = new IllegalStateException("boom");
        fire(T.plusSeconds(5));
        failure = null;
        fire(T.plusSeconds(10));
        fire(T.plusSeconds(15));
        assertThat(rows()).containsExactly(10.0);
    }

    @Test
    void whatFunctionsUseIsReadEveryFifteenSeconds() {
        sampler.start();
        for (int seconds = 5; seconds <= 35; seconds += 5) {
            fire(T.plusSeconds(seconds));
        }
        assertThat(usageReadAt).containsExactly(T.plusSeconds(15), T.plusSeconds(30));
        assertThat(history.rows(List.of("memory", "calls_total"), Map.of(), ofMinutes(10), ofSeconds(15)))
                .singleElement().satisfies(row -> assertThat(row.values()).containsExactly(7.0, 30.0));
    }

    @Test
    void whatIsKnownLaterCompletesItsTick() {
        usage = tick -> new Reading(Map.of(tick - 3, Map.of(MEMORY, new Sample(7, false))), Map.of(MEMORY, tick));
        sampler.start();
        for (int seconds = 5; seconds <= 45; seconds += 5) {
            fire(T.plusSeconds(seconds));
        }
        var names = List.of("memory");
        assertThat(history.rows(names, Map.of(), ofMinutes(10), ofSeconds(15))).singleElement().satisfies(row -> {
            assertThat(row.to()).isEqualTo(T.plusSeconds(30));
            assertThat(row.values()).containsExactly(7.0);
        });
    }

    @Test
    void closingStopsTheReadings() {
        sampler.start();
        sampler.close();
        assertThat(timer.isShutdown()).isTrue();
    }

    private List<Double> rows() {
        return history.rows(List.of("calls_total"), Map.of(), ofMinutes(10), ofSeconds(5)).stream()
                .map(row -> row.values().getFirst()).toList();
    }

    private void fire(Instant at) {
        now = at;
        Runnable task = timer.task;
        timer.task = null;
        task.run();
    }

    /** Runs a task only when the test says so. */
    private static final class Hand extends ScheduledThreadPoolExecutor {
        private final List<Long> delays = new ArrayList<>();
        private Runnable task;

        private Hand() {
            super(0);
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            delays.add(Duration.of(delay, unit.toChronoUnit()).toMillis());
            task = command;
            return null;
        }
    }
}
