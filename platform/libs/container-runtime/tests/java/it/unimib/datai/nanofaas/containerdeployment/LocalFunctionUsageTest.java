package it.unimib.datai.nanofaas.containerdeployment;

import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.ScalingConfig;
import it.unimib.datai.nanofaas.common.model.ScalingStrategy;
import it.unimib.datai.nanofaas.deploymentproviderapi.FunctionUsage;
import it.unimib.datai.nanofaas.deploymentproviderapi.FunctionUsage.Status;
import it.unimib.datai.nanofaas.deploymentproviderapi.ReplicaUsage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.invocation.InvocationOnMock;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Timeout(20)
class LocalFunctionUsageTest {
    private static final Duration LONG = Duration.ofSeconds(10);
    private static final Duration SHORT = Duration.ofMillis(100);
    private static final Instant NOW = Instant.parse("2026-12-27T08:28:00Z");

    private final ContainerRuntimeAdapter adapter = mock(ContainerRuntimeAdapter.class);
    private final CountDownLatch release = new CountDownLatch(1);
    private final ManagedReplicaPoolFactory pools = mock(ManagedReplicaPoolFactory.class);
    private final LocalManagedDeploymentProvider provider = new LocalManagedDeploymentProvider("test-runtime",
            new LocalDeploymentSettings(Duration.ofSeconds(1), Duration.ofMillis(10)),
            adapter, mock(EndpointProbe.class), pools);

    @BeforeEach
    void setUp() {
        when(pools.create("echo")).thenReturn(mock(ManagedReplicaSet.class));
        when(adapter.runContainer(any())).thenAnswer(call -> {
            String name = call.<ContainerInstanceSpec>getArgument(0).containerName();
            return new ManagedContainer(name, LocalManagedDeploymentProvider.replicaIndex(name), "http://" + name, true);
        });
        doAnswer(call -> used(call.getArgument(0))).when(adapter).usage(anyString());
    }

    @AfterEach
    void tearDown() {
        release.countDown();
        provider.close();
    }

    @Test
    void everyReplicaIsReadAtTheSameTime() {
        provision(3);
        var together = new CyclicBarrier(3);
        doAnswer(call -> {
            together.await(5, TimeUnit.SECONDS);
            return used(call.getArgument(0));
        }).when(adapter).usage(anyString());

        FunctionUsage usage = provider.usage("echo", LONG);

        assertThat(usage.status()).isEqualTo(Status.AVAILABLE);
        assertThat(usage.replicas()).containsExactly(
                used("nanofaas-echo-r1"), used("nanofaas-echo-r2"), used("nanofaas-echo-r3"));
    }

    @Test
    void aFunctionWithoutReplicasUsesNothing() {
        provision(0);
        assertThat(provider.usage("echo", LONG)).isEqualTo(new FunctionUsage(Status.AVAILABLE, null, List.of()));
    }

    @Test
    void aMissingReplicaMakesTheUsagePartial() {
        provision(2);
        doThrow(new IllegalStateException("it is not running")).when(adapter).usage("nanofaas-echo-r2");

        FunctionUsage usage = provider.usage("echo", LONG);

        assertThat(usage.status()).isEqualTo(Status.PARTIAL);
        assertThat(usage.reason()).contains("it is not running");
        assertThat(usage.replicas()).containsExactly(used("nanofaas-echo-r1"));
    }

    @Test
    void aRuntimeThatNeverSaysAndAFunctionNobodyDeployedAreUnavailable() {
        provision(1);
        doThrow(new UnsupportedOperationException("no usage here")).when(adapter).usage(anyString());

        assertThat(provider.usage("echo", LONG)).isEqualTo(FunctionUsage.unavailable("no usage here"));
        assertThat(provider.usage("other", LONG).status()).isEqualTo(Status.UNAVAILABLE);
        assertThat(provider.usage("other", LONG).reason()).contains("not deployed");
    }

    @Test
    void aBlockedReadingIsLeftBehindAndNotRepeated() {
        provision(2);
        doAnswer(this::usedOnceReleased).when(adapter).usage("nanofaas-echo-r2");

        FunctionUsage first = provider.usage("echo", SHORT);
        assertThat(first.status()).isEqualTo(Status.PARTIAL);
        assertThat(first.reason()).contains("100 ms");
        FunctionUsage second = provider.usage("echo", SHORT);
        assertThat(second.replicas()).containsExactly(used("nanofaas-echo-r1"));
        assertThat(second.reason()).contains("previous reading");
        verify(adapter, times(1)).usage("nanofaas-echo-r2");

        release.countDown();
        await().untilAsserted(() -> assertThat(provider.usage("echo", LONG).status()).isEqualTo(Status.AVAILABLE));
    }

    /** Sixteen readings that never end would stop every other one. */
    @Test
    void aLateReadingIsInterrupted() {
        provision(1);
        doAnswer(call -> {
            release.await();
            return used(call.getArgument(0));
        }).when(adapter).usage("nanofaas-echo-r1");
        assertThat(provider.usage("echo", SHORT).status()).isEqualTo(Status.UNAVAILABLE);

        doReturn(used("nanofaas-echo-r1")).when(adapter).usage("nanofaas-echo-r1");
        await().untilAsserted(() -> assertThat(provider.usage("echo", LONG).status()).isEqualTo(Status.AVAILABLE));
    }

    /** With sixteen threads the last reading is still in the queue when it is given up. */
    @Test
    void aReadingThatNeverStartedCanBeRepeated() {
        var containers = IntStream.rangeClosed(1, 17).mapToObj(index -> "nanofaas-echo-r" + index).toList();
        doAnswer(this::usedOnceReleased).when(adapter).usage(anyString());
        try (var reader = new ReplicaUsageReader(adapter)) {
            assertThat(reader.read(containers, SHORT).status()).isEqualTo(Status.UNAVAILABLE);
            verify(adapter, never()).usage("nanofaas-echo-r17");

            release.countDown();
            await().untilAsserted(() -> assertThat(reader.read(containers, LONG).status()).isEqualTo(Status.AVAILABLE));
        }
    }

    /** A runtime that does not listen to interruptions either. */
    private ReplicaUsage usedOnceReleased(InvocationOnMock call) {
        boolean waiting = true;
        while (waiting) {
            try {
                release.await();
                waiting = false;
            } catch (InterruptedException _) {
                // Keeps waiting.
            }
        }
        return used(call.getArgument(0));
    }

    private void provision(int replicas) {
        provider.provision(new FunctionSpec("echo", "echo:1", null, Map.of(), null, 1000, 4, 10, 0, null,
                ExecutionMode.DEPLOYMENT, null, null,
                new ScalingConfig(ScalingStrategy.INTERNAL, replicas, 5, null)));
    }

    private static ReplicaUsage used(String container) {
        return new ReplicaUsage(container, NOW, 1.5, 1000);
    }
}
