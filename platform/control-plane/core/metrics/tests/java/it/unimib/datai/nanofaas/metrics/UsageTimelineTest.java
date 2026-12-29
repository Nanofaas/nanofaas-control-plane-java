package it.unimib.datai.nanofaas.metrics;

import it.unimib.datai.nanofaas.deploymentproviderapi.ReplicaUsage;
import it.unimib.datai.nanofaas.metrics.UsageTimeline.Total;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class UsageTimelineTest {
    private static final Instant T = Instant.parse("2026-12-28T09:00:00Z");

    private final UsageTimeline timeline = new UsageTimeline();

    /** The kubelet measures when it wants: what a function had used at the tick lies in between. */
    @Test
    void theValueAtTheTickLiesBetweenTheMeasurementsAroundIt() {
        var atT = add(0, used("a", -3, 10, 100));
        assertThat(atT.total()).as("the measurement after the tick is still to come").isEmpty();

        add(15, used("a", 12, 25, 400));
        assertThat(atT.total()).contains(new Total(3, 160, 160, 1));
    }

    @Test
    void aMeasurementOfTheTickNeedsNoOther() {
        assertThat(add(0, used("a", 0.3, 10, 100)).total()).contains(new Total(0, 100, 100, 1));
        assertThat(add(15, used("a", 14.6, 12, 200)).total()).contains(new Total(2, 200, 200, 1));
    }

    @Test
    void aLateMeasurementNeedsTheOneBefore() {
        assertThat(add(0, used("a", 3, 10, 100)).total()).isEmpty();
        assertThat(add(15, used("a", 18, 25, 100)).total()).contains(new Total(12, 100, 100, 1));
    }

    /** The kubelet gives the same measurement until it takes another. */
    @Test
    void theSameMeasurementReadTwiceIsOne() {
        var atT = add(0, used("a", -3, 10, 100));
        add(15, used("a", -3, 10, 100));
        assertThat(atT.total()).isEmpty();
        add(30, used("a", 27, 40, 100));
        assertThat(atT.total()).contains(new Total(3, 100, 100, 1));
    }

    @Test
    void aReplicaThatRestartedGoesOnFromWhatItHadUsed() {
        assertThat(cpu(add(0, used("a", 0, 100, 1)))).isZero();
        assertThat(cpu(add(15, used("a", 15, 2, 1)))).isEqualTo(2);
        assertThat(cpu(add(30, used("a", 30, 5, 1)))).isEqualTo(5);
        assertThat(timeline.cpuSeconds()).isEqualTo(5);
    }

    @Test
    void replicasMeasuredAtDifferentMomentsAreAddedUpAtTheSameOne() {
        var atT = add(0, used("a", -3, 10, 100), used("b", -9, 20, 500));
        add(15, used("a", 12, 25, 100), used("b", 1, 20, 500));
        assertThat(atT.total()).contains(new Total(3, 600, 500, 2));
    }

    @Test
    void oneReplicaStillUnknownMakesTheTotalUnknown() {
        var atT = add(0, used("a", 0, 10, 100), used("b", -9, 20, 500));
        add(15, used("a", 15, 25, 100), used("b", -9, 20, 500));
        assertThat(atT.total()).isEmpty();
    }

    @Test
    void aReplicaThatIsGoneKeepsWhatItHadUsed() {
        add(0, used("a", 0, 10, 100), used("b", 0, 10, 100));
        var before = add(15, used("a", 15, 11, 100), used("b", 9, 16, 700));
        assertThat(before.total()).isEmpty();
        var after = add(30, used("a", 30, 12, 100));

        // Nobody will measure b again: its last measurement is the best there is.
        assertThat(before.total()).contains(new Total(7, 800, 700, 2));
        assertThat(after.total()).contains(new Total(8, 100, 100, 1));
    }

    @Test
    void aNewReplicaCountsInFull() {
        add(0, used("a", 0, 10, 100));
        assertThat(cpu(add(15, used("a", 15, 11, 100), used("b", 15, 4, 100)))).isEqualTo(5);
        assertThat(cpu(add(30, used("b", 30, 6, 100)))).isEqualTo(7);
        // The name comes back with another process behind it.
        assertThat(cpu(add(45, used("a", 45, 3, 100), used("b", 45, 6, 100)))).isEqualTo(10);
    }

    @Test
    void aFunctionScaledToZeroHasUsedWhatItHad() {
        add(0, used("a", 0, 10, 100));
        add(15, used("a", 15, 14, 100));
        assertThat(add(30).total()).contains(new Total(4, 0, 0, 0));
    }

    /** The same numbers added in another order may give a little less, as when a counter starts again. */
    @Test
    void theTotalStaysWhereItIsWhileIdleReplicasGoAway() {
        var totals = new ArrayList<Double>();
        var atTheTicks = new ArrayList<Double>();
        for (int reading = 0; reading <= 40; reading++) {
            var idle = new ArrayList<ReplicaUsage>();
            for (int id = Math.max(0, reading - 1); id < 40; id++) {
                idle.add(used("replica-" + id, reading * 15, reading == 0 ? 0 : id * 1.1 + 0.137, 1));
            }
            atTheTicks.add(cpu(timeline.add(at(reading * 15), idle)));
            totals.add(timeline.cpuSeconds());
        }
        assertThat(totals).isSorted();
        assertThat(atTheTicks).isSorted();
    }

    /** A list of pods can be old, and a container that could not be closed goes back to work. */
    @Test
    void aReplicaThatComesBackIsNotCountedAgain() {
        add(0, used("a", 0, 10, 1), used("b", 0, 10, 1));
        assertThat(cpu(add(15, used("a", 15, 11, 1), used("b", 15, 3610, 1)))).isEqualTo(3601);
        assertThat(cpu(add(30, used("a", 30, 11, 1)))).isEqualTo(3601);
        assertThat(cpu(add(45, used("a", 45, 11, 1), used("b", 45, 3614, 1)))).isEqualTo(3605);
    }

    @Test
    void aNodeWhoseClockIsMinutesAheadLeavesItsTicksUnknown() {
        var moments = new ArrayList<UsageTimeline.Moment>();
        for (int second = 0; second <= 1200; second += 15) {
            moments.add(add(second, used("a", second + 300, second, 1)));
        }
        assertThat(moments).allSatisfy(moment -> assertThat(moment.total()).isEmpty());
        assertThat(timeline.cpuSeconds()).as("it was used anyway").isEqualTo(1200);
        assertThat(timeline.measurements()).isZero();
    }

    /** Nodes do not agree on the time, and a clock can be set back. */
    @Test
    void theTotalNeverGoesDownWhateverTheClocksSay() {
        var totals = new ArrayList<Double>();
        var awaited = new ArrayDeque<UsageTimeline.Moment>();
        for (int second = 0; second <= 300; second += 15) {
            double ahead = second < 150 ? 20 : -20;
            awaited.add(add(second, used("a", second + ahead, 100 + second, 1), used("b", second - ahead, second, 1)));
            while (awaited.size() > 2 || awaited.size() > 0 && awaited.peek().total().isPresent()) {
                awaited.remove().total().ifPresent(total -> totals.add(total.cpuSeconds()));
            }
        }
        assertThat(totals).hasSizeGreaterThan(12).isSorted();
        assertThat(timeline.cpuSeconds()).isCloseTo(600, within(1e-9));
    }

    @Test
    void aClockSetBackForgetsWhatItSaidToBeLater() {
        add(0, used("a", 0, 10, 1));
        assertThat(cpu(add(30, used("a", 30, 40, 1)))).isEqualTo(30);
        assertThat(cpu(add(15, used("a", 15, 55, 1)))).isEqualTo(45);
    }

    @Test
    void onlyTheMeasurementsSomeTickMayNeedAreKept() {
        for (int second = 0; second <= 6000; second += 15) {
            add(second, used("a", second - 3, second, 1));
        }
        assertThat(timeline.measurements()).isLessThanOrEqualTo(5);
    }

    private UsageTimeline.Moment add(double seconds, ReplicaUsage... replicas) {
        return timeline.add(at(seconds), List.of(replicas));
    }

    private static double cpu(UsageTimeline.Moment moment) {
        return moment.total().orElseThrow().cpuSeconds();
    }

    private static ReplicaUsage used(String replica, double seconds, double cpuSeconds, long memoryBytes) {
        return new ReplicaUsage(replica, at(seconds), cpuSeconds, memoryBytes);
    }

    private static Instant at(double seconds) {
        return T.plus(Duration.ofMillis(Math.round(seconds * 1000)));
    }
}
