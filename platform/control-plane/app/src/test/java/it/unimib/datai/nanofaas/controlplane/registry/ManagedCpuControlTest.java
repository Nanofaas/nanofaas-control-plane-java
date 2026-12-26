package it.unimib.datai.nanofaas.controlplane.registry;

import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.controlplane.deployment.ReplicaStatusSnapshot;
import it.unimib.datai.nanofaas.controlplaneapi.deployment.ManagedDeploymentTarget;
import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;
import it.unimib.datai.nanofaas.controlplaneapi.registry.ReplicaOwnershipException;
import it.unimib.datai.nanofaas.deploymentproviderapi.CpuStatus;
import it.unimib.datai.nanofaas.deploymentproviderapi.ManagedDeploymentProvider;
import it.unimib.datai.nanofaas.deploymentproviderapi.ProvisionResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;

import static it.unimib.datai.nanofaas.controlplane.registry.DesiredCpuTest.cpu;
import static it.unimib.datai.nanofaas.controlplane.registry.DesiredCpuTest.managed;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The one way a CPU limit reaches a backend: fenced, validated and saved before it is applied. */
class ManagedCpuControlTest {
    private final ManagedDeploymentProvider provider = DesiredCpuTest.provider();
    private final FunctionRegistry registry = spy(RegistryFixtures.registry());
    private final FunctionCapacityRegistry capacities = new FunctionCapacityRegistry();
    private final FunctionOperationLocks locks = new FunctionOperationLocks();
    private final ManagedDeploymentCoordinator coordinator = new ManagedDeploymentCoordinator(
            DesiredCpuTest.resolver(provider), registry, locks, capacities,
            ReplicaStatusSnapshot.withoutRefreshCapacity(InstantSource.system()));
    private final FunctionService service = RegistryFixtures.functionService(registry,
            new FunctionDefaults(1_000, 1, 1, 0), _ -> { }, List.of(), DesiredCpuTest.resolver(provider), locks, coordinator);
    private final ManagedDeploymentTarget target = new ManagedDeploymentTarget("fn", "local");

    @BeforeEach
    void setUp() {
        when(provider.supportsCpuControl()).thenReturn(true);
        capacities.register("fn", 4);
        registry.put(managed("fn"));
    }

    @Test
    void theLimitIsSavedBeforeItIsApplied() {
        assertThat(coordinator.setCpu(capacities.activeGeneration("fn"), target, cpu("1.50"))).isTrue();

        var order = inOrder(registry, provider);
        order.verify(registry).put(argThat((RegisteredFunction function) ->
                cpu("1.5").equals(function.deploymentMetadata().desiredCpu())));
        order.verify(provider).setCpu("fn", cpu("1.5"));
    }

    @Test
    void aDecisionForAReplacedRegistrationIsNotApplied() {
        var retired = capacities.activeGeneration("fn");
        capacities.remove("fn");
        capacities.register("fn", 4);

        assertThat(coordinator.setCpu(retired, target, cpu("2"))).isFalse();
        assertUntouched();
    }

    @Test
    void aFunctionOnAnotherBackendIsNotTouched() {
        assertThat(coordinator.setCpu(capacities.activeGeneration("fn"),
                new ManagedDeploymentTarget("fn", "k8s"), cpu("2"))).isFalse();
        assertUntouched();
    }

    @Test
    void aReplicaLeaseRefusesTheChange() {
        var generation = capacities.activeGeneration("fn");
        assertThat(coordinator.acquireReplicaLease(generation, "one-shot", Duration.ofMinutes(1))).isPresent();

        assertThatThrownBy(() -> coordinator.setCpu(generation, target, cpu("2")))
                .isInstanceOf(ReplicaOwnershipException.class);
        assertThatThrownBy(() -> service.setCpu("fn", cpu("2"))).isInstanceOf(ReplicaOwnershipException.class);
        assertUntouched();
    }

    @Test
    void aBackendWithoutSupportRefusesBeforeAnythingIsSaved() {
        when(provider.supportsCpuControl()).thenReturn(false);

        assertThatThrownBy(() -> service.setCpu("fn", cpu("2"))).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> service.getCpuStatus("fn")).isInstanceOf(UnsupportedOperationException.class);
        assertUntouched();
    }

    @Test
    void anInvalidLimitIsRefusedBeforeAnythingIsSaved() {
        // 0.25 is the declared request.
        for (String limit : List.of("0", "-1", "0.25", "1.0001")) {
            assertThatIllegalArgumentException().isThrownBy(() -> service.setCpu("fn", cpu(limit)));
        }
        assertUntouched();
    }

    /** Saved, it would fail every replica started later, and with them the restore after a restart. */
    @Test
    void aLimitTheBackendCanNeverApplyIsRefusedBeforeAnythingIsSaved() {
        doThrow(new IllegalArgumentException("above the host's CPUs")).when(provider).validateCpu(cpu("8"));

        assertThatIllegalArgumentException().isThrownBy(() -> service.setCpu("fn", cpu("8")));
        assertUntouched();
    }

    @Test
    void aFunctionWithoutADeclaredLimitIsRefused() {
        registry.put(new RegisteredFunction(managed("fn").spec().withResources(null), managed("fn").deploymentMetadata()));

        assertThatIllegalArgumentException().isThrownBy(() -> service.setCpu("fn", cpu("2")));
        assertThatIllegalArgumentException().isThrownBy(() -> service.getCpuStatus("fn"));
        verify(provider, never()).setCpu(any(), any());
    }

    @Test
    void theSameRequestAfterAFailureIsAppliedAgainWithoutAnotherCatalogWrite() {
        doThrow(new IllegalStateException("runtime down")).doNothing().when(provider).setCpu("fn", cpu("2"));

        assertThatThrownBy(() -> service.setCpu("fn", cpu("2"))).hasMessage("runtime down");
        assertThat(desiredCpu()).isEqualTo(cpu("2"));
        assertThat(service.setCpu("fn", cpu("2"))).contains(cpu("2"));

        verify(provider, times(2)).setCpu("fn", cpu("2"));
        verify(registry, times(1)).put(argThat((RegisteredFunction function) ->
                function.deploymentMetadata().desiredCpu() != null));
    }

    @Test
    void scalingAfterwardsKeepsTheLimit() {
        service.setCpu("fn", cpu("2"));
        service.setReplicas("fn", 3);

        assertThat(desiredCpu()).isEqualTo(cpu("2"));
        verify(provider).setReplicas("fn", 3);
    }

    /** The backend is already gone when the catalog refuses the delete: what is rebuilt is what ran. */
    @Test
    void aRemovalThatCannotBeSavedRebuildsTheReplicasWithTheirLimit() {
        service.setCpu("fn", cpu("2"));
        doThrow(new IllegalStateException("disk full")).when(registry).removeRegistered("fn");
        when(provider.reconcile(any(), anyInt(), any())).thenReturn(new ProvisionResult(null, "local", Map.of()));

        assertThatThrownBy(() -> service.remove("fn")).hasStackTraceContaining("disk full");

        verify(provider).reconcile(argThat(spec -> cpu("2").equals(spec.resources().limits().cpu())), anyInt(), any());
        assertThat(service.get("fn").orElseThrow().resources().limits().cpu()).isEqualTo(cpu("1"));
    }

    /** The unfinished rollout is retried with the same PATCH, which must reach the backend again. */
    @Test
    void neitherCpuNorScaleCancelsAnUnfinishedUpdate() {
        var update = new FunctionUpdateRequest(null, null, null, null, "img:2", null);
        doThrow(new IllegalStateException("half rolled out")).doNothing().when(provider).updateSpec(any());
        assertThatThrownBy(() -> service.update("fn", update)).isInstanceOf(FunctionApplicationPendingException.class);

        service.setCpu("fn", cpu("2"));
        service.setReplicas("fn", 3);
        assertThat(service.updatePending("fn")).isTrue();
        assertThat(service.update("fn", update)).isPresent();

        verify(provider, times(2)).updateSpec(argThat(spec -> "img:2".equals(spec.image())));
        assertThat(service.updatePending("fn")).isFalse();
    }

    @Test
    void theStatusIsTheOneTheBackendReports() {
        when(provider.getCpuStatus("fn")).thenReturn(new CpuStatus(cpu("2"), 3, 1));

        assertThat(service.getCpuStatus("fn")).contains(new CpuStatus(cpu("2"), 3, 1));
        assertThat(coordinator.getCpuStatus(target)).isEqualTo(new CpuStatus(cpu("2"), 3, 1));
    }

    @Test
    void unknownAndUnmanagedFunctions() {
        registry.put(RegisteredFunction.nonManaged(managed("external").spec()
                .withEndpoint("http://external", ExecutionMode.EXTERNAL)));

        assertThat(service.setCpu("missing", cpu("2"))).isEmpty();
        assertThat(service.getCpuStatus("missing")).isEmpty();
        assertThatIllegalArgumentException().isThrownBy(() -> service.setCpu("external", cpu("2")));
        assertThatIllegalArgumentException().isThrownBy(() -> service.getCpuStatus("external"));
    }

    private void assertUntouched() {
        assertThat(desiredCpu()).isNull();
        verify(provider, never()).setCpu(any(), any());
    }

    private BigDecimal desiredCpu() {
        return registry.getRegistered("fn").orElseThrow().deploymentMetadata().desiredCpu();
    }
}
