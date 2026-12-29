package it.unimib.datai.nanofaas.modules.containerdeploymentprovider;

import it.unimib.datai.nanofaas.containerdeployment.ContainerInstanceSpec;
import it.unimib.datai.nanofaas.containerdeployment.ManagedContainer;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.command.PingCmd;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.command.StartContainerCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerPort;
import com.github.dockerjava.api.model.HostConfig;
import it.unimib.datai.nanofaas.common.model.ResourceQuantity;
import it.unimib.datai.nanofaas.common.model.ResourceSpec;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Answers.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verifyNoMoreInteractions;

class DockerJavaContainerRuntimeAdapterTest {

    @Test
    void nameConflictNeverDeletesExistingContainer() {
        var client = mock(DockerClient.class);
        var remove = mock(RemoveContainerCmd.class, RETURNS_SELF);
        var create = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(client.removeContainerCmd("foreign-r1")).thenReturn(remove);
        when(client.createContainerCmd("img")).thenReturn(create);
        when(create.exec()).thenThrow(new com.github.dockerjava.api.exception.ConflictException("name occupied"));
        var adapter = new DockerJavaContainerRuntimeAdapter(client, null, null, "127.0.0.1", () -> 18080);
        var foreign = new ContainerInstanceSpec("foreign-r1", "img", List.of(), Map.of(), null, Map.of());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> adapter.runContainer( foreign))
                .isInstanceOf(RuntimeException.class);
        verify(client, never()).removeContainerCmd(anyString());
    }

    @Test
    void runContainerDownloadsAgainAnImageThatWasDeleted() throws Exception {
        var client = mock(DockerClient.class);
        var create = mock(CreateContainerCmd.class, RETURNS_SELF);
        var pull = mock(com.github.dockerjava.api.command.PullImageCmd.class);
        var pulled = mock(com.github.dockerjava.core.command.PullImageResultCallback.class);
        var created = new CreateContainerResponse();
        created.setId("id-1");
        when(client.createContainerCmd("img:1")).thenReturn(create);
        when(create.exec()).thenThrow(new NotFoundException("No such image: img:1")).thenReturn(created);
        when(client.pullImageCmd("img:1")).thenReturn(pull);
        when(pull.exec(org.mockito.ArgumentMatchers.any())).thenReturn(pulled);
        when(client.startContainerCmd("id-1")).thenReturn(mock(StartContainerCmd.class));
        var adapter = new DockerJavaContainerRuntimeAdapter(client, null, null, "127.0.0.1", () -> 18080);

        var running = adapter.runContainer(
                new ContainerInstanceSpec("nanofaas-echo-r1", "img:1", List.of(), Map.of(), null, Map.of()));

        assertThat(running.baseUrl()).isEqualTo("http://127.0.0.1:18080");
        verify(pulled).awaitCompletion();
        verify(create, times(2)).exec();
        verify(client).startContainerCmd("id-1");
    }

    @Test void immutableLocalImageUsesExactInspectionWithoutRegistryPull() {
        var client=mock(DockerClient.class);
        var inspect=mock(com.github.dockerjava.api.command.InspectImageCmd.class);
        var image=mock(com.github.dockerjava.api.command.InspectImageResponse.class);
        String id="sha256:"+"a".repeat(64);
        when(client.inspectImageCmd(id)).thenReturn(inspect);when(inspect.exec()).thenReturn(image);when(image.getId()).thenReturn(id);
        var adapter=new DockerJavaContainerRuntimeAdapter(client,null,null,"127.0.0.1",()->18080);
        adapter.pullImage(id);verify(client,never()).pullImageCmd(anyString());
        when(image.getId()).thenReturn("sha256:"+"b".repeat(64));
        org.assertj.core.api.Assertions.assertThatThrownBy(()->adapter.pullImage(id)).isInstanceOf(IllegalStateException.class);
        verify(client,never()).pullImageCmd(anyString());
    }

    @Test
    void updateResourcesChangesCpuMemoryAndSwapOfARunningContainerAtOnce() {
        var both = new ResourceSpec(
                new ResourceQuantity(new BigDecimal("0.25"), 256), new ResourceQuantity(new BigDecimal("1.5"), 512));
        for (boolean strict : new boolean[]{false, true}) {
            var client = mock(DockerClient.class);
            var update = mock(com.github.dockerjava.api.command.UpdateContainerCmd.class, RETURNS_SELF);
            when(client.updateContainerCmd("nanofaas-echo-r1")).thenReturn(update);
            var adapter = new DockerJavaContainerRuntimeAdapter(client, null, null, "127.0.0.1", () -> 18080, strict);

            adapter.updateResources("nanofaas-echo-r1", both);

            assertThat(adapter.supportsResourceUpdate()).isTrue();
            verify(update).withCpuShares(256);
            verify(update).withNanoCPUs(1_500_000_000L);
            verify(update).withMemory(512L << 20);
            // Docker refuses to raise the memory above the swap limit; twice is its own default.
            verify(update).withMemorySwap(strict ? 512L << 20 : 1024L << 20);
            verify(update).exec();
            verify(update).close();
            verifyNoMoreInteractions(update);
        }
    }

    @Test
    void updateResourcesLeavesALimitThatIsNotDeclaredAlone() {
        var client = mock(DockerClient.class);
        var update = mock(com.github.dockerjava.api.command.UpdateContainerCmd.class, RETURNS_SELF);
        when(client.updateContainerCmd("nanofaas-echo-r1")).thenReturn(update);
        var adapter = new DockerJavaContainerRuntimeAdapter(client, null, null, "127.0.0.1", () -> 18080);

        adapter.updateResources("nanofaas-echo-r1", new ResourceSpec(null, new ResourceQuantity(BigDecimal.ONE, null)));
        adapter.updateResources("nanofaas-echo-r1", new ResourceSpec(null, new ResourceQuantity(null, 512)));

        verify(update).withNanoCPUs(1_000_000_000L);
        verify(update).withMemory(512L << 20);
        verify(update).withMemorySwap(1024L << 20);
        verify(update, times(2)).exec();
        verify(update, times(2)).close();
        verifyNoMoreInteractions(update);
    }

    @Test
    void memoryUsageAndLimitAreWhatTheDaemonCountsAndNeverAGuess() {
        var http = mock(com.github.dockerjava.transport.DockerHttpClient.class);
        var response = mock(com.github.dockerjava.transport.DockerHttpClient.Response.class);
        var request = ArgumentCaptor.forClass(com.github.dockerjava.transport.DockerHttpClient.Request.class);
        when(http.execute(request.capture())).thenReturn(response);
        when(response.getStatusCode()).thenReturn(200);
        var adapter = new DockerJavaContainerRuntimeAdapter(com.github.dockerjava.core.DockerClientImpl.getInstance(
                com.github.dockerjava.core.DefaultDockerClientConfig.createDefaultConfigBuilder().build(), http),
                null, null, "127.0.0.1", () -> 18080);

        when(response.getBody()).thenReturn(body("{\"memory_stats\":{\"usage\":5664768,\"limit\":67108864}}"));
        assertThat(adapter.memoryUsageBytes("nanofaas-echo-r1")).isEqualTo(5_664_768L);
        assertThat(request.getValue().path()).isEqualTo("/containers/nanofaas-echo-r1/stats?stream=false&one-shot=true");

        when(response.getBody()).thenReturn(body("{\"memory_stats\":{\"usage\":5664768,\"limit\":67108864}}"));
        assertThat(adapter.memoryLimitBytes("nanofaas-echo-r1")).isEqualTo(64L << 20);

        when(response.getBody()).thenReturn(getClass().getResourceAsStream("/docker-stats.json"));
        assertThat(adapter.usage("nanofaas-echo-r1").memoryBytes()).isEqualTo(34598912L - 503808);

        // What a stopped container answers.
        when(response.getBody()).thenAnswer(_ -> body("{\"memory_stats\":{}}"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> adapter.memoryLimitBytes("nanofaas-echo-r1"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("nanofaas-echo-r1");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> adapter.memoryUsageBytes("nanofaas-echo-r1"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("nanofaas-echo-r1");
        when(response.getStatusCode()).thenReturn(404);
        when(response.getBody()).thenReturn(body("{\"message\":\"No such container: x\"}"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> adapter.memoryUsageBytes("nanofaas-echo-r1"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("No such container");
        verify(response, times(6)).close();
    }

    private static java.io.InputStream body(String json) {
        return new java.io.ByteArrayInputStream(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void cpuCeilingIsTheDaemonsCpuCountWhenItAnswers() {
        var client = mock(DockerClient.class);
        var command = mock(com.github.dockerjava.api.command.InfoCmd.class);
        var info = mock(com.github.dockerjava.api.model.Info.class);
        when(client.infoCmd()).thenReturn(command);
        when(command.exec()).thenReturn(info).thenThrow(new IllegalStateException("daemon down"));
        when(info.getNCPU()).thenReturn(4);
        var adapter = new DockerJavaContainerRuntimeAdapter(client, null, null, "127.0.0.1", () -> 18080);

        assertThat(adapter.cpuCeiling()).hasValue(4);
        assertThat(adapter.cpuCeiling()).isEmpty();
    }

    @Test
    void isAvailableReturnsTrueWhenDockerPingSucceeds() {
        DockerClient client = mock(DockerClient.class);
        PingCmd ping = mock(PingCmd.class);
        when(client.pingCmd()).thenReturn(ping);

        DockerJavaContainerRuntimeAdapter adapter = new DockerJavaContainerRuntimeAdapter(client, null, null, "127.0.0.1", () -> 18080);

        assertThat(adapter.isAvailable()).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void runContainerCreatesAndStartsDockerContainer() {
        DockerClient client = mock(DockerClient.class);
        RemoveContainerCmd remove = mock(RemoveContainerCmd.class, RETURNS_SELF);
        CreateContainerCmd create = mock(CreateContainerCmd.class, RETURNS_SELF);
        StartContainerCmd start = mock(StartContainerCmd.class);
        CreateContainerResponse response = new CreateContainerResponse();
        response.setId("container-id");
        when(client.removeContainerCmd("nanofaas-echo-r1")).thenReturn(remove);
        when(client.createContainerCmd("example/echo:latest")).thenReturn(create);
        when(create.exec()).thenReturn(response);
        when(client.startContainerCmd("container-id")).thenReturn(start);

        DockerJavaContainerRuntimeAdapter adapter = new DockerJavaContainerRuntimeAdapter(client, null, null, "127.0.0.1", () -> 18080);
        ManagedContainer managed = adapter.runContainer(new ContainerInstanceSpec(
                "nanofaas-echo-r1",
                "example/echo:latest",
                List.of("java", "-jar", "app.jar"),
                new LinkedHashMap<>(Map.of("FUNCTION_NAME", "echo", "WARM", "true")),
                new ResourceSpec(
                        new ResourceQuantity(new BigDecimal("0.25"), 256),
                        new ResourceQuantity(BigDecimal.ONE, 512)
                ),
                null
        ));

        ArgumentCaptor<List<String>> env = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<HostConfig> hostConfig = ArgumentCaptor.forClass(HostConfig.class);
        verify(client, never()).removeContainerCmd(anyString());
        verify(create).withName("nanofaas-echo-r1");
        verify(create).withEnv(env.capture());
        verify(create).withCmd(List.of("java", "-jar", "app.jar"));
        verify(create).withHostConfig(hostConfig.capture());
        verify(create).exec();
        verify(start).exec();
        assertThat(managed).isEqualTo(new ManagedContainer("nanofaas-echo-r1", 1, "http://127.0.0.1:18080", true));
        assertThat(env.getValue()).containsExactly("FUNCTION_NAME=echo", "WARM=true");
        assertThat(hostConfig.getValue().getCpuShares()).isEqualTo(256);
        assertThat(hostConfig.getValue().getNanoCPUs()).isEqualTo(1_000_000_000L);
        assertThat(hostConfig.getValue().getMemoryReservation()).isEqualTo(256L * 1024 * 1024);
        assertThat(hostConfig.getValue().getMemory()).isEqualTo(512L * 1024 * 1024);
        assertThat(hostConfig.getValue().getPortBindings().getBindings().values())
                .singleElement()
                .satisfies(bindings -> {
                    assertThat(bindings[0].getHostPortSpec()).isEqualTo("18080");
                    // #309: loopback, as bindHost says, not the daemon's default of every interface.
                    assertThat(bindings[0].getHostIp()).isEqualTo("127.0.0.1");
                });
    }

    @Test
    void runContainerOnDockerNetworkDoesNotPublishAHostPort() {
        DockerClient client = mock(DockerClient.class);
        RemoveContainerCmd remove = mock(RemoveContainerCmd.class, RETURNS_SELF);
        CreateContainerCmd create = mock(CreateContainerCmd.class, RETURNS_SELF);
        StartContainerCmd start = mock(StartContainerCmd.class);
        CreateContainerResponse response = new CreateContainerResponse();
        response.setId("container-id");
        when(client.removeContainerCmd("nanofaas-echo-r1")).thenReturn(remove);
        when(client.createContainerCmd("example/echo:latest")).thenReturn(create);
        when(create.exec()).thenReturn(response);
        when(client.startContainerCmd("container-id")).thenReturn(start);

        DockerJavaContainerRuntimeAdapter adapter = new DockerJavaContainerRuntimeAdapter(client, "nanofaas", null, "127.0.0.1", () -> {
            throw new AssertionError("networked replicas must not allocate host ports");
        });
        ManagedContainer managed = adapter.runContainer(new ContainerInstanceSpec(
                "nanofaas-echo-r1",
                "example/echo:latest",
                List.of(),
                Map.of(),
                null,
                null
        ));

        ArgumentCaptor<HostConfig> hostConfig = ArgumentCaptor.forClass(HostConfig.class);
        verify(create).withHostConfig(hostConfig.capture());
        assertThat(managed).isEqualTo(new ManagedContainer("nanofaas-echo-r1", 1,
                "http://nanofaas-echo-r1:8080", true));
        assertThat(hostConfig.getValue().getNetworkMode()).isEqualTo("nanofaas");
        assertThat(hostConfig.getValue().getPortBindings()).isNull();
    }

    @Test
    void removeContainerIgnoresAnAlreadyAbsentContainer() {
        DockerClient client = mock(DockerClient.class);
        RemoveContainerCmd remove = mock(RemoveContainerCmd.class, RETURNS_SELF);
        when(client.removeContainerCmd("missing")).thenReturn(remove);
        when(remove.exec()).thenThrow(new NotFoundException("missing"));

        DockerJavaContainerRuntimeAdapter adapter = new DockerJavaContainerRuntimeAdapter(client, null, null, "127.0.0.1", () -> 18080);

        assertThatCode(() -> adapter.removeContainer("missing")).doesNotThrowAnyException();
        verify(remove).withForce(true);
    }

    @Test
    void runContainerPassesOwnershipLabelsToDocker() {
        DockerClient client = mock(DockerClient.class);
        RemoveContainerCmd remove = mock(RemoveContainerCmd.class, RETURNS_SELF);
        CreateContainerCmd create = mock(CreateContainerCmd.class, RETURNS_SELF);
        StartContainerCmd start = mock(StartContainerCmd.class);
        CreateContainerResponse response = new CreateContainerResponse();
        response.setId("container-id");
        when(client.removeContainerCmd("nanofaas-echo-r1")).thenReturn(remove);
        when(client.createContainerCmd("example/echo:latest")).thenReturn(create);
        when(create.exec()).thenReturn(response);
        when(client.startContainerCmd("container-id")).thenReturn(start);

        DockerJavaContainerRuntimeAdapter adapter = new DockerJavaContainerRuntimeAdapter(client, null, null, "127.0.0.1", () -> 18080);
        adapter.runContainer(new ContainerInstanceSpec(
                "nanofaas-echo-r1",
                "example/echo:latest",
                List.of(),
                Map.of(),
                null,
                Map.of(
                        ContainerLocalDeploymentProvider.MANAGED_LABEL, "true",
                        ContainerLocalDeploymentProvider.FUNCTION_LABEL, "echo",
                        ContainerLocalDeploymentProvider.REPLICA_LABEL, "1")
        ));

        verify(create).withLabels(Map.of(
                ContainerLocalDeploymentProvider.MANAGED_LABEL, "true",
                ContainerLocalDeploymentProvider.FUNCTION_LABEL, "echo",
                ContainerLocalDeploymentProvider.REPLICA_LABEL, "1"));
    }

    @Test
    void listManagedContainersReturnsRunningAndStoppedOwnedReplicasWithIndexAndHostPort() {
        DockerClient client = mock(DockerClient.class);
        ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
        when(client.listContainersCmd()).thenReturn(list);

        Container running = mock(Container.class);
        when(running.getNames()).thenReturn(new String[]{"/nanofaas-echo-r1"});
        when(running.getState()).thenReturn("running");
        when(running.getLabels()).thenReturn(Map.of("io.nanofaas.template", "revision"));
        when(running.getPorts()).thenReturn(new ContainerPort[]{
                new ContainerPort().withType("tcp").withPrivatePort(8080).withPublicPort(31001)
        });
        Container stopped = mock(Container.class);
        when(stopped.getNames()).thenReturn(new String[]{"/nanofaas-echo-r2"});
        when(stopped.getState()).thenReturn("exited");
        when(stopped.getPorts()).thenReturn(new ContainerPort[0]);
        when(list.exec()).thenReturn(List.of(running, stopped));

        DockerJavaContainerRuntimeAdapter adapter = new DockerJavaContainerRuntimeAdapter(client, null, null, "127.0.0.1", () -> 18080);

        assertThat(adapter.listManagedContainers("echo")).containsExactly(
                new ManagedContainer("nanofaas-echo-r1", 1, "http://127.0.0.1:31001", true, "revision"),
                new ManagedContainer("nanofaas-echo-r2", 2, null, false)
        );
        verify(list).withShowAll(true);
        verify(list).withLabelFilter(Map.of(
                ContainerLocalDeploymentProvider.MANAGED_LABEL, "true",
                ContainerLocalDeploymentProvider.FUNCTION_LABEL, "echo"));
    }
}
