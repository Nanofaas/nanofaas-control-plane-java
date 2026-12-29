package it.unimib.datai.nanofaas.metrics;

import it.unimib.datai.nanofaas.metrics.MetricHistory.Configuration;
import it.unimib.datai.nanofaas.metrics.MetricHistory.Row;
import it.unimib.datai.nanofaas.metricsapi.Sample;
import it.unimib.datai.nanofaas.metricsapi.Series;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import static java.time.Duration.ofMinutes;
import static java.time.Duration.ofSeconds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MetricHistoryTest {
    /** A multiple of 120 ticks, so every step used here starts on it. */
    private static final long T = 120_000;
    private static final Map<String, String> F = Map.of("function", "f");
    private static final Series CPU = new Series("cpu", F);
    private static final Configuration V1 = new Configuration(1, new BigDecimal("0.5"), 256, "image:1");

    private final MetricHistory history = new MetricHistory();

    @Test
    void aCounterGivesItsIncreaseAndAnotherMetricItsLastReading() {
        calls(T, 10);
        calls(T + 1, 25);
        calls(T + 2, 25);
        assertThat(values(history.rows(List.of("calls_total"), F, ofMinutes(10), ofSeconds(5)))).containsExactly(15.0, 0.0);

        history.record(T + 3, Map.of(new Series("depth", Map.of()), new Sample(4, false)), Map.of());
        history.record(T + 4, Map.of(new Series("depth", Map.of()), new Sample(3, false)), Map.of());
        assertThat(last(history.rows(List.of("depth"), Map.of(), ofMinutes(10), ofSeconds(5)))).isEqualTo(3.0);
    }

    @Test
    void aRowSaysWhenItStartsAndEnds() {
        calls(T, 1);
        calls(T + 3, 2);
        Instant start = Instant.ofEpochSecond(T * 5);
        assertThat(history.rows(List.of("calls_total"), F, ofMinutes(10), ofSeconds(15)))
                .containsExactly(new Row(start, start.plusSeconds(15), 1L, false, List.of(1.0)));
    }

    @Test
    void aMetricNeverWrittenIsUnknownNotZero() {
        calls(T, 1);
        calls(T + 1, 1);
        var row = history.rows(List.of("calls_total", "other_total"), F, ofMinutes(10), ofSeconds(5)).getFirst();
        assertThat(row.values()).isEqualTo(Arrays.asList(0.0, null));
    }

    @Test
    void anIncreaseNeedsOnlyTheTwoEndsOfItsRow() {
        calls(T, 10);
        calls(T + 2, 14);
        calls(T + 3, 16);
        calls(T + 4, 17);
        calls(T + 5, 18);
        calls(T + 7, 30);
        calls(T + 9, 40);
        // One reading in the middle of the first row is missing, and one end of the other two.
        assertThat(values(history.rows(List.of("calls_total"), F, ofMinutes(10), ofSeconds(15))))
                .containsExactly(6.0, null, null);
    }

    @Test
    void valuesOfTwoVersionsAreNeverSubtracted() {
        calls(T, 10);
        record(T + 1, new Sample(500, true), new Configuration(2, V1.cpuLimit(), V1.memoryLimitMiB(), "image:1"));
        var row = history.rows(List.of("calls_total"), F, ofMinutes(10), ofSeconds(5)).getFirst();
        assertThat(row.values()).containsOnlyNulls();
        assertThat(row.configurationChanged()).isTrue();
        assertThat(row.generation()).isEqualTo(2);
    }

    @Test
    void aFunctionMissingInTheMiddleIsAnotherOne() {
        calls(T, 10);
        history.record(T + 1, Map.of(), Map.of());
        calls(T + 3, 50);
        var row = history.rows(List.of("calls_total"), F, ofMinutes(10), ofSeconds(15)).getFirst();
        assertThat(row.values()).containsOnlyNulls();
        assertThat(row.configurationChanged()).isTrue();
    }

    @Test
    void limitsChangedAtAnyMomentAreReportedAndTheValuesKept() {
        calls(T, 10);
        record(T + 1, new Sample(12, true), new Configuration(1, new BigDecimal("2"), 256, "image:1"));
        calls(T + 3, 16);
        calls(T + 6, 20);
        var rows = history.rows(List.of("calls_total"), F, ofMinutes(10), ofSeconds(15));
        assertThat(values(rows)).containsExactly(6.0, 4.0);
        assertThat(rows).extracting(Row::configurationChanged).containsExactly(true, false);
    }

    @Test
    void aNewImageIsAChangeEvenIfTheFunctionIsTheSame() {
        calls(T, 10);
        record(T + 1, new Sample(12, true), new Configuration(1, V1.cpuLimit(), V1.memoryLimitMiB(), "image:2"));
        var row = history.rows(List.of("calls_total"), F, ofMinutes(10), ofSeconds(5)).getFirst();
        assertThat(row.configurationChanged()).isTrue();
        assertThat(row.values()).containsExactly(2.0);
    }

    @Test
    void theSameLimitWrittenInAnotherWayIsNotAChange() {
        calls(T, 1);
        record(T + 1, new Sample(2, true), new Configuration(1, new BigDecimal("0.50"), 256, "image:1"));
        assertThat(history.rows(List.of("calls_total"), F, ofMinutes(10), ofSeconds(5)).getFirst().configurationChanged())
                .isFalse();
    }

    @Test
    void aCounterThatGoesDownIsUnknown() {
        calls(T, 10);
        calls(T + 1, 3);
        assertThat(values(history.rows(List.of("calls_total"), F, ofMinutes(10), ofSeconds(5)))).containsOnlyNulls();
    }

    @Test
    void aValueThatIsNotANumberIsUnknown() {
        record(T, new Sample(1, false), V1);
        record(T + 1, new Sample(Double.NaN, false), V1);
        record(T + 2, new Sample(Double.POSITIVE_INFINITY, false), V1);
        assertThat(values(history.rows(List.of("calls_total"), F, ofMinutes(10), ofSeconds(5)))).containsOnlyNulls();
    }

    @Test
    void theClockGoingBackDoesNotRewriteThePast() {
        calls(T, 10);
        calls(T + 1, 20);
        calls(T + 1, 90);
        calls(T, 99);
        calls(T + 2, 25);
        assertThat(values(history.rows(List.of("calls_total"), F, ofMinutes(10), ofSeconds(5)))).containsExactly(10.0, 5.0);
    }

    /** Otherwise a clock corrected by an hour would stop the history for an hour. */
    @Test
    void aClockSetBackBeyondTheHistoryStartsItAgain() {
        calls(T, 10);
        calls(T + 1, 20);
        calls(T - 120, 30);
        calls(T - 119, 37);
        assertThat(values(history.rows(List.of("calls_total"), F, ofMinutes(10), ofSeconds(5)))).containsExactly(7.0);
    }

    @Test
    void aSuspendedComputerLeavesUnknownRows() {
        calls(T, 10);
        calls(T + 1, 20);
        calls(T + 120, 30);
        calls(T + 121, 40);
        List<Double> values = values(history.rows(List.of("calls_total"), F, ofMinutes(10), ofSeconds(5)));
        assertThat(values).hasSize(120).endsWith(null, 10.0);
        assertThat(values.subList(0, 119)).containsOnlyNulls();
    }

    @Test
    void rowsStartFromTheFirstReading() {
        for (long tick = T; tick <= T + 12; tick++) {
            calls(tick, (double) tick);
        }
        assertThat(history.rows(List.of("calls_total"), F, ofMinutes(10), ofSeconds(15))).hasSize(4);
        assertThat(history.rows(List.of("calls_total"), F, ofSeconds(30), ofSeconds(15))).hasSize(2);
    }

    @Test
    void theLongestStepHasItsRowWhateverTheMomentItIsAsked() {
        for (long tick = T; tick <= T + 120 + 119; tick++) {
            calls(tick, (double) tick);
        }
        assertThat(values(history.rows(List.of("calls_total"), F, ofMinutes(10), ofMinutes(10)))).containsExactly(120.0);
        assertThat(history.rows(List.of("calls_total"), F, ofMinutes(10), ofSeconds(15))).hasSize(40);
    }

    @Test
    void beyondTheLimitANewSeriesIsNotKept() {
        var samples = new HashMap<Series, Sample>();
        for (int i = 0; i < 5000; i++) {
            samples.put(new Series("calls_total", Map.of("function", "f" + i)), new Sample(i, true));
        }
        history.record(T, samples, Map.of());
        history.record(T + 1, Map.of(new Series("late_total", F), new Sample(1, true)), Map.of("f", V1));
        var names = List.of("late_total");
        var window = ofMinutes(10);
        var step = ofSeconds(5);
        assertThatThrownBy(() -> history.rows(names, F, window, step))
                .isInstanceOf(NoSuchElementException.class);

        // Ten minutes later the first series are gone, and there is room again.
        history.record(T + 120, Map.of(new Series("late_total", F), new Sample(1, true)), Map.of("f", V1));
        assertThat(history.rows(List.of("late_total"), F, ofMinutes(10), ofSeconds(5))).isNotEmpty();
    }

    @Test
    void aTotalIsReadWithoutAFunction() {
        history.record(T, Map.of(
                new Series("depth", Map.of("function", "")), new Sample(7, false),
                new Series("depth", F), new Sample(2, false)), Map.of("f", V1));
        history.record(T + 1, Map.of(
                new Series("depth", Map.of("function", "")), new Sample(8, false),
                new Series("depth", F), new Sample(3, false)), Map.of("f", V1));
        var total = history.rows(List.of("depth"), Map.of(), ofMinutes(10), ofSeconds(5));
        assertThat(values(total)).containsExactly(8.0);
        assertThat(total.getFirst().generation()).isNull();
        assertThat(values(history.rows(List.of("depth"), F, ofMinutes(10), ofSeconds(5)))).containsExactly(3.0);
    }

    @Test
    void severalSeriesOfOneNameAskForTheLabelThatTellsThemApart() {
        for (long tick = T; tick <= T + 1; tick++) {
            history.record(tick, Map.of(
                    new Series("dispatch_total", Map.of("function", "f", "path", "sync")), new Sample(tick, true),
                    new Series("dispatch_total", Map.of("function", "f", "path", "async")), new Sample(1, true)), Map.of("f", V1));
        }
        assertThatIllegalArgumentException()
                .isThrownBy(() -> history.rows(List.of("dispatch_total"), F, ofMinutes(10), ofSeconds(5)))
                .withMessageContaining("dispatch_total").withMessageContaining("path").withMessageNotContaining("function");
        assertThat(values(history.rows(List.of("dispatch_total"), Map.of("function", "f", "path", "sync"),
                ofMinutes(10), ofSeconds(5)))).containsExactly(1.0);
    }

    /** Otherwise the same request would answer today and fail when a second function is registered. */
    @Test
    void theOnlyFunctionMustBeNamedToo() {
        calls(T, 1);
        assertThatIllegalArgumentException()
                .isThrownBy(() -> history.rows(List.of("calls_total"), Map.of(), ofMinutes(10), ofSeconds(5)))
                .withMessageContaining("function");
    }

    @Test
    void labelsThatNoSeriesHasAreReported() {
        calls(T, 1);
        var labels = Map.of("path", "sync", "function", "g");
        var names = List.of("calls_total", "depth");
        var window = ofMinutes(10);
        var step = ofSeconds(5);
        assertThatThrownBy(() -> history.rows(names, labels, window, step))
                .isInstanceOf(NoSuchElementException.class)
                .hasMessage("No reading of calls_total, depth with labels {function=g, path=sync}");
    }

    @Test
    void aRowEndsBeforeATickThatIsStillUnknown() {
        for (long tick = T; tick <= T + 6; tick += 3) {
            history.complete(Map.of(), tick < T + 3 ? Map.of() : Map.of(CPU, T + 3));
            calls(tick, 1);
        }
        assertThat(ends("calls_total")).containsExactly(T + 3, T + 6);
        assertThat(ends("cpu")).as("the first value is awaited").isEmpty();
        assertThat(ends("calls_total", "cpu")).isEmpty();
    }

    /** Until its last value is there, the row to show is the one before, which starts a whole step earlier. */
    @Test
    void theLongestStepHasItsRowWhileTheNextIsAwaited() {
        for (long tick = T; tick <= T + 245; tick++) {
            if (tick >= T + 240) {
                history.complete(Map.of(), Map.of(CPU, T + 240));
            }
            history.record(tick, Map.of(CPU, new Sample(tick, true)), Map.of("f", V1));
            if (tick >= T + 120) {
                assertThat(values(history.rows(List.of("cpu"), F, ofMinutes(10), ofMinutes(10))))
                        .as("tick %d", tick - T).containsExactly(120.0);
            }
        }
    }

    @Test
    void aValueKnownLaterAddsRowsAndChangesNone() {
        List<Row> seen = List.of();
        for (int i = 0; i < 12; i++) {
            long tick = T + 3L * i;
            // As the kubelet does: at each tick the one before becomes known.
            history.complete(i == 0 ? Map.of() : Map.of(tick - 3, Map.of(CPU, new Sample(i - 1, true))), Map.of(CPU, tick));
            calls(tick, i);
            var rows = history.rows(List.of("calls_total", "cpu"), F, ofMinutes(10), ofSeconds(15));
            assertThat(rows).hasSize(Math.max(0, i - 1));
            assertThat(rows.subList(0, seen.size())).isEqualTo(seen);
            seen = rows;
        }
        assertThat(seen).allSatisfy(row -> assertThat(row.values()).containsExactly(1.0, 1.0));
    }

    @Test
    void aTickGivenUpIsUnknown() {
        history.complete(Map.of(), Map.of(CPU, T));
        calls(T, 0);
        history.complete(Map.of(), Map.of(CPU, T + 3));
        calls(T + 3, 1);
        history.complete(Map.of(T + 3, Map.of(CPU, new Sample(5, true))), Map.of());
        calls(T + 6, 2);
        assertThat(values(history.rows(List.of("cpu"), F, ofMinutes(10), ofSeconds(15)))).containsExactly(null, null);
    }

    /** Someone may have read it already. */
    @Test
    void aTickThatIsNotAwaitedNeverChanges() {
        history.record(T, Map.of(CPU, new Sample(1, true)), Map.of("f", V1));
        history.record(T + 3, Map.of(CPU, new Sample(2, true)), Map.of("f", V1));
        history.complete(Map.of(T + 3, Map.of(CPU, new Sample(9, true))), Map.of(CPU, T));
        assertThat(values(history.rows(List.of("cpu"), F, ofMinutes(10), ofSeconds(15)))).containsExactly(1.0);
    }

    @Test
    void aValueForATickNoLongerKeptIsIgnored() {
        history.complete(Map.of(), Map.of(CPU, T));
        calls(T, 0);
        calls(T + 246, 1);
        history.complete(Map.of(T, Map.of(CPU, new Sample(9, false))), Map.of());
        calls(T + 249, 2);
        assertThat(values(history.rows(List.of("calls_total", "cpu"), F, ofMinutes(10), ofSeconds(15))))
                .doesNotContain(9.0);
        assertThat(history.rows(List.of("calls_total", "cpu"), F, ofMinutes(10), ofSeconds(15)))
                .allSatisfy(row -> assertThat(row.values().getLast()).isNull());
    }

    private List<Long> ends(String... names) {
        return history.rows(List.of(names), F, ofMinutes(10), ofSeconds(15)).stream()
                .map(row -> row.to().getEpochSecond() / 5).toList();
    }

    private void calls(long tick, double value) {
        record(tick, new Sample(value, true), V1);
    }

    private void record(long tick, Sample sample, Configuration configuration) {
        history.record(tick, Map.of(new Series("calls_total", F), sample), Map.of("f", configuration));
    }

    private static List<Double> values(List<Row> rows) {
        return rows.stream().map(row -> row.values().getFirst()).toList();
    }

    private static Double last(List<Row> rows) {
        return values(rows).getLast();
    }
}
