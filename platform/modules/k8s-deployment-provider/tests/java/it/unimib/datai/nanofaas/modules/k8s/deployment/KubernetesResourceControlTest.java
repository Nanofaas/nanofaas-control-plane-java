package it.unimib.datai.nanofaas.modules.k8s.deployment;

import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.discovery.v1.EndpointBuilder;
import io.fabric8.kubernetes.api.model.discovery.v1.EndpointSliceBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.VersionInfo;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.ResourceQuantity;
import it.unimib.datai.nanofaas.common.model.ResourceSpec;
import it.unimib.datai.nanofaas.common.model.RuntimeMode;
import it.unimib.datai.nanofaas.common.model.ScalingConfig;
import it.unimib.datai.nanofaas.common.model.ScalingStrategy;
import it.unimib.datai.nanofaas.deploymentproviderapi.ProvisionResult;
import it.unimib.datai.nanofaas.deploymentproviderapi.ResourceStatus;
import it.unimib.datai.nanofaas.modules.k8s.config.KubernetesProperties;
import it.unimib.datai.nanofaas.modules.k8s.dispatch.KubernetesResourceManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Pods are resized in place; the Deployment, whose template would roll them all out, never changes.
 * The mock server has no resize subresource, so each test declares the answer it wants from it: the
 * stored pod keeps its old limit.
 */
@EnableKubernetesMockClient(crud = true)
class KubernetesResourceControlTest {
    KubernetesClient client;
    KubernetesMockServer server;

    private KubernetesManagedDeploymentProvider provider;
    /** "pod body" of every resize the server received. */
    private final List<String> resizes = new CopyOnWriteArrayList<>();

    @SuppressWarnings("unchecked")
    private final ObjectProvider<KubernetesClient> clients = mock(ObjectProvider.class);

    @BeforeEach
    void setUp() {
        when(clients.getObject()).thenReturn(client);
        provider = new KubernetesManagedDeploymentProvider(
                new KubernetesResourceManager(clients, new KubernetesProperties("default")), clients);
    }

    @Test
    void everyPodIsResizedAndTheDeploymentIsLeftAlone() {
        provider.provision(spec("0.25", "1"));
        Deployment before = deployment();
        pod("p1", "250m", "1", "1");
        pod("p2", "250m", "1", "1");

        provider.setResources("echo", limits("1.5", 256));

        String onlyTheLimit = "{\"spec\":{\"containers\":[{\"name\":\"function\",\"resources\":{\"limits\":{\"cpu\":\"1500m\"}}}]}}";
        assertThat(resizes).containsExactlyInAnyOrder("p1 " + onlyTheLimit, "p2 " + onlyTheLimit);
        assertThat(deployment()).isEqualTo(before);
        assertThat(provider.supportsResourceControl()).isTrue();
    }

    @Test
    void aRequestEqualToTheLimitInThePodMovesWithIt() {
        // Only the limit is declared: Kubernetes gave the pod a request equal to it.
        provider.provision(spec(null, "1"));
        pod("p1", "1000m", "1", "1");

        provider.setResources("echo", limits("2", 256));

        assertThat(resizes).singleElement().asString()
                .contains("\"limits\":{\"cpu\":\"2\"}").contains("\"requests\":{\"cpu\":\"2\"}");
    }

    @Test
    void cpuAndMemoryTravelInOneResize() {
        provider.provision(spec("0.25", "1"));
        Deployment before = deployment();
        podWithMemory("p1", "128Mi", "256Mi", "256Mi");
        podWithMemory("guaranteed", "256Mi", "256Mi", "256Mi");

        provider.setResources("echo", limits("2", 512));

        assertThat(resizes).containsExactlyInAnyOrder(
                "p1 {\"spec\":{\"containers\":[{\"name\":\"function\",\"resources\":"
                        + "{\"limits\":{\"cpu\":\"2\",\"memory\":\"512Mi\"}}}]}}",
                // Each request follows its own limit: here only the memory's is equal to it.
                "guaranteed {\"spec\":{\"containers\":[{\"name\":\"function\",\"resources\":"
                        + "{\"limits\":{\"cpu\":\"2\",\"memory\":\"512Mi\"},\"requests\":{\"memory\":\"512Mi\"}}}]}}");
        assertThat(deployment()).isEqualTo(before);
    }

    @Test
    void onlyTheLimitThePodDoesNotHaveIsSent() {
        provider.provision(spec("0.25", "1"));
        podWithMemory("p1", "128Mi", "256Mi", "256Mi");

        provider.setResources("echo", limits("1", 384));

        assertThat(resizes).singleElement().asString().contains("\"limits\":{\"memory\":\"384Mi\"}").doesNotContain("cpu");
    }

    /** The kubelet leaves the whole resize out while the container holds more than the new limit. */
    @Test
    void aPodThatStillHasItsOldMemoryIsNotCountedAsApplied() {
        provider.provision(spec("0.25", "1"));
        podWithMemory("done", "128Mi", "192Mi", "192Mi");
        podWithMemory("in-use", "128Mi", "192Mi", "256Mi");

        provider.setResources("echo", limits("1", 192));

        assertThat(resizes).isEmpty();
        assertThat(provider.getResourceStatus("echo")).isEqualTo(new ResourceStatus(limits("1", 192), 2, 1));
    }

    /** Up to 1.33 the API server refuses it: saved, it would be retried forever. */
    @Test
    void aClusterThatCannotLowerTheMemoryRefusesItBeforeItIsSaved() {
        provider.provision(spec("0.25", "1"));
        podWithMemory("raised", "128Mi", "512Mi", "512Mi");
        serverVersion("33+");

        // Below the template's 256: a pod born later could never have it.
        for (int memory : new int[]{192, 255}) {
            var limits = limits("1", memory);
            assertThatThrownBy(() -> provider.validateLimits("echo", limits))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Kubernetes 1.34").hasMessageContaining("1.33");
        }
        // Below what a running pod has.
        var belowThePod = limits("1", 384);
        assertThatThrownBy(() -> provider.validateLimits("echo", belowThePod))
                .isInstanceOf(IllegalArgumentException.class);
        provider.validateLimits("echo", limits("2", 512));
        provider.validateLimits("echo", limits("2", 1024));
        provider.validateLimits("echo", limits("2", null));

        serverVersion("34");
        provider.validateLimits("echo", limits("1", 192));
    }

    /** The API answers 503 with the reason to this exception, and a bare 500 to the client's own. */
    @Test
    void aClusterThatCannotBeReadIsReportedWithItsReason() {
        provider.provision(spec("0.25", "1"));
        var denied = new StatusBuilder().withCode(403).withMessage("no reading today").build();
        server.expect().get().withPath("/api/v1/namespaces/default/pods?labelSelector=function%3Decho")
                .andReturn(403, denied).always();

        assertThatThrownBy(() -> provider.getResourceStatus("echo"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("no reading today");
        var limits = limits("1", 512);
        assertThatThrownBy(() -> provider.validateLimits("echo", limits))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("no reading today");

        server.expect().get().withPath("/apis/apps/v1/namespaces/default/deployments/"
                + deployment().getMetadata().getName()).andReturn(403, denied).always();
        assertThatThrownBy(() -> provider.validateLimits("echo", limits))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("no reading today");
    }

    @Test
    void aFunctionThatDeclaresMemoryAloneIsResizedAndRestoredByItsMemory() {
        provider.provision(memoryOnly(256));
        podWithMemory("p1", "128Mi", "256Mi", "256Mi");

        provider.setResources("echo", limits(null, 512));
        assertThat(resizes).singleElement().asString().contains("\"limits\":{\"memory\":\"512Mi\"}").doesNotContain("cpu");
        assertThat(provider.getResourceStatus("echo")).isEqualTo(new ResourceStatus(limits(null, 512), 1, 0));

        resizes.clear();
        restartWith(memoryOnly(512));
        awaitResizeOf("p1", "\"memory\":\"512Mi\"");
    }

    @Test
    void podsAtTheLimitOrOnTheirWayOutAreNotTouched() {
        provider.provision(spec("0.25", "1"));
        pod("same", "250m", "2000m", "2");
        client.resource(new PodBuilder(build("finished", "250m", "1", "1"))
                .editStatus().withPhase("Succeeded").endStatus().build()).create();
        resizable("finished");

        provider.setResources("echo", limits("2", 256));

        assertThat(resizes).isEmpty();
        assertThat(provider.getResourceStatus("echo")).isEqualTo(new ResourceStatus(limits("2", 256), 1, 1));
    }

    @Test
    void aPodThatVanishedIsNotAFailure() {
        provider.provision(spec("0.25", "1"));
        client.resource(build("gone", "250m", "1", "1")).create();
        server.expect().patch().withPath(resizePath("gone")).andReturn(404, "not found").always();
        server.expect().get().withPath("/api/v1/namespaces/default/pods/gone").andReturn(404, "not found").always();
        pod("p1", "250m", "1", "1");

        provider.setResources("echo", limits("2", 256));

        assertThat(resizes).singleElement().asString().startsWith("p1 ");
    }

    /** Whether the pod is gone or the cluster has no resize is unknown: neither may be claimed. */
    @Test
    void aPodThatCannotBeCheckedDoesNotKeepTheOthersFromTheirLimit() {
        provider.provision(spec("0.25", "1"));
        client.resource(build("p1", "250m", "1", "1")).create();
        // The client reads the pod before it patches it; the check comes after.
        server.expect().get().withPath("/api/v1/namespaces/default/pods/p1")
                .andReturn(200, build("p1", "250m", "1", "1")).once();
        server.expect().patch().withPath(resizePath("p1")).andReturn(404, "not found").always();
        server.expect().get().withPath("/api/v1/namespaces/default/pods/p1").andReturn(403, new StatusBuilder()
                .withCode(403).withStatus("Failure").withMessage("pods \"p1\" cannot be read").build()).always();
        pod("p2", "250m", "1", "1");

        var limits = limits("2", 256);
        assertThatThrownBy(() -> provider.setResources("echo", limits))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("1 of 2")
                .hasMessageEndingWith("pods \"p1\" cannot be read");

        assertThat(resizes).singleElement().asString().startsWith("p2 ");
    }

    @Test
    void aClusterWithoutResizeSaysWhatItNeeds() {
        provider.provision(spec("0.25", "1"));
        client.resource(build("p1", "250m", "1", "1")).create();
        server.expect().patch().withPath(resizePath("p1")).andReturn(404, "not found").always();

        var limits = limits("2", 256);
        assertThatThrownBy(() -> provider.setResources("echo", limits))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Kubernetes 1.33");
    }

    @Test
    void aMissingPermissionIsNamedAndDoesNotKeepTheOtherPodsFromTheirLimit() {
        provider.provision(spec("0.25", "1"));
        client.resource(build("p1", "250m", "1", "1")).create();
        refuse("p1", "pods \"p1\" is forbidden: User \"system:serviceaccount:nf:control-plane\""
                + " cannot patch resource \"pods/resize\" in API group \"\" in the namespace \"nf\"");
        pod("p2", "250m", "1", "1");

        var limits = limits("2", 256);
        assertThatThrownBy(() -> provider.setResources("echo", limits))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Role needs the patch verb")
                .hasMessageContaining("1 of 2");

        assertThat(resizes).singleElement().asString().startsWith("p2 ");
    }

    /** Kubernetes 1.37 answers this with the same 403 as a missing permission. */
    @Test
    void aLimitTheNodeCannotHoldIsNotBlamedOnThePermission() {
        provider.provision(spec("0.25", "1"));
        client.resource(build("p1", "250m", "1", "1")).create();
        String reason = "pods \"p1\" is forbidden: node didn't have enough allocatable resources: cpu,"
                + " requested: 100000, allocatable: 4000";
        refuse("p1", reason);

        var limits = limits("100", 256);
        assertThatThrownBy(() -> provider.setResources("echo", limits))
                .isInstanceOf(IllegalStateException.class).hasMessageEndingWith("were not changed: " + reason);
    }

    @Test
    void aResizeTheNodeHasNotDoneYetIsNotCountedAsApplied() {
        provider.provision(spec("0.25", "2"));
        pod("done", "250m", "2", "2000m");
        pod("deferred", "250m", "2", "1");
        pod("starting", "250m", "2", null);

        assertThat(provider.getResourceStatus("echo")).isEqualTo(new ResourceStatus(limits("2", 256), 3, 1));
    }

    @Test
    void aPodBornLaterIsResizedWhenItsEndpointAppears() {
        provider.provision(spec("0.25", "1"));
        provider.setResources("echo", limits("2", 256));
        pod("late", "250m", "1", "1");
        assertThat(resizes).isEmpty();

        endpoint("10.0.0.9");

        awaitResizeOf("late");
    }

    /** The pass over new pods is on its own thread: the older limit it read must never land last. */
    @Test
    void aChangeDuringThePassOverNewPodsHasTheLastWord() throws Exception {
        provider.provision(spec("0.25", "1"));
        provider.setResources("echo", limits("2", 256));
        pod("late", "250m", "1", "1");
        var passStarted = new CountDownLatch(1);
        var finishPass = new CountDownLatch(1);
        // Asked for by the pass once it has read the limit to apply.
        when(clients.getObject()).thenAnswer(_ -> {
            boolean pass = StackWalker.getInstance().walk(frames ->
                    frames.anyMatch(frame -> frame.getMethodName().contains("resizeNewPods")));
            if (pass) {
                passStarted.countDown();
                finishPass.await(5, TimeUnit.SECONDS);
            }
            return client;
        });
        endpoint("10.0.0.9");
        assertThat(passStarted.await(5, TimeUnit.SECONDS)).isTrue();

        var change = Thread.startVirtualThread(() -> provider.setResources("echo", limits("3", 256)));
        change.join(Duration.ofMillis(300));
        finishPass.countDown();
        change.join();
        awaitResizeOf("late");

        // The stored pod keeps its old limit, so later passes repeat the current one.
        assertThat(resizes.getFirst()).contains("\"cpu\":\"2\"");
        assertThat(resizes.getLast()).contains("\"cpu\":\"3\"");
    }

    @Test
    void aFunctionWhoseLimitsNeverChangedIsLeftToItsTemplate() throws Exception {
        provider.provision(spec("0.25", "1"));
        pod("p1", "250m", "3", "3");

        endpoint("10.0.0.9");
        awaitReachable();

        TimeUnit.MILLISECONDS.sleep(300);
        assertThat(resizes).isEmpty();
    }

    @Test
    void aRestartResizesPodsStillAtTheTemplateLimit() {
        provider.provision(spec("0.25", "1"));
        pod("p1", "250m", "1", "1");
        Deployment before = deployment();

        restartWith(spec("0.25", "2"));

        awaitResizeOf("p1");
        assertThat(deployment().getSpec()).isEqualTo(before.getSpec());
    }

    /** Set back to the declared limit, but the control plane stopped before the pods had it. */
    @Test
    void aRestartResizesPodsLeftAtAnotherLimitThanTheTemplate() {
        provider.provision(spec("0.25", "2"));
        pod("done", "250m", "2", "2");
        pod("behind", "250m", "3", "3");

        restartWith(spec("0.25", "2"));

        awaitResizeOf("behind");
        assertThat(resizes).hasSize(1);
    }

    @Test
    void aFunctionThisProcessDoesNotOwnIsAnError() {
        var limits = limits("2", 256);
        assertThatThrownBy(() -> provider.setResources("echo", limits)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> provider.getResourceStatus("echo")).isInstanceOf(IllegalStateException.class);
    }

    private void restartWith(FunctionSpec spec) {
        new KubernetesManagedDeploymentProvider(
                new KubernetesResourceManager(clients, new KubernetesProperties("default")), clients)
                .reconcile(spec, 1, Map.of(ProvisionResult.NAMESPACE, "default",
                        ProvisionResult.DEPLOYMENT, "fn-echo", ProvisionResult.SERVICE, "fn-echo"));
    }

    private void pod(String name, String request, String limit, String applied) {
        client.resource(build(name, request, limit, applied)).create();
        resizable(name);
    }

    /** A pod at one CPU, with this memory asked for and this memory in its cgroup. */
    private void podWithMemory(String name, String request, String limit, String applied) {
        client.resource(new PodBuilder(build(name, "250m", "1", "1"))
                .editSpec().editMatchingContainer(container -> "function".equals(container.getName())).editResources()
                .addToRequests("memory", new Quantity(request)).addToLimits("memory", new Quantity(limit))
                .endResources().endContainer().endSpec()
                .editStatus().editContainerStatus(0).editResources().addToLimits("memory", new Quantity(applied))
                .endResources().endContainerStatus().endStatus().build()).create();
        resizable(name);
    }

    private void serverVersion(String minor) {
        server.setVersionInfo(new VersionInfo.Builder().withMajor("1").withMinor(minor).build());
    }

    private static ResourceQuantity limits(String cpu, Integer memoryMiB) {
        return new ResourceQuantity(cpu == null ? null : new BigDecimal(cpu), memoryMiB);
    }

    private void refuse(String pod, String message) {
        server.expect().patch().withPath(resizePath(pod)).andReturn(403, new StatusBuilder()
                .withCode(403).withReason("Forbidden").withStatus("Failure").withMessage(message).build()).always();
    }

    private void resizable(String name) {
        server.expect().patch().withPath(resizePath(name)).andReply(200, request -> {
            assertThat(request.getHeader("Content-Type")).contains("application/strategic-merge-patch+json");
            resizes.add(name + " " + request.getBody().readUtf8());
            return new PodBuilder().withNewMetadata().withName(name).endMetadata().build();
        }).always();
    }

    private static String resizePath(String pod) {
        return "/api/v1/namespaces/default/pods/" + pod + "/resize";
    }

    private static Pod build(String name, String request, String limit, String applied) {
        var pod = new PodBuilder()
                .withNewMetadata().withName(name).withNamespace("default").addToLabels("function", "echo").endMetadata()
                .withNewSpec()
                .addNewContainer().withName("sidecar").endContainer()
                .addNewContainer().withName("function").withNewResources()
                .addToRequests("cpu", new Quantity(request)).addToLimits("cpu", new Quantity(limit))
                .addToLimits("memory", new Quantity("256Mi")).endResources().endContainer()
                .endSpec()
                .withNewStatus().withPhase("Running").addNewContainerStatus().withName("function")
                .endContainerStatus().endStatus();
        if (applied == null) return pod.build();
        return pod.editStatus().editContainerStatus(0).withNewResources()
                .addToLimits("cpu", new Quantity(applied)).addToLimits("memory", new Quantity("256Mi")).endResources().endContainerStatus().endStatus().build();
    }

    private Deployment deployment() {
        return client.apps().deployments().inNamespace("default").withName("fn-echo").get();
    }

    private void endpoint(String address) {
        client.discovery().v1().endpointSlices().inNamespace("default").resource(new EndpointSliceBuilder()
                .withNewMetadata().withName("fn-echo-slice").addToLabels("kubernetes.io/service-name", "fn-echo").endMetadata()
                .withAddressType("IPv4")
                .withEndpoints(new EndpointBuilder().withAddresses(address)
                        .withNewConditions().withReady(true).endConditions().build())
                .build()).create();
    }

    private void awaitResizeOf(String pod) {
        awaitResizeOf(pod, "\"cpu\":\"2\"");
    }

    private void awaitResizeOf(String pod, String value) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (resizes.stream().noneMatch(resize -> resize.startsWith(pod + " ")) && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(resizes).anySatisfy(resize -> assertThat(resize).startsWith(pod + " ").contains(value));
    }

    private void awaitReachable() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            var target = provider.acquireInvocationTarget("echo", Map.of(), "probe", "1").target();
            if (target != null) {
                target.close();
                return;
            }
        }
        throw new AssertionError("the endpoint never reached the pool");
    }

    private static FunctionSpec memoryOnly(int memoryMiB) {
        return spec("0.25", "1").withResources(new ResourceSpec(null, limits(null, memoryMiB)));
    }

    private static FunctionSpec spec(String request, String limit) {
        return new FunctionSpec("echo", "img:latest", List.of(), Map.of(), new ResourceSpec(
                request == null ? null : new ResourceQuantity(new BigDecimal(request), null),
                new ResourceQuantity(new BigDecimal(limit), 256)), 30_000, 4, 100, 3, null,
                ExecutionMode.DEPLOYMENT, RuntimeMode.HTTP, null,
                new ScalingConfig(ScalingStrategy.INTERNAL, 1, 10, List.of()));
    }
}
