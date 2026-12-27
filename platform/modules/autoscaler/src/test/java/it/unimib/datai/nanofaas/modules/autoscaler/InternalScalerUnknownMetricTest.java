package it.unimib.datai.nanofaas.modules.autoscaler;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.RuntimeMode;
import it.unimib.datai.nanofaas.common.model.ScalingConfig;
import it.unimib.datai.nanofaas.common.model.ScalingMetric;
import it.unimib.datai.nanofaas.common.model.ScalingStrategy;
import it.unimib.datai.nanofaas.controlplane.registry.ManagedDeploymentCoordinator;
import it.unimib.datai.nanofaas.controlplaneapi.capacity.WorkloadMetricsSource;
import it.unimib.datai.nanofaas.controlplaneapi.deployment.ReplicaObservation;
import it.unimib.datai.nanofaas.controlplaneapi.registry.DeploymentMetadata;
import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;
import it.unimib.datai.nanofaas.deploymentproviderapi.ReplicaStatus;
import it.unimib.datai.nanofaas.executionruntimeapi.FunctionGeneration;
import it.unimib.datai.nanofaas.metricsapi.MetricReading;
import it.unimib.datai.nanofaas.metricsapi.Sample;
import it.unimib.datai.nanofaas.metricsapi.Series;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** After a restart nobody knows the request rate yet: a busy function must keep its replicas. */
class InternalScalerUnknownMetricTest {
    private static final ScalingMetric RPS = new ScalingMetric("rps", "10", null);
    private static final ScalingMetric QUEUE = new ScalingMetric("queue_depth", "5", null);

    private final ManagedDeploymentCoordinator deployments = mock(ManagedDeploymentCoordinator.class);
    private final WorkloadMetricsSource workload = mock(WorkloadMetricsSource.class);
    private final WakeUpTestResources wakeUpResources = new WakeUpTestResources();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final MutableClock clock = new MutableClock(1_700_000_000_000L);
    private double dispatched = 1_000;

    @BeforeEach
    void fiveReplicasWithRequestsInFlight() {
        when(deployments.generationOf(any())).thenReturn(wakeUpResources.generation("echo"));
        when(deployments.setReplicas(any(FunctionGeneration.class), any(), anyInt())).thenReturn(true);
        when(deployments.observeReplicaStatus(any()))
                .thenReturn(ReplicaObservation.fresh(new ReplicaStatus(5, 5), Instant.EPOCH));
        when(workload.inFlight("echo")).thenReturn(20);
    }

    @AfterEach
    void close() {
        wakeUpResources.close();
    }

    @Test
    void theFirstCycleDoesNotRemoveReplicas() {
        InternalScaler scaler = scaler(RPS);

        cycle(scaler, 0);
        verify(deployments, never()).setReplicas(any(FunctionGeneration.class), any(), anyInt());
        assertThat(registry.find("function_scaling_desired_replicas").gauge()).as("nothing was decided").isNull();

        // 4 a second over 5 replicas at 10 each: known, but the callers may still be coming back.
        for (int seconds = 5; seconds < 60; seconds += 5) {
            cycle(scaler, 20);
        }
        verify(deployments, never()).setReplicas(any(FunctionGeneration.class), any(), anyInt());
        assertThat(registry.get("function_scaling_desired_replicas").gauge().value()).isEqualTo(2);

        cycle(scaler, 20);
        verify(deployments).setReplicas(any(FunctionGeneration.class), any(), eq(2));
    }

    @Test
    void callersThatComeBackLaterFindTheReplicas() {
        InternalScaler scaler = scaler(RPS);

        for (int requests : new int[] {0, 0, 0, 50, 50}) {
            cycle(scaler, requests);
        }

        verify(deployments, never()).setReplicas(any(FunctionGeneration.class), any(), anyInt());
    }

    /** What a restart looks like: the first observation of the replicas is not back yet. */
    @Test
    void soItIsWhenTheFirstCycleCannotSeeTheReplicas() {
        when(deployments.observeReplicaStatus(any()))
                .thenReturn(ReplicaObservation.unavailable(Instant.EPOCH, "not read yet"))
                .thenReturn(ReplicaObservation.fresh(new ReplicaStatus(5, 5), Instant.EPOCH));
        InternalScaler scaler = scaler(RPS);

        for (int requests : new int[] {0, 0, 0, 50, 50}) {
            cycle(scaler, requests);
        }

        verify(deployments, never()).setReplicas(any(FunctionGeneration.class), any(), anyInt());
    }

    @Test
    void whatIsKnownMayStillAskForMore() {
        when(workload.queueDepth("echo")).thenReturn(8);

        cycle(scaler(RPS, QUEUE), 0);

        verify(deployments).setReplicas(any(FunctionGeneration.class), any(), eq(8));
    }

    @Test
    void whatIsKnownCannotAskForLess() {
        cycle(scaler(RPS, QUEUE), 0);

        verify(deployments, never()).setReplicas(any(FunctionGeneration.class), any(), anyInt());
    }

    @Test
    void noRequestAtAllIsKnown() {
        InternalScaler scaler = scaler(RPS);
        for (int seconds = 0; seconds <= 60; seconds += 5) {
            cycle(scaler, 0);
        }

        verify(deployments).setReplicas(any(FunctionGeneration.class), any(), eq(1));
    }

    private void cycle(InternalScaler scaler, int requests) {
        dispatched += requests;
        clock.advanceMillis(5_000);
        scaler.scalingLoop();
    }

    private InternalScaler scaler(ScalingMetric... metrics) {
        var spec = new FunctionSpec("echo", "image:latest", List.of(), Map.of(), null, 30000, 4, 100, 3,
                "http://fn-echo.default.svc:8080/invoke", ExecutionMode.DEPLOYMENT, RuntimeMode.HTTP, null,
                new ScalingConfig(ScalingStrategy.INTERNAL, 1, 10, List.of(metrics)));
        var function = new RegisteredFunction(spec,
                new DeploymentMetadata(ExecutionMode.DEPLOYMENT, ExecutionMode.DEPLOYMENT, "k8s", null));
        var decisions = new ScalingDecisionMetrics(registry);
        decisions.register("echo");
        var reader = new ScalingMetricsReader(workload, names -> new MetricReading(
                clock.instant().toEpochMilli() * 1_000_000, Map.of("echo", 1L), Map.of(
                new Series("function_dispatch_total", Map.of("function", "echo")), new Sample(dispatched, true))));
        return new InternalScaler(() -> List.of(function), reader, deployments, new ScalingProperties(5000L, 1, 10),
                new ColdStartTracker(), wakeUpResources.coordinator(), decisions, clock.instantSource());
    }
}
