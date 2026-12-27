package it.unimib.datai.nanofaas.metricsapi;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MetricReadingTest {
    private static final long SECOND = 1_000_000_000L;
    private static final Map<String, String> F = Map.of("function", "f");

    @Test
    void aCounterSaysHowMuchItGrewInASecond() {
        var interval = calls(5, 1L, 25).since(calls(0, 1L, 10), "f");
        assertThat(interval.perSecond("calls_total")).hasValue(3);
    }

    @Test
    void nothingHappenedIsZeroAndNotUnknown() {
        var interval = calls(5, 1L, 25).since(calls(0, 1L, 25), "f");
        assertThat(interval.perSecond("calls_total")).hasValue(0);
    }

    @Test
    void theFirstReadingSaysNothing() {
        assertThat(calls(5, 1L, 25).since(MetricReading.NONE, "f").perSecond("calls_total")).isEmpty();
    }

    @Test
    void anotherVersionOfTheFunctionIsNotCompared() {
        assertThat(calls(5, 2L, 25).since(calls(0, 1L, 10), "f").perSecond("calls_total")).isEmpty();
    }

    @Test
    void aFunctionWithoutAVersionIsNotCompared() {
        assertThat(calls(5, null, 25).since(calls(0, null, 10), "f").perSecond("calls_total")).isEmpty();
    }

    @Test
    void whatWentDownStoodStillOrIsMissingIsUnknown() {
        assertThat(calls(5, 1L, 9).since(calls(0, 1L, 10), "f").perSecond("calls_total")).isEmpty();
        assertThat(calls(5, 1L, 25).since(calls(5, 1L, 10), "f").perSecond("calls_total")).isEmpty();
        assertThat(calls(5, 1L, 25).since(calls(0, 1L, 10), "f").perSecond("other_total")).isEmpty();
        assertThat(calls(5, 1L, Double.NaN).since(calls(0, 1L, 10), "f").perSecond("calls_total")).isEmpty();
    }

    @Test
    void whatIsNotACounterDoesNotGrow() {
        var before = reading(0, 1L, Map.of(new Series("depth", F), new Sample(1, false)));
        var after = reading(5, 1L, Map.of(new Series("depth", F), new Sample(3, false)));
        assertThat(after.since(before, "f").perSecond("depth")).isEmpty();
    }

    @Test
    void aTimerSaysHowLongTheOnesThatEndedTook() {
        var interval = timer(5, 110, 1.2).since(timer(0, 100, 1.0), "f");
        assertThat(interval.mean("latency_seconds").orElseThrow()).isCloseTo(0.02, org.assertj.core.data.Offset.offset(1e-12));
        assertThat(interval.perSecond("latency_seconds_count")).hasValue(2);
    }

    @Test
    void aTimerSaysNothingWhenNothingEnded() {
        var interval = timer(5, 100, 1.0).since(timer(0, 100, 1.0), "f");
        assertThat(interval.mean("latency_seconds")).isEmpty();
        assertThat(interval.perSecond("latency_seconds_count")).hasValue(0);
    }

    @Test
    void theSeriesOfOneNameAddUp() {
        var pools = new HashMap<Series, Sample>();
        pools.put(new Series("memory_bytes", Map.of("area", "heap", "id", "eden")), new Sample(3, false));
        pools.put(new Series("memory_bytes", Map.of("area", "heap", "id", "old")), new Sample(4, false));
        pools.put(new Series("memory_bytes", Map.of("area", "nonheap", "id", "code")), new Sample(9, false));
        assertThat(reading(0, 1L, pools).sum("memory_bytes", Map.of("area", "heap"))).hasValue(7);
        assertThat(reading(0, 1L, pools).sum("memory_bytes", Map.of("area", "disk"))).isEmpty();
        // A gauge that fails is not a number, and the JVM says -1 for what it does not know.
        for (double unknown : new double[] {Double.NaN, -1}) {
            pools.put(new Series("memory_bytes", Map.of("area", "heap", "id", "old")), new Sample(unknown, false));
            assertThat(reading(0, 1L, pools).sum("memory_bytes", Map.of("area", "heap"))).isEmpty();
        }
    }

    /** Spring adds the labels of {@code management.metrics.tags} to every metric. */
    @Test
    void otherLabelsDoNotHideWhatAFunctionDid() {
        var sync = new Series("calls_total", Map.of("function", "f", "region", "eu", "path", "sync"));
        var async = new Series("calls_total", Map.of("function", "f", "region", "eu", "path", "async"));
        var earlier = reading(0, 1L, Map.of(sync, new Sample(3, true)));
        var later = reading(5, 1L, Map.of(sync, new Sample(8, true), async, new Sample(5, true)));

        assertThat(later.since(earlier, "f").perSecond("calls_total")).hasValue(2);
        assertThat(later.since(earlier, "g").perSecond("calls_total")).isEmpty();
    }

    @Test
    void anEmptyLabelIsNoLabel() {
        assertThat(new Series("depth", Map.of("function", ""))).isEqualTo(new Series("depth", Map.of()));
    }

    private static MetricReading calls(int second, Long version, double total) {
        return reading(second, version, Map.of(new Series("calls_total", F), new Sample(total, true)));
    }

    private static MetricReading timer(int second, double count, double sum) {
        return reading(second, 1L, Map.of(new Series("latency_seconds_count", F), new Sample(count, true),
                new Series("latency_seconds_sum", F), new Sample(sum, true)));
    }

    private static MetricReading reading(int second, Long version, Map<Series, Sample> samples) {
        return new MetricReading(second * SECOND, version == null ? Map.of() : Map.of("f", version), samples);
    }
}
