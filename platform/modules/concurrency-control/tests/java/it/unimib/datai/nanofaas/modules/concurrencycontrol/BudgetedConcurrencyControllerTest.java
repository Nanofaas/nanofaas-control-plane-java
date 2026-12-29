package it.unimib.datai.nanofaas.modules.concurrencycontrol;

import it.unimib.datai.nanofaas.common.model.ConcurrencyControlMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.controlplane.service.RecordingWorkloadMetricsSource;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static it.unimib.datai.nanofaas.modules.concurrencycontrol.ConcurrencySpecs.budgetedControl;
import static it.unimib.datai.nanofaas.modules.concurrencycontrol.ConcurrencySpecs.spec;
import static org.assertj.core.api.Assertions.assertThat;

class BudgetedConcurrencyControllerTest {

    private final RecordingMetricsSource metricsSource = new RecordingMetricsSource();
    private final io.micrometer.core.instrument.simple.SimpleMeterRegistry concurrencyRegistry =
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
    private final ConcurrencyControlMetrics concurrencyMetrics =
            new ConcurrencyControlMetrics(concurrencyRegistry);
    private final BudgetedConcurrencyController controller = new BudgetedConcurrencyController();

    private static BudgetedConcurrencyController.FunctionObservation observation(
            FunctionSpec spec, int inFlight, double meanMs, double perSecond) {
        return new BudgetedConcurrencyController.FunctionObservation(
                spec, inFlight, new LatencyInterval(meanMs, perSecond));
    }

    @Test
    void theLimitsNeverAddUpToMoreThanTheBudget() {
        FunctionSpec a = spec("a", 64, budgetedControl(100, 1));
        FunctionSpec b = spec("b", 64, budgetedControl(100, 1));
        List<BudgetedConcurrencyController.FunctionObservation> first = List.of(
                observation(a, 8, 0, 0), observation(b, 8, 0, 0));

        controller.apply(first, 20, metricsSource, concurrencyMetrics);
        // Both inside their SLO and both busy enough for the knee to be well above the budget,
        // so the budget is what binds rather than the knee.
        for (int round = 0; round < 5; round++) {
            controller.apply(
                    List.of(observation(a, 8, 5, 20_000), observation(b, 8, 5, 20_000)),
                    20,
                    metricsSource, concurrencyMetrics);
        }

        assertThat(metricsSource.effective.values().stream().mapToInt(Integer::intValue).sum())
                .isLessThanOrEqualTo(20);
    }

    @Test
    void aStricterSloIsServedBeforeALooserOneWhenTheBudgetIsShort() {
        FunctionSpec gold = spec("gold", 64, budgetedControl(50, 4));
        FunctionSpec bulk = spec("bulk", 64, budgetedControl(50, 1));
        controller.apply(List.of(observation(gold, 8, 0, 0), observation(bulk, 8, 0, 0)), 16,
                metricsSource, concurrencyMetrics);

        // Both want far more than 16 between them, so the weights are what decides.
        for (int round = 0; round < 5; round++) {
            controller.apply(
                    List.of(
                            observation(gold, 8, 5, 20_000),
                            observation(bulk, 8, 5, 20_000)),
                    16,
                    metricsSource, concurrencyMetrics);
        }

        assertThat(metricsSource.effective.get("gold"))
                .isGreaterThan(metricsSource.effective.get("bulk"));
    }

    @Test
    void everyFunctionKeepsALimitItCanServeWith() {
        FunctionSpec a = spec("a", 64, budgetedControl(100, 1));
        FunctionSpec b = spec("b", 64, budgetedControl(100, 50));

        controller.apply(List.of(observation(a, 1, 0, 0), observation(b, 1, 0, 0)), 4,
                metricsSource, concurrencyMetrics);

        assertThat(metricsSource.effective.values()).allSatisfy(
                limit -> assertThat(limit).isGreaterThanOrEqualTo(1));
    }

    @Test
    void publishesTheModeSoTheLimitCanBeAttributed() {
        FunctionSpec a = spec("a", 64, budgetedControl(100, 1));

        controller.apply(List.of(observation(a, 2, 0, 0)), 32,
                metricsSource, concurrencyMetrics);

        assertThat(concurrencyRegistry.get("function_concurrency_controller_mode")
                .tags("function", "a", "mode", ConcurrencyControlMode.BUDGETED.name())
                .gauge().value()).isEqualTo(1.0);
    }

    @Test
    void aFunctionThatSlowsDownGivesRoomBackToTheOthers() {
        // The property the mode exists for: one function's trouble becomes another's capacity,
        // decided in one place instead of discovered through interference.
        FunctionSpec a = spec("a", 64, budgetedControl(100, 1));
        FunctionSpec b = spec("b", 64, budgetedControl(100, 1));
        controller.apply(List.of(observation(a, 8, 0, 0), observation(b, 8, 0, 0)), 24,
                metricsSource, concurrencyMetrics);
        controller.apply(
                List.of(observation(a, 8, 20, 200), observation(b, 8, 20, 200)),
                24,
                metricsSource, concurrencyMetrics);
        int bBefore = metricsSource.effective.get("b");

        // `a` is now far outside its SLO while `b` is well inside it.
        controller.apply(
                List.of(observation(a, 8, 600, 200), observation(b, 8, 20, 200)),
                24,
                metricsSource, concurrencyMetrics);

        assertThat(metricsSource.effective.get("a")).isLessThan(metricsSource.effective.get("b"));
        assertThat(metricsSource.effective.get("b")).isGreaterThanOrEqualTo(bBefore);
    }

    private static final class RecordingMetricsSource implements RecordingWorkloadMetricsSource {
        private final Map<String, Integer> effective = new HashMap<>();

        @Override
        public int queueDepth(String functionName) {
            return 0;
        }

        @Override
        public int inFlight(String functionName) {
            return 0;
        }

        @Override
        public void setEffectiveConcurrency(String functionName, int value) {
            effective.put(functionName, value);
        }
    }
}
