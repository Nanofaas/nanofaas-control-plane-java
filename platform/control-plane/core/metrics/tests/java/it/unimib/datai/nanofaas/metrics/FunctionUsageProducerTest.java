package it.unimib.datai.nanofaas.metrics;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.ResourceQuantity;
import it.unimib.datai.nanofaas.common.model.ResourceSpec;
import it.unimib.datai.nanofaas.controlplaneapi.registry.DeploymentMetadata;
import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;
import it.unimib.datai.nanofaas.deploymentproviderapi.FunctionUsage;
import it.unimib.datai.nanofaas.deploymentproviderapi.FunctionUsage.Status;
import it.unimib.datai.nanofaas.deploymentproviderapi.ReplicaUsage;
import it.unimib.datai.nanofaas.metricsapi.Sample;
import it.unimib.datai.nanofaas.metricsapi.Series;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(20)
class FunctionUsageProducerTest {
    private static final String CPU = "function_cpu_seconds_total";
    private static final String MEMORY = "function_memory_working_set_bytes";
    private static final String MEMORY_MAX = "function_memory_working_set_max_bytes";
    private static final String MEASURED = "function_replicas_measured";
    private static final String CPU_LIMIT = "function_cpu_limit_cores";
    private static final String MEMORY_LIMIT = "function_memory_limit_bytes";

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final List<RegisteredFunction> functions = new ArrayList<>();
    private final Map<String, FunctionUsage> answers = new ConcurrentHashMap<>();
    private final List<String> asked = Collections.synchronizedList(new ArrayList<>());
    private final FunctionUsageProducer producer = new FunctionUsageProducer(registry, () -> functions,
            Map.of("docker", (name, timeout) -> {
                asked.add(name);
                return answers.get(name);
            }));

    /** The next reading. Docker measures when it is asked. */
    private long tick = 120_000;

    @BeforeEach
    void setUp() {
        functions.add(managed("f", "docker", limits("0.5", 256)));
    }

    @AfterEach
    void tearDown() {
        producer.close();
    }

    @Test
    void replicasAreAddedUp() {
        answers.put("f", available(used("a", 1, 100), used("b", 0.5, 300)));
        read("f");
        answers.put("f", available(used("a", 1.5, 100), used("b", 3.5, 300)));

        assertThat(read("f")).isEqualTo(Map.of(CPU, new Sample(3.5, true), MEMORY, new Sample(400, false),
                MEMORY_MAX, new Sample(300, false), MEASURED, new Sample(2, false),
                CPU_LIMIT, new Sample(0.5, false), MEMORY_LIMIT, new Sample(256 * 1024 * 1024, false)));
        assertThat(published("f")).isEqualTo(Map.of(CPU, 3.5, MEMORY, 400.0, MEMORY_MAX, 300.0, MEASURED, 2.0,
                CPU_LIMIT, 0.5, MEMORY_LIMIT, 256.0 * 1024 * 1024));
    }

    /** After a restart Prometheus would add up again what the replicas still running had used before. */
    @Test
    void whatWasUsedBeforeTheFirstReadingIsNotCounted() {
        answers.put("f", available(used("a", 1010, 1)));
        assertThat(cpu("f")).isZero();
        answers.put("f", available(used("a", 1025, 1), used("b", 2, 1)));
        assertThat(cpu("f")).isEqualTo(17);
    }

    @Test
    void theTotalNeverGoesDown() {
        answers.put("f", available(used("a", 10, 1), used("b", 5, 1)));
        assertThat(cpu("f")).isZero();
        // b restarted, c is new, a went on.
        answers.put("f", available(used("a", 11, 1), used("b", 2, 1), used("c", 4, 1)));
        assertThat(cpu("f")).isEqualTo(1 + 2 + 4);
        // a is gone.
        answers.put("f", available(used("b", 3, 1), used("c", 4, 1)));
        assertThat(cpu("f")).isEqualTo(8);
        answers.put("f", available());
        assertThat(cpu("f")).isEqualTo(8);
    }

    @Test
    void aFunctionScaledToZeroUsesNoMemory() {
        answers.put("f", available(used("a", 4, 700)));
        read("f");
        answers.put("f", available(used("a", 10, 700)));
        read("f");
        answers.put("f", available());

        assertThat(read("f")).containsEntry(MEMORY, new Sample(0, false)).containsEntry(MEMORY_MAX, new Sample(0, false))
                .containsEntry(MEASURED, new Sample(0, false)).containsEntry(CPU, new Sample(6, true));
    }

    @Test
    void aMissingReplicaMakesTheReadingUnknownAndTheNextOneMakesUpForIt() {
        answers.put("f", available(used("a", 10, 700), used("b", 10, 700)));
        read("f");

        answers.put("f", new FunctionUsage(Status.PARTIAL, "b is not running", List.of(used("a", 12, 700))));
        assertThat(read("f")).containsOnlyKeys(CPU_LIMIT, MEMORY_LIMIT);
        assertThat(published("f")).containsEntry(CPU, 0.0).containsEntry(MEASURED, 1.0)
                .containsEntry(MEMORY, Double.NaN).containsEntry(MEMORY_MAX, Double.NaN);

        answers.put("f", FunctionUsage.unavailable("Docker is down"));
        assertThat(read("f")).containsOnlyKeys(CPU_LIMIT, MEMORY_LIMIT);
        assertThat(published("f")).containsEntry(CPU, 0.0).containsEntry(MEASURED, 0.0);

        answers.put("f", available(used("a", 15, 700), used("b", 11, 700)));
        assertThat(cpu("f")).isEqualTo(6);
    }

    @Test
    void aTotalNeverReadIsNotZero() {
        answers.put("f", FunctionUsage.unavailable("Docker is down"));
        read("f");
        assertThat(published("f")).doesNotContainKey(CPU).containsEntry(MEASURED, 0.0);
    }

    @Test
    void aBackendThatDoesNotMeasureIsUnavailable() {
        functions.add(managed("g", "other", null));
        assertThat(read("g")).isEmpty();
        assertThat(published("g")).isEqualTo(Map.of(MEMORY, Double.NaN, MEMORY_MAX, Double.NaN, MEASURED, 0.0));
    }

    @Test
    void limitsFollowTheOnesInForce() {
        answers.put("f", available());
        functions.set(0, functions.getFirst().withLimits(new ResourceQuantity(new BigDecimal("2"), null)));
        assertThat(read("f")).containsEntry(CPU_LIMIT, new Sample(2, false))
                .containsEntry(MEMORY_LIMIT, new Sample(256 * 1024 * 1024, false));

        functions.set(0, managed("f", "docker", null));
        assertThat(read("f")).doesNotContainKeys(CPU_LIMIT, MEMORY_LIMIT);
        assertThat(published("f")).doesNotContainKeys(CPU_LIMIT, MEMORY_LIMIT).containsKey(MEMORY);
    }

    @Test
    void aRemovedFunctionLeavesNothing() {
        answers.put("f", available(used("a", 1, 1)));
        read("f");
        functions.clear();
        assertThat(read(producer)).isEmpty();
        assertThat(registry.getMeters()).isEmpty();
    }

    @Test
    void functionsThatRunElsewhereAreIgnored() {
        functions.set(0, RegisteredFunction.nonManaged(new FunctionSpec("f", "f", null, Map.of(), null, 1000, 4, 10, 0,
                "http://somewhere", ExecutionMode.EXTERNAL, null, null, null)));
        assertThat(read(producer)).isEmpty();
        assertThat(asked).isEmpty();
        assertThat(registry.getMeters()).isEmpty();
    }

    @Test
    void fourFunctionsAreReadAtATime() {
        var together = new CyclicBarrier(4);
        functions.clear();
        Stream.of("a", "b", "c", "d").forEach(name -> functions.add(managed(name, "docker", null)));
        try (var parallel = new FunctionUsageProducer(registry, () -> functions, Map.of("docker", (_, _) -> {
            try {
                together.await(5, TimeUnit.SECONDS);
                return available(used("x", 1, 1));
            } catch (Exception _) {
                return FunctionUsage.unavailable("alone");
            }
        }))) {
            assertThat(read(parallel).keySet()).filteredOn(series -> series.name().equals(CPU)).hasSize(4);
        }
    }

    @Test
    void aProviderThatNeverAnswersOnlyLosesItsOwnReading() {
        functions.add(managed("stuck", "docker", null));
        var release = new CountDownLatch(1);
        var calls = new ConcurrentHashMap<String, Integer>();
        try (var bounded = new FunctionUsageProducer(registry, () -> functions, Map.of("docker", (name, timeout) -> {
            calls.merge(name, 1, Integer::sum);
            if (name.equals("stuck")) {
                awaitUninterruptibly(release);
            }
            return available(used("a", 1, 1));
        }), Duration.ofMillis(200))) {
            for (int reading = 0; reading < 3; reading++) {
                long start = System.nanoTime();
                var samples = read(bounded);
                assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
                assertThat(samples).containsKey(new Series(CPU, Map.of("function", "f")))
                        .doesNotContainKey(new Series(CPU, Map.of("function", "stuck")));
            }
            assertThat(calls).isEqualTo(Map.of("f", 3, "stuck", 1));
            release.countDown();
        }
    }

    /** The total is right whenever it is read, but a row says exactly from when to when. */
    @Test
    void whatWasMeasuredAtAnotherMomentIsPublishedAndWaitsForTheNextMeasurement() {
        long first = tick;
        answers.put("f", available(measured("a", -3, 10, 100)));
        var reading = producer.read(tick);
        assertThat(reading.known().get(first)).containsOnlyKeys(series(CPU_LIMIT), series(MEMORY_LIMIT));
        assertThat(reading.awaited()).isEqualTo(Map.of(series(CPU), first, series(MEMORY), first,
                series(MEMORY_MAX), first, series(MEASURED), first));
        assertThat(published("f")).containsEntry(CPU, 0.0).containsEntry(MEMORY, 100.0).containsEntry(MEASURED, 1.0);

        tick += 3;
        answers.put("f", available(measured("a", -3, 25, 400)));
        reading = producer.read(tick);
        assertThat(reading.known().get(first)).isEqualTo(Map.of(series(CPU), new Sample(3, true),
                series(MEMORY), new Sample(160, false), series(MEMORY_MAX), new Sample(160, false),
                series(MEASURED), new Sample(1, false)));
        assertThat(reading.awaited()).containsEntry(series(CPU), tick);
        assertThat(published("f")).containsEntry(CPU, 15.0).containsEntry(MEMORY, 400.0);
    }

    @Test
    void aFailedReadingLeavesTheTickBeforeWaiting() {
        long first = tick;
        answers.put("f", available(measured("a", -3, 10, 100)));
        producer.read(tick);
        tick += 3;
        answers.put("f", FunctionUsage.unavailable("no answer"));
        assertThat(producer.read(tick).awaited()).containsEntry(series(CPU), first);
        tick += 3;
        answers.put("f", available(measured("a", -3, 40, 100)));
        var reading = producer.read(tick);

        assertThat(reading.known().get(first)).containsEntry(series(CPU), new Sample(3, true));
        assertThat(reading.known()).doesNotContainKey(first + 3);
        assertThat(reading.awaited()).containsEntry(series(CPU), tick);
    }

    /** Rows end where the oldest unknown tick is, so it cannot be waited for without end. */
    @Test
    void aTickIsUnknownAfterHalfAMinuteWithoutAMeasurement() {
        var stuck = measured("a", -3, 10, 100);
        answers.put("f", available(stuck));
        long first = tick;
        assertThat(producer.read(first).awaited()).containsEntry(series(CPU), first);
        assertThat(producer.read(first + 3).awaited()).containsEntry(series(CPU), first);
        var reading = producer.read(first + 6);
        assertThat(reading.awaited()).containsEntry(series(CPU), first + 3);
        assertThat(reading.known()).containsOnlyKeys(first + 6);
    }

    @Test
    void aClockSetBackLeavesNoTickWaitingInTheFuture() {
        answers.put("f", available(measured("a", -3, 10, 100)));
        producer.read(tick);
        tick -= 720;
        answers.put("f", available(measured("a", -3, 11, 100)));
        assertThat(producer.read(tick).awaited()).containsEntry(series(CPU), tick);
        assertThat(published("f")).containsEntry(CPU, 1.0);
    }

    @Test
    void onlyWhatIsKeptIsKnownOrAwaited() {
        answers.put("f", available(measured("a", -3, 10, 100)));
        var reading = producer.read(tick).only(Set.of(CPU, CPU_LIMIT));
        assertThat(reading.known().get(tick)).containsOnlyKeys(series(CPU_LIMIT));
        assertThat(reading.awaited()).containsOnlyKeys(series(CPU));
    }

    @Test
    void aProviderThatThrowsIsUnavailable() {
        try (var failing = new FunctionUsageProducer(registry, () -> functions, Map.of("docker", (_, _) -> {
            throw new IllegalStateException("bug");
        }))) {
            assertThat(read(failing)).hasSize(2);
        }
        assertThat(published("f")).containsEntry(MEMORY, Double.NaN);
    }

    private double cpu(String function) {
        double inHistory = read(function).get(CPU).value();
        assertThat(published(function)).containsEntry(CPU, inHistory);
        return inHistory;
    }

    private Map<String, Sample> read(String function) {
        var found = new HashMap<String, Sample>();
        read(producer).forEach((series, sample) -> {
            if (series.labels().equals(Map.of("function", function))) {
                found.put(series.name(), sample);
            }
        });
        return found;
    }

    /** What is known at once of the moment it is asked for. */
    private Map<Series, Sample> read(FunctionUsageProducer from) {
        var known = from.read(tick).known().get(tick);
        tick += 3;
        return known;
    }

    private Map<String, Double> published(String function) {
        return registry.getMeters().stream().filter(meter -> function.equals(meter.getId().getTag("function")))
                .collect(Collectors.toMap(meter -> meter.getId().getName(), FunctionUsageProducerTest::value));
    }

    private static Series series(String name) {
        return new Series(name, Map.of("function", "f"));
    }

    private static double value(Meter meter) {
        return meter.measure().iterator().next().getValue();
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        while (true) {
            try {
                latch.await();
                return;
            } catch (InterruptedException _) {
                // A provider stuck in the kernel does not listen either.
            }
        }
    }

    private static FunctionUsage available(ReplicaUsage... replicas) {
        return new FunctionUsage(Status.AVAILABLE, null, List.of(replicas));
    }

    private ReplicaUsage used(String replica, double cpuSeconds, long memoryBytes) {
        return measured(replica, 0, cpuSeconds, memoryBytes);
    }

    private ReplicaUsage measured(String replica, int secondsLater, double cpuSeconds, long memoryBytes) {
        return new ReplicaUsage(replica, MetricHistory.at(tick).plusSeconds(secondsLater), cpuSeconds, memoryBytes);
    }

    private static ResourceSpec limits(String cpu, int memoryMiB) {
        return new ResourceSpec(null, new ResourceQuantity(new BigDecimal(cpu), memoryMiB));
    }

    private static RegisteredFunction managed(String name, String backend, ResourceSpec resources) {
        return new RegisteredFunction(new FunctionSpec(name, name, null, Map.of(), resources, 1000, 4, 10, 0, null,
                ExecutionMode.DEPLOYMENT, null, null, null),
                new DeploymentMetadata(ExecutionMode.DEPLOYMENT, ExecutionMode.DEPLOYMENT, backend, null, null,
                        Map.of(), 1, null, null));
    }
}
