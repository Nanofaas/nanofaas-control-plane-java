package it.unimib.datai.nanofaas.controlplane.registry;

import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.ResourceQuantity;
import it.unimib.datai.nanofaas.common.model.ResourceSpec;
import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.controlplane.deployment.ReplicaStatusSnapshot;
import it.unimib.datai.nanofaas.controlplaneapi.deployment.ManagedDeploymentTarget;
import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;
import it.unimib.datai.nanofaas.controlplaneapi.registry.ReplicaOwnershipException;
import it.unimib.datai.nanofaas.deploymentproviderapi.ManagedDeploymentProvider;
import it.unimib.datai.nanofaas.deploymentproviderapi.ProvisionResult;
import it.unimib.datai.nanofaas.deploymentproviderapi.ResourceStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;

import static it.unimib.datai.nanofaas.controlplane.registry.DesiredLimitsTest.cpu;
import static it.unimib.datai.nanofaas.controlplane.registry.DesiredLimitsTest.managed;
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

/** The one way new limits reach a backend: fenced, validated and saved before they are applied. */
class ManagedResourceControlTest {
    private final ManagedDeploymentProvider provider = DesiredLimitsTest.provider();
    private final FunctionRegistry registry = spy(RegistryFixtures.registry());
    private final FunctionCapacityRegistry capacities = new FunctionCapacityRegistry();
    private final FunctionOperationLocks locks = new FunctionOperationLocks();
    private final ManagedDeploymentCoordinator coordinator = new ManagedDeploymentCoordinator(
            DesiredLimitsTest.resolver(provider), registry, locks, capacities,
            ReplicaStatusSnapshot.withoutRefreshCapacity(InstantSource.system()));
    private final FunctionService service = RegistryFixtures.functionService(registry,
            new FunctionDefaults(1_000, 1, 1, 0), _ -> { }, List.of(), DesiredLimitsTest.resolver(provider), locks, coordinator);
    private final ManagedDeploymentTarget target = new ManagedDeploymentTarget("fn", "local");

    @BeforeEach
    void setUp() {
        when(provider.supportsResourceControl()).thenReturn(true);
        capacities.register("fn", 4);
        registry.put(managed("fn"));
    }

    @Test
    void theLimitIsSavedBeforeItIsApplied() {
        assertThat(coordinator.setResources(capacities.activeGeneration("fn"), target, limits("1.50", null))).isTrue();

        var order = inOrder(registry, provider);
        order.verify(registry).put(argThat((RegisteredFunction function) ->
                cpu("1.5").equals(function.deploymentMetadata().desiredCpu())));
        order.verify(provider).setResources("fn", limits("1.5", 256));
    }

    @Test
    void aDecisionForAReplacedRegistrationIsNotApplied() {
        var retired = capacities.activeGeneration("fn");
        capacities.remove("fn");
        capacities.register("fn", 4);

        assertThat(coordinator.setResources(retired, target, limits("2", null))).isFalse();
        assertUntouched();
    }

    @Test
    void aFunctionOnAnotherBackendIsNotTouched() {
        assertThat(coordinator.setResources(capacities.activeGeneration("fn"),
                new ManagedDeploymentTarget("fn", "k8s"), limits("2", null))).isFalse();
        assertUntouched();
    }

    @Test
    void aReplicaLeaseRefusesTheChange() {
        var generation = capacities.activeGeneration("fn");
        assertThat(coordinator.acquireReplicaLease(generation, "one-shot", Duration.ofMinutes(1))).isPresent();

        var limits = limits("2", null);
        assertThatThrownBy(() -> coordinator.setResources(generation, target, limits))
                .isInstanceOf(ReplicaOwnershipException.class);
        assertThatThrownBy(() -> service.setResources("fn", limits)).isInstanceOf(ReplicaOwnershipException.class);
        assertUntouched();
    }

    @Test
    void aBackendWithoutSupportRefusesBeforeAnythingIsSaved() {
        when(provider.supportsResourceControl()).thenReturn(false);

        var limits = limits("2", null);
        assertThatThrownBy(() -> service.setResources("fn", limits)).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> service.getResourceStatus("fn")).isInstanceOf(UnsupportedOperationException.class);
        assertUntouched();
    }

    @Test
    void anInvalidLimitIsRefusedBeforeAnythingIsSaved() {
        // 0.25 is the declared request.
        for (String limit : List.of("0", "-1", "0.25", "1.0001")) {
            assertThatIllegalArgumentException().isThrownBy(() -> service.setResources("fn", limits(limit, null)));
        }
        assertUntouched();
    }

    /** Saved, it would fail every replica started later, and with them the restore after a restart. */
    @Test
    void aLimitTheBackendCanNeverApplyIsRefusedBeforeAnythingIsSaved() {
        doThrow(new IllegalArgumentException("above the host's CPUs")).when(provider).validateLimits("fn", limits("8", 256));

        assertThatIllegalArgumentException().isThrownBy(() -> service.setResources("fn", limits("8", null)));
        assertUntouched();
    }

    @Test
    void aFunctionWithoutADeclaredLimitIsRefused() {
        registry.put(new RegisteredFunction(managed("fn").spec().withResources(null), managed("fn").deploymentMetadata()));

        assertThatIllegalArgumentException().isThrownBy(() -> service.setResources("fn", limits("2", null)));
        assertThatIllegalArgumentException().isThrownBy(() -> service.getResourceStatus("fn"));
        verify(provider, never()).setResources(any(), any());
    }

    @Test
    void theSameRequestAfterAFailureIsAppliedAgainWithoutAnotherCatalogWrite() {
        doThrow(new IllegalStateException("runtime down")).doNothing().when(provider).setResources("fn", limits("2", 256));

        assertThatThrownBy(() -> service.setResources("fn", limits("2", null))).hasMessage("runtime down");
        assertThat(desiredCpu()).isEqualTo(cpu("2"));
        assertThat(service.setResources("fn", limits("2", null))).contains(limits("2", 256));

        verify(provider, times(2)).setResources("fn", limits("2", 256));
        verify(registry, times(1)).put(argThat((RegisteredFunction function) ->
                function.deploymentMetadata().desiredCpu() != null));
    }

    @Test
    void aLimitLeftOutReachesTheBackendAsItIsInForceAndNotAsDeclared() {
        assertThat(service.setResources("fn", limits(null, 512))).contains(limits("1", 512));
        assertThat(service.setResources("fn", limits("2", null))).contains(limits("2", 512));

        var order = inOrder(provider);
        order.verify(provider).setResources("fn", limits("1", 512));
        order.verify(provider).validateLimits("fn", limits("2", 512));
        order.verify(provider).setResources("fn", limits("2", 512));
        assertThat(service.get("fn").orElseThrow().resources()).isEqualTo(managed("fn").spec().resources());
    }

    /** Nothing is half accepted: with one invalid value the other is not saved either. */
    @Test
    void oneInvalidLimitRefusesBoth() {
        // 128 is the declared memory request.
        assertThatIllegalArgumentException().isThrownBy(() -> service.setResources("fn", limits("2", 128)));
        assertThatIllegalArgumentException().isThrownBy(() -> service.setResources("fn", limits("0", 512)));
        assertThatIllegalArgumentException().isThrownBy(() -> service.setResources("fn", limits(null, null)));
        assertUntouched();
    }

    @Test
    void aFunctionThatDeclaresOneLimitChangesThatOneAlone() {
        registry.put(new RegisteredFunction(managed("fn").spec().withResources(
                new ResourceSpec(null, new ResourceQuantity(null, 256))), managed("fn").deploymentMetadata()));
        when(provider.getResourceStatus("fn")).thenReturn(new ResourceStatus(limits(null, 512), 1, 1));

        assertThatIllegalArgumentException().isThrownBy(() -> service.setResources("fn", limits("2", 512)));
        assertThat(service.setResources("fn", limits(null, 512))).contains(limits(null, 512));
        assertThat(service.getResourceStatus("fn")).contains(new ResourceStatus(limits(null, 512), 1, 1));
        verify(provider, times(1)).setResources("fn", limits(null, 512));
    }

    @Test
    void scalingAfterwardsKeepsTheLimit() {
        service.setResources("fn", limits("2", null));
        service.setReplicas("fn", 3);

        assertThat(desiredCpu()).isEqualTo(cpu("2"));
        verify(provider).setReplicas("fn", 3);
    }

    /** The backend is already gone when the catalog refuses the delete: what is rebuilt is what ran. */
    @Test
    void aRemovalThatCannotBeSavedRebuildsTheReplicasWithTheirLimit() {
        service.setResources("fn", limits("2", null));
        doThrow(new IllegalStateException("disk full")).when(registry).removeRegistered("fn");
        when(provider.reconcile(any(), anyInt(), any())).thenReturn(new ProvisionResult(null, "local", Map.of()));

        assertThatThrownBy(() -> service.remove("fn")).hasStackTraceContaining("disk full");

        verify(provider).reconcile(argThat(spec -> cpu("2").equals(spec.resources().limits().cpu())), anyInt(), any());
        assertThat(service.get("fn").orElseThrow().resources().limits().cpu()).isEqualTo(cpu("1"));
    }

    /** The unfinished rollout is retried with the same PATCH, which must reach the backend again. */
    @Test
    void neitherLimitsNorScaleCancelAnUnfinishedUpdate() {
        var update = new FunctionUpdateRequest(null, null, null, null, "img:2", null);
        doThrow(new IllegalStateException("half rolled out")).doNothing().when(provider).updateSpec(any());
        assertThatThrownBy(() -> service.update("fn", update)).isInstanceOf(FunctionApplicationPendingException.class);

        service.setResources("fn", limits("2", null));
        service.setReplicas("fn", 3);
        assertThat(service.updatePending("fn")).isTrue();
        assertThat(service.update("fn", update)).isPresent();

        verify(provider, times(2)).updateSpec(argThat(spec -> "img:2".equals(spec.image())));
        assertThat(service.updatePending("fn")).isFalse();
    }

    @Test
    void theStatusIsTheOneTheBackendReports() {
        when(provider.getResourceStatus("fn")).thenReturn(new ResourceStatus(limits("2", 512), 3, 1));

        assertThat(service.getResourceStatus("fn")).contains(new ResourceStatus(limits("2", 512), 3, 1));
        assertThat(coordinator.getResourceStatus(target)).isEqualTo(new ResourceStatus(limits("2", 512), 3, 1));
    }

    @Test
    void unknownAndUnmanagedFunctions() {
        registry.put(RegisteredFunction.nonManaged(managed("external").spec()
                .withEndpoint("http://external", ExecutionMode.EXTERNAL)));

        assertThat(service.setResources("missing", limits("2", null))).isEmpty();
        assertThat(service.getResourceStatus("missing")).isEmpty();
        assertThatIllegalArgumentException().isThrownBy(() -> service.setResources("external", limits("2", null)));
        assertThatIllegalArgumentException().isThrownBy(() -> service.getResourceStatus("external"));
    }

    private void assertUntouched() {
        assertThat(desiredCpu()).isNull();
        assertThat(registry.getRegistered("fn").orElseThrow().deploymentMetadata().desiredMemoryMiB()).isNull();
        verify(provider, never()).setResources(any(), any());
    }

    private static ResourceQuantity limits(String cpu, Integer memoryMiB) {
        return new ResourceQuantity(cpu == null ? null : cpu(cpu), memoryMiB);
    }

    private BigDecimal desiredCpu() {
        return registry.getRegistered("fn").orElseThrow().deploymentMetadata().desiredCpu();
    }
}
