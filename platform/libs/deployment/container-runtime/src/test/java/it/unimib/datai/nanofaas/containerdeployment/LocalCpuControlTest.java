package it.unimib.datai.nanofaas.containerdeployment;

import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.ResourceQuantity;
import it.unimib.datai.nanofaas.common.model.ResourceSpec;
import it.unimib.datai.nanofaas.common.model.RuntimeMode;
import it.unimib.datai.nanofaas.common.model.ScalingConfig;
import it.unimib.datai.nanofaas.common.model.ScalingStrategy;
import it.unimib.datai.nanofaas.deploymentproviderapi.CpuStatus;
import it.unimib.datai.nanofaas.deploymentproviderapi.ProvisionResult;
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

/** A CPU limit is changed on the containers that run, never by replacing them. */
class LocalCpuControlTest {
    private static final BigDecimal TWO = new BigDecimal("2");

    private final ContainerRuntimeAdapter adapter = mock(ContainerRuntimeAdapter.class);
    private final LocalManagedDeploymentProvider provider = newProvider();

    @BeforeEach
    void setUp() {
        when(adapter.supportsCpuUpdate()).thenReturn(true);
        when(adapter.runContainer(any())).thenAnswer(call -> {
            String name = call.<ContainerInstanceSpec>getArgument(0).containerName();
            return new ManagedContainer(name, LocalManagedDeploymentProvider.replicaIndex(name), "http://" + name, true);
        });
    }

    @Test
    void supportFollowsTheRuntime() {
        assertThat(provider.supportsCpuControl()).isTrue();
        when(adapter.supportsCpuUpdate()).thenReturn(false);
        assertThat(provider.supportsCpuControl()).isFalse();
    }

    @Test
    void everyReplicaIsUpdatedInPlace() {
        provision(3);

        provider.setCpu("echo", TWO);

        for (int index = 1; index <= 3; index++) {
            verify(adapter).updateCpu("nanofaas-echo-r" + index, resources("0.25", "2"));
        }
        assertNoContainerReplaced();
        assertThat(provider.getCpuStatus("echo")).isEqualTo(new CpuStatus(TWO, 3, 3));
    }

    @Test
    void aRequestEqualToTheLimitMovesWithIt() {
        provider.provision(spec(1, resources("1", "1")));

        provider.setCpu("echo", TWO);
        provider.setCpu("echo", new BigDecimal("0.5"));

        verify(adapter).updateCpu("nanofaas-echo-r1", resources("2", "2"));
        verify(adapter).updateCpu("nanofaas-echo-r1", resources("0.5", "0.5"));
    }

    @Test
    void oneFailingReplicaDoesNotKeepTheOthersFromTheirLimit() {
        provision(3);
        doThrow(new IllegalArgumentException("no such container")).doNothing()
                .when(adapter).updateCpu(eq("nanofaas-echo-r2"), any());

        assertThatThrownBy(() -> provider.setCpu("echo", TWO))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("no such container");

        verify(adapter).updateCpu(eq("nanofaas-echo-r3"), any());
        assertThat(provider.getCpuStatus("echo")).isEqualTo(new CpuStatus(TWO, 3, 2));

        provider.setCpu("echo", TWO);
        assertThat(provider.getCpuStatus("echo")).isEqualTo(new CpuStatus(TWO, 3, 3));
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
        }).when(adapter).updateCpu(any(), any());
        for (int round = 0; round < 3_000; round++) {
            BigDecimal limit = round % 2 == 0 ? TWO : new BigDecimal("3");
            var change = Thread.startVirtualThread(() -> provider.setCpu("echo", limit));
            CpuStatus seen;
            do {
                seen = provider.getCpuStatus("echo");
            } while (seen.limit().compareTo(limit) != 0);
            updating.release(3);
            change.join();
            assertThat(seen.appliedReplicas()).as("round %d", round).isZero();
        }
    }

    @Test
    void aLimitTheHostCannotHoldIsInvalidWhereTheRuntimeRefusesIt() {
        when(adapter.cpuCeiling()).thenReturn(OptionalInt.of(4));

        for (String limit : List.of("0.009", "4.001")) {
            assertThatThrownBy(() -> provider.validateCpu(new BigDecimal(limit)))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("0.01").hasMessageContaining("4");
        }
        provider.validateCpu(new BigDecimal("0.01"));
        provider.validateCpu(new BigDecimal("4"));

        when(adapter.cpuCeiling()).thenReturn(OptionalInt.empty());
        provider.validateCpu(new BigDecimal("99"));
    }

    /** The kernel does: once saved, such a limit would keep every new replica from starting. */
    @Test
    void aLimitBelowAHundredthOfACpuIsInvalidOnEveryRuntime() {
        when(adapter.cpuCeiling()).thenReturn(OptionalInt.empty());

        assertThatThrownBy(() -> provider.validateCpu(new BigDecimal("0.009")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("0.01");
        provider.validateCpu(new BigDecimal("0.01"));
    }

    @Test
    void replicasStartedLaterAreBornWithTheLimit() {
        provision(0);
        provider.setCpu("echo", TWO);
        verify(adapter, never()).updateCpu(anyString(), any());
        assertThat(provider.getCpuStatus("echo")).isEqualTo(new CpuStatus(TWO, 0, 0));

        provider.setReplicas("echo", 1);

        var started = ArgumentCaptor.forClass(ContainerInstanceSpec.class);
        verify(adapter).runContainer(started.capture());
        assertThat(started.getValue().resources()).isEqualTo(resources("0.25", "2"));
        assertThat(provider.getCpuStatus("echo")).isEqualTo(new CpuStatus(TWO, 1, 1));
    }

    @Test
    void aReplicaThatReplacesAFailedOneIsNotReportedAsBehind() {
        provision(1);
        doThrow(new IllegalStateException("busy")).when(adapter).updateCpu(anyString(), any());
        assertThatThrownBy(() -> provider.setCpu("echo", TWO)).isInstanceOf(IllegalStateException.class);

        provider.setReplicas("echo", 0);
        provider.setReplicas("echo", 1);

        assertThat(provider.getCpuStatus("echo")).isEqualTo(new CpuStatus(TWO, 1, 1));
    }

    @Test
    void anAdoptedContainerGetsTheLimitAgain() {
        // Its container may have been started, or last updated, before the limit was saved.
        when(adapter.listManagedContainers("echo")).thenReturn(List.of(
                new ManagedContainer("nanofaas-echo-r1", 1, "http://nanofaas-echo-r1", true)));

        reconcile(spec(1, resources("0.25", "2")));

        verify(adapter).updateCpu("nanofaas-echo-r1", resources("0.25", "2"));
        assertNoContainerReplaced();
    }

    @Test
    void aLimitTheRuntimeRefusesDoesNotKeepAServingContainerFromBeingAdopted() {
        when(adapter.listManagedContainers("echo")).thenReturn(List.of(
                new ManagedContainer("nanofaas-echo-r1", 1, "http://nanofaas-echo-r1", true)));
        doThrow(new IllegalStateException("range of CPUs is from 0.01 to 1.00")).when(adapter).updateCpu(anyString(), any());

        reconcile(spec(1, resources("0.25", "2")));

        assertThat(provider.getCpuStatus("echo")).isEqualTo(new CpuStatus(TWO, 1, 0));
        assertNoContainerReplaced();
    }

    @Test
    void adoptionLeavesTheCpuAloneWithoutADeclaredLimitOrRuntimeSupport() {
        when(adapter.listManagedContainers("echo")).thenReturn(List.of(
                new ManagedContainer("nanofaas-echo-r1", 1, "http://nanofaas-echo-r1", true)));

        reconcile(spec(1, null));
        when(adapter.supportsCpuUpdate()).thenReturn(false);
        reconcile(spec(1, resources("0.25", "2")));

        verify(adapter, never()).updateCpu(anyString(), any());
    }

    @Test
    void aFunctionThisProcessDoesNotOwnIsAnErrorRatherThanASilentSuccess() {
        assertThatThrownBy(() -> provider.setCpu("echo", TWO)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> provider.getCpuStatus("echo")).isInstanceOf(IllegalStateException.class);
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
        return new ResourceSpec(new ResourceQuantity(new BigDecimal(request), 128),
                new ResourceQuantity(new BigDecimal(limit), 256));
    }

    private static FunctionSpec spec(int replicas, ResourceSpec resources) {
        return new FunctionSpec("echo", "img", List.of(), Map.of(), resources, 30_000, 4, 100, 3, null,
                ExecutionMode.DEPLOYMENT, RuntimeMode.HTTP, null,
                new ScalingConfig(ScalingStrategy.INTERNAL, replicas, 5, List.of()));
    }
}
