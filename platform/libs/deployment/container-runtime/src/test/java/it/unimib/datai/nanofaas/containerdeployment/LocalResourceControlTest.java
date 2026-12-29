package it.unimib.datai.nanofaas.containerdeployment;

import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.ResourceQuantity;
import it.unimib.datai.nanofaas.common.model.ResourceSpec;
import it.unimib.datai.nanofaas.common.model.RuntimeMode;
import it.unimib.datai.nanofaas.common.model.ScalingConfig;
import it.unimib.datai.nanofaas.common.model.ScalingStrategy;
import it.unimib.datai.nanofaas.deploymentproviderapi.ProvisionResult;
import it.unimib.datai.nanofaas.deploymentproviderapi.ResourceStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.concurrent.Semaphore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Limits are changed on the containers that run, never by replacing them. */
class LocalResourceControlTest {
    private static final BigDecimal TWO = new BigDecimal("2");
    /** Two CPUs and the memory the function declares. */
    private static final ResourceQuantity TWO_CPUS = new ResourceQuantity(TWO, 256);
    private static final long MIB = 1024 * 1024;

    private final ContainerRuntimeAdapter adapter = mock(ContainerRuntimeAdapter.class);
    private final LocalManagedDeploymentProvider provider = newProvider();

    @BeforeEach
    void setUp() {
        when(adapter.supportsResourceUpdate()).thenReturn(true);
        when(adapter.memoryLimitBytes(anyString())).thenReturn(256 * MIB);
        when(adapter.runContainer(any())).thenAnswer(call -> {
            String name = call.<ContainerInstanceSpec>getArgument(0).containerName();
            return new ManagedContainer(name, LocalManagedDeploymentProvider.replicaIndex(name), "http://" + name, true);
        });
    }

    @Test
    void supportFollowsTheRuntime() {
        assertThat(provider.supportsResourceControl()).isTrue();
        when(adapter.supportsResourceUpdate()).thenReturn(false);
        assertThat(provider.supportsResourceControl()).isFalse();
    }

    @Test
    void everyReplicaIsUpdatedInPlace() {
        provision(3);

        provider.setResources("echo", TWO_CPUS);

        for (int index = 1; index <= 3; index++) {
            verify(adapter).updateResources("nanofaas-echo-r" + index, resources("0.25", "2"));
        }
        assertNoContainerReplaced();
        assertThat(provider.getResourceStatus("echo")).isEqualTo(new ResourceStatus(TWO_CPUS, 3, 3));
    }

    @Test
    void aRequestEqualToTheLimitMovesWithIt() {
        provider.provision(spec(1, resources("1", "1")));

        provider.setResources("echo", TWO_CPUS);
        provider.setResources("echo", new ResourceQuantity(new BigDecimal("0.5"), 256));

        verify(adapter).updateResources("nanofaas-echo-r1", resources("2", "2"));
        verify(adapter).updateResources("nanofaas-echo-r1", resources("0.5", "0.5"));
    }

    @Test
    void oneFailingReplicaDoesNotKeepTheOthersFromTheirLimit() {
        provision(3);
        doThrow(new IllegalArgumentException("no such container")).doNothing()
                .when(adapter).updateResources(eq("nanofaas-echo-r2"), any());

        assertThatThrownBy(() -> provider.setResources("echo", TWO_CPUS))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("no such container");

        verify(adapter).updateResources(eq("nanofaas-echo-r3"), any());
        assertThat(provider.getResourceStatus("echo")).isEqualTo(new ResourceStatus(TWO_CPUS, 3, 2));

        provider.setResources("echo", TWO_CPUS);
        assertThat(provider.getResourceStatus("echo")).isEqualTo(new ResourceStatus(TWO_CPUS, 3, 3));
        assertNoContainerReplaced();
    }

    /** The status is read without the lifecycle lock, so it can meet a change at any point. */
    @Test
    void aStatusReadDuringAChangeNeverCountsReplicasThatDoNotHaveTheLimitYet() throws Exception {
        provision(3);
        var updating = new Semaphore(0);
        doAnswer(_ -> {
            updating.acquireUninterruptibly();
            return null;
        }).when(adapter).updateResources(any(), any());
        for (int round = 0; round < 3_000; round++) {
            BigDecimal limit = round % 2 == 0 ? TWO : new BigDecimal("3");
            var change = Thread.startVirtualThread(() -> provider.setResources("echo", new ResourceQuantity(limit, 256)));
            ResourceStatus seen;
            do {
                seen = provider.getResourceStatus("echo");
            } while (seen.limits().cpu().compareTo(limit) != 0);
            updating.release(3);
            change.join();
            assertThat(seen.appliedReplicas()).as("round %d", round).isZero();
        }
    }

    @Test
    void aLimitTheHostCannotHoldIsInvalidWhereTheRuntimeRefusesIt() {
        when(adapter.cpuCeiling()).thenReturn(OptionalInt.of(4));

        for (String limit : List.of("0.009", "4.001")) {
            var limits = new ResourceQuantity(new BigDecimal(limit), 256);
            assertThatThrownBy(() -> provider.validateLimits("echo", limits))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("0.01").hasMessageContaining("4");
        }
        provider.validateLimits("echo", new ResourceQuantity(new BigDecimal("0.01"), 256));
        provider.validateLimits("echo", new ResourceQuantity(new BigDecimal("4"), 256));

        when(adapter.cpuCeiling()).thenReturn(OptionalInt.empty());
        provider.validateLimits("echo", new ResourceQuantity(new BigDecimal("99"), 256));
    }

    /** The kernel does: once saved, such a limit would keep every new replica from starting. */
    @Test
    void aLimitBelowAHundredthOfACpuIsInvalidOnEveryRuntime() {
        when(adapter.cpuCeiling()).thenReturn(OptionalInt.empty());

        var limits = new ResourceQuantity(new BigDecimal("0.009"), 256);
        assertThatThrownBy(() -> provider.validateLimits("echo", limits))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("0.01");
        provider.validateLimits("echo", new ResourceQuantity(new BigDecimal("0.01"), 256));
    }

    @Test
    void replicasStartedLaterAreBornWithTheLimit() {
        provision(0);
        provider.setResources("echo", TWO_CPUS);
        verify(adapter, never()).updateResources(anyString(), any());
        assertThat(provider.getResourceStatus("echo")).isEqualTo(new ResourceStatus(TWO_CPUS, 0, 0));

        provider.setReplicas("echo", 1);

        var started = ArgumentCaptor.forClass(ContainerInstanceSpec.class);
        verify(adapter).runContainer(started.capture());
        assertThat(started.getValue().resources()).isEqualTo(resources("0.25", "2"));
        assertThat(provider.getResourceStatus("echo")).isEqualTo(new ResourceStatus(TWO_CPUS, 1, 1));
    }

    @Test
    void aReplicaThatReplacesAFailedOneIsNotReportedAsBehind() {
        provision(1);
        doThrow(new IllegalStateException("busy")).when(adapter).updateResources(anyString(), any());
        assertThatThrownBy(() -> provider.setResources("echo", TWO_CPUS)).isInstanceOf(IllegalStateException.class);

        provider.setReplicas("echo", 0);
        provider.setReplicas("echo", 1);

        assertThat(provider.getResourceStatus("echo")).isEqualTo(new ResourceStatus(TWO_CPUS, 1, 1));
    }

    @Test
    void anAdoptedContainerGetsTheLimitAgain() {
        // Its container may have been started, or last updated, before the limit was saved.
        when(adapter.listManagedContainers("echo")).thenReturn(List.of(
                new ManagedContainer("nanofaas-echo-r1", 1, "http://nanofaas-echo-r1", true)));

        reconcile(spec(1, resources("0.25", "2")));

        verify(adapter).updateResources("nanofaas-echo-r1", resources("0.25", "2"));
        assertNoContainerReplaced();
    }

    @Test
    void aLimitTheRuntimeRefusesDoesNotKeepAServingContainerFromBeingAdopted() {
        when(adapter.listManagedContainers("echo")).thenReturn(List.of(
                new ManagedContainer("nanofaas-echo-r1", 1, "http://nanofaas-echo-r1", true)));
        doThrow(new IllegalStateException("range of CPUs is from 0.01 to 1.00")).when(adapter).updateResources(anyString(), any());

        reconcile(spec(1, resources("0.25", "2")));

        assertThat(provider.getResourceStatus("echo")).isEqualTo(new ResourceStatus(TWO_CPUS, 1, 0));
        assertNoContainerReplaced();
    }

    @Test
    void adoptionLeavesTheLimitsAloneWithoutADeclaredLimitOrRuntimeSupport() {
        when(adapter.listManagedContainers("echo")).thenReturn(List.of(
                new ManagedContainer("nanofaas-echo-r1", 1, "http://nanofaas-echo-r1", true)));

        reconcile(spec(1, null));
        when(adapter.supportsResourceUpdate()).thenReturn(false);
        reconcile(spec(1, resources("0.25", "2")));

        verify(adapter, never()).updateResources(anyString(), any());
    }

    @Test
    void memoryAndCpuChangeInOneUpdate() {
        provision(2);

        provider.setResources("echo", new ResourceQuantity(TWO, 512));

        verify(adapter).updateResources("nanofaas-echo-r1", resources("0.25", "2", 512));
        verify(adapter).updateResources("nanofaas-echo-r2", resources("0.25", "2", 512));
        // Nothing to check when no replica gets less memory than it has.
        verify(adapter, never()).memoryUsageBytes(anyString());
        assertThat(provider.getResourceStatus("echo")).isEqualTo(new ResourceStatus(new ResourceQuantity(TWO, 512), 2, 2));
        assertNoContainerReplaced();
    }

    /** The kernel would kill it: it keeps its CPU too, and the other replicas change all the same. */
    @Test
    void aReplicaThatHoldsMoreMemoryThanTheNewLimitIsLeftAsItIsUntilItHoldsLess() {
        provision(3);
        var lower = new ResourceQuantity(TWO, 192);
        when(adapter.memoryUsageBytes(anyString())).thenReturn(191 * MIB);
        when(adapter.memoryUsageBytes("nanofaas-echo-r2")).thenReturn(192 * MIB);

        assertThatThrownBy(() -> provider.setResources("echo", lower)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("1 of 3").hasMessageContaining("nanofaas-echo-r2").hasMessageContaining("192 MiB");
        verify(adapter, never()).updateResources(eq("nanofaas-echo-r2"), any());
        verify(adapter).updateResources("nanofaas-echo-r3", resources("0.25", "2", 192));
        assertThat(provider.getResourceStatus("echo")).isEqualTo(new ResourceStatus(lower, 3, 2));

        when(adapter.memoryUsageBytes("nanofaas-echo-r2")).thenReturn(192 * MIB - 1);
        provider.setResources("echo", lower);
        verify(adapter).updateResources("nanofaas-echo-r2", resources("0.25", "2", 192));
        assertThat(provider.getResourceStatus("echo")).isEqualTo(new ResourceStatus(lower, 3, 3));
        assertNoContainerReplaced();
    }

    @Test
    void aReplicaWhoseMemoryCannotBeReadIsNotLowered() {
        provision(1);
        when(adapter.memoryUsageBytes(anyString())).thenThrow(new IllegalStateException("no statistics"));

        var limits = new ResourceQuantity(TWO, 192);
        assertThatThrownBy(() -> provider.setResources("echo", limits))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("no statistics");

        verify(adapter, never()).updateResources(anyString(), any());
    }

    /** The runtime may have applied it before it failed: what counts is the limit the container has. */
    @Test
    void afterAFailedUpdateALimitBelowTheOneTheContainerGotIsChecked() {
        provision(1);
        doThrow(new IllegalStateException("timeout")).doNothing().when(adapter).updateResources(anyString(), any());
        assertThatThrownBy(() -> provider.setResources("echo", new ResourceQuantity(TWO, 1024)))
                .hasMessageContaining("timeout");
        verify(adapter, never()).memoryUsageBytes(anyString());

        when(adapter.memoryLimitBytes("nanofaas-echo-r1")).thenReturn(1024 * MIB);
        var raised = new ResourceQuantity(TWO, 512);
        when(adapter.memoryUsageBytes("nanofaas-echo-r1")).thenReturn(600 * MIB);
        assertThatThrownBy(() -> provider.setResources("echo", raised)).hasMessageContaining("600 MiB");
        when(adapter.memoryUsageBytes("nanofaas-echo-r1")).thenReturn(100 * MIB);
        provider.setResources("echo", raised);

        assertThat(provider.getResourceStatus("echo")).isEqualTo(new ResourceStatus(raised, 1, 1));
    }

    @Test
    void anAdoptedContainerThatHoldsMoreMemoryThanTheSavedLimitKeepsServingWithItsOwn() {
        when(adapter.listManagedContainers("echo")).thenReturn(List.of(
                new ManagedContainer("nanofaas-echo-r1", 1, "http://nanofaas-echo-r1", true)));
        when(adapter.memoryLimitBytes("nanofaas-echo-r1")).thenReturn(512 * MIB);
        when(adapter.memoryUsageBytes("nanofaas-echo-r1")).thenReturn(300 * MIB);

        reconcile(spec(1, resources("0.25", "2")));

        verify(adapter, never()).updateResources(anyString(), any());
        assertThat(provider.getResourceStatus("echo")).isEqualTo(new ResourceStatus(TWO_CPUS, 1, 0));
        assertNoContainerReplaced();
    }

    /** Page cache fills the memory of a function that reads files: there is nothing to lower. */
    @Test
    void anAdoptedContainerThatFillsTheLimitItAlreadyHasCanStillChange() {
        when(adapter.listManagedContainers("echo")).thenReturn(List.of(
                new ManagedContainer("nanofaas-echo-r1", 1, "http://nanofaas-echo-r1", true)));
        when(adapter.memoryUsageBytes("nanofaas-echo-r1")).thenReturn(256 * MIB);

        reconcile(spec(1, resources("0.25", "1")));
        assertThat(provider.getResourceStatus("echo").appliedReplicas()).isEqualTo(1);
        provider.setResources("echo", new ResourceQuantity(TWO, null));

        assertThat(provider.getResourceStatus("echo")).isEqualTo(new ResourceStatus(TWO_CPUS, 1, 1));
        // Reading it takes the Docker CLI over a second for each container.
        verify(adapter, never()).memoryUsageBytes(anyString());
    }

    /** Setting the limits rewrites the CPU as 1; any later update brings back the declared 1.0. */
    @Test
    void theSameLimitWrittenInAnotherWayIsStillApplied() {
        provider.provision(spec(1, resources("0.25", "1.0")));
        provider.setResources("echo", new ResourceQuantity(new BigDecimal("1.0"), 512));

        provider.updateSpec(spec(1, resources("0.25", "1.0", 512)));

        assertThat(provider.getResourceStatus("echo").appliedReplicas()).isEqualTo(1);
    }

    @Test
    void aFunctionWithoutAMemoryLimitChangesItsCpuAlone() {
        provider.provision(spec(1, new ResourceSpec(null, new ResourceQuantity(BigDecimal.ONE, null))));

        provider.setResources("echo", new ResourceQuantity(TWO, null));

        verify(adapter).updateResources("nanofaas-echo-r1", new ResourceSpec(null, new ResourceQuantity(TWO, null)));
        verify(adapter, never()).memoryUsageBytes(anyString());
    }

    @Test
    void aFunctionWithoutACpuLimitChangesItsMemoryAlone() {
        provider.provision(spec(1, new ResourceSpec(null, new ResourceQuantity(null, 256))));
        var limits = new ResourceQuantity(null, 512);

        provider.validateLimits("echo", limits);
        provider.setResources("echo", limits);

        verify(adapter).updateResources("nanofaas-echo-r1", new ResourceSpec(null, limits));
        assertThat(provider.getResourceStatus("echo")).isEqualTo(new ResourceStatus(limits, 1, 1));
    }

    /** Docker refuses less, so a replica started later would not start. */
    @Test
    void aMemoryLimitBelowSixMebibytesIsInvalid() {
        var limits = new ResourceQuantity(TWO, 5);
        assertThatThrownBy(() -> provider.validateLimits("echo", limits))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("6");
        provider.validateLimits("echo", new ResourceQuantity(TWO, 6));
    }

    @Test
    void aFunctionThisProcessDoesNotOwnIsAnErrorRatherThanASilentSuccess() {
        assertThatThrownBy(() -> provider.setResources("echo", TWO_CPUS)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> provider.getResourceStatus("echo")).isInstanceOf(IllegalStateException.class);
    }

    private void provision(int replicas) {
        provider.provision(spec(replicas, resources("0.25", "1")));
        if (replicas > 0) clearInvocations(adapter);
    }

    private void reconcile(FunctionSpec spec) {
        provider.reconcile(spec, 1, Map.of(ProvisionResult.CONTAINER_NAME_PREFIX, "nanofaas-echo"));
    }

    private void assertNoContainerReplaced() {
        verify(adapter, never()).runContainer(any());
        verify(adapter, never()).removeContainer(anyString());
    }

    private LocalManagedDeploymentProvider newProvider() {
        var factory = mock(ManagedReplicaPoolFactory.class);
        when(factory.create("echo")).thenAnswer(_ -> {
            var proxy = mock(ManagedReplicaSet.class);
            when(proxy.awaitDrained(anyString(), any())).thenReturn(true);
            return proxy;
        });
        return new LocalManagedDeploymentProvider("test-runtime",
                new LocalDeploymentSettings(Duration.ofSeconds(1), Duration.ofMillis(10)),
                adapter, mock(EndpointProbe.class), factory);
    }

    private static ResourceSpec resources(String request, String limit) {
        return resources(request, limit, 256);
    }

    private static ResourceSpec resources(String request, String limit, int memoryMiB) {
        return new ResourceSpec(new ResourceQuantity(new BigDecimal(request), 128),
                new ResourceQuantity(new BigDecimal(limit), memoryMiB));
    }

    private static FunctionSpec spec(int replicas, ResourceSpec resources) {
        return new FunctionSpec("echo", "img", List.of(), Map.of(), resources, 30_000, 4, 100, 3, null,
                ExecutionMode.DEPLOYMENT, RuntimeMode.HTTP, null,
                new ScalingConfig(ScalingStrategy.INTERNAL, replicas, 5, List.of()));
    }
}
