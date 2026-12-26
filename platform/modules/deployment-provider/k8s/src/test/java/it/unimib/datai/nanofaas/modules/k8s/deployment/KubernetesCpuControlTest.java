package it.unimib.datai.nanofaas.modules.k8s.deployment;

import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.discovery.v1.EndpointBuilder;
import io.fabric8.kubernetes.api.model.discovery.v1.EndpointSliceBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.ResourceQuantity;
import it.unimib.datai.nanofaas.common.model.ResourceSpec;
import it.unimib.datai.nanofaas.common.model.RuntimeMode;
import it.unimib.datai.nanofaas.common.model.ScalingConfig;
import it.unimib.datai.nanofaas.common.model.ScalingStrategy;
import it.unimib.datai.nanofaas.deploymentproviderapi.CpuStatus;
import it.unimib.datai.nanofaas.deploymentproviderapi.ProvisionResult;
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
class KubernetesCpuControlTest {
    private static final BigDecimal TWO = new BigDecimal("2");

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

        provider.setCpu("echo", new BigDecimal("1.5"));

        String onlyTheLimit = "{\"spec\":{\"containers\":[{\"name\":\"function\",\"resources\":{\"limits\":{\"cpu\":\"1500m\"}}}]}}";
        assertThat(resizes).containsExactlyInAnyOrder("p1 " + onlyTheLimit, "p2 " + onlyTheLimit);
        assertThat(deployment()).isEqualTo(before);
        assertThat(provider.supportsCpuControl()).isTrue();
    }

    @Test
    void aRequestEqualToTheLimitInThePodMovesWithIt() {
        // Only the limit is declared: Kubernetes gave the pod a request equal to it.
        provider.provision(spec(null, "1"));
        pod("p1", "1000m", "1", "1");

        provider.setCpu("echo", TWO);

        assertThat(resizes).singleElement().asString()
                .contains("\"limits\":{\"cpu\":\"2\"}").contains("\"requests\":{\"cpu\":\"2\"}");
    }

    @Test
    void podsAtTheLimitOrOnTheirWayOutAreNotTouched() {
        provider.provision(spec("0.25", "1"));
        pod("same", "250m", "2000m", "2");
        client.resource(new PodBuilder(build("finished", "250m", "1", "1"))
                .editStatus().withPhase("Succeeded").endStatus().build()).create();
        resizable("finished");

        provider.setCpu("echo", TWO);

        assertThat(resizes).isEmpty();
        assertThat(provider.getCpuStatus("echo")).isEqualTo(new CpuStatus(TWO, 1, 1));
    }

    @Test
    void aPodThatVanishedIsNotAFailure() {
        provider.provision(spec("0.25", "1"));
        client.resource(build("gone", "250m", "1", "1")).create();
        server.expect().patch().withPath(resizePath("gone")).andReturn(404, "not found").always();
        server.expect().get().withPath("/api/v1/namespaces/default/pods/gone").andReturn(404, "not found").always();
        pod("p1", "250m", "1", "1");

        provider.setCpu("echo", TWO);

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

        assertThatThrownBy(() -> provider.setCpu("echo", TWO))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("1 of 2")
                .hasMessageEndingWith("pods \"p1\" cannot be read");

        assertThat(resizes).singleElement().asString().startsWith("p2 ");
    }

    @Test
    void aClusterWithoutResizeSaysWhatItNeeds() {
        provider.provision(spec("0.25", "1"));
        client.resource(build("p1", "250m", "1", "1")).create();
        server.expect().patch().withPath(resizePath("p1")).andReturn(404, "not found").always();

        assertThatThrownBy(() -> provider.setCpu("echo", TWO))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Kubernetes 1.33");
    }

    @Test
    void aMissingPermissionIsNamedAndDoesNotKeepTheOtherPodsFromTheirLimit() {
        provider.provision(spec("0.25", "1"));
        client.resource(build("p1", "250m", "1", "1")).create();
        refuse("p1", "pods \"p1\" is forbidden: User \"system:serviceaccount:nf:control-plane\""
                + " cannot patch resource \"pods/resize\" in API group \"\" in the namespace \"nf\"");
        pod("p2", "250m", "1", "1");

        assertThatThrownBy(() -> provider.setCpu("echo", TWO))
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

        assertThatThrownBy(() -> provider.setCpu("echo", new BigDecimal("100")))
                .isInstanceOf(IllegalStateException.class).hasMessageEndingWith("was not changed: " + reason);
    }

    @Test
    void aResizeTheNodeHasNotDoneYetIsNotCountedAsApplied() {
        provider.provision(spec("0.25", "2"));
        pod("done", "250m", "2", "2000m");
        pod("deferred", "250m", "2", "1");
        pod("starting", "250m", "2", null);

        assertThat(provider.getCpuStatus("echo")).isEqualTo(new CpuStatus(TWO, 3, 1));
    }

    @Test
    void aPodBornLaterIsResizedWhenItsEndpointAppears() {
        provider.provision(spec("0.25", "1"));
        provider.setCpu("echo", TWO);
        pod("late", "250m", "1", "1");
        assertThat(resizes).isEmpty();

        endpoint("10.0.0.9");

        awaitResizeOf("late");
    }

    /** The pass over new pods is on its own thread: the older limit it read must never land last. */
    @Test
    void aChangeDuringThePassOverNewPodsHasTheLastWord() throws Exception {
        provider.provision(spec("0.25", "1"));
        provider.setCpu("echo", TWO);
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

        var change = Thread.startVirtualThread(() -> provider.setCpu("echo", new BigDecimal("3")));
        change.join(Duration.ofMillis(300));
        finishPass.countDown();
        change.join();
        awaitResizeOf("late");

        // The stored pod keeps its old limit, so later passes repeat the current one.
        assertThat(resizes.getFirst()).contains("\"cpu\":\"2\"");
        assertThat(resizes.getLast()).contains("\"cpu\":\"3\"");
    }

    @Test
    void aFunctionWhoseCpuNeverChangedIsLeftToItsTemplate() throws Exception {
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
        assertThatThrownBy(() -> provider.setCpu("echo", TWO)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> provider.getCpuStatus("echo")).isInstanceOf(IllegalStateException.class);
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
                .addToLimits("cpu", new Quantity(applied)).endResources().endContainerStatus().endStatus().build();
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
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (resizes.stream().noneMatch(resize -> resize.startsWith(pod + " ")) && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(resizes).anySatisfy(resize -> assertThat(resize).startsWith(pod + " ").contains("\"cpu\":\"2\""));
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

    private static FunctionSpec spec(String request, String limit) {
        return new FunctionSpec("echo", "img:latest", List.of(), Map.of(), new ResourceSpec(
                request == null ? null : new ResourceQuantity(new BigDecimal(request), null),
                new ResourceQuantity(new BigDecimal(limit), 256)), 30_000, 4, 100, 3, null,
                ExecutionMode.DEPLOYMENT, RuntimeMode.HTTP, null,
                new ScalingConfig(ScalingStrategy.INTERNAL, 1, 10, List.of()));
    }
}
