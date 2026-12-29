package it.unimib.datai.nanofaas.modules.k8s.deployment;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodListBuilder;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.controlplaneapi.registry.DeploymentMetadata;
import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;
import it.unimib.datai.nanofaas.deploymentproviderapi.FunctionUsage;
import it.unimib.datai.nanofaas.deploymentproviderapi.FunctionUsage.Status;
import it.unimib.datai.nanofaas.deploymentproviderapi.ReplicaUsage;
import it.unimib.datai.nanofaas.metrics.FunctionUsageProducer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(30)
class KubeletUsageReaderTest {
    private static final Duration SOON = Duration.ofSeconds(4);
    private static final Instant AT = Instant.parse("2026-12-28T09:00:12.298Z");

    private final List<Pod> pods = new ArrayList<>();
    /** What each kubelet answers, by the address of its node. */
    private final Map<String, String> kubelets = new ConcurrentHashMap<>();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<String> tokens = new CopyOnWriteArrayList<>();
    private final CountDownLatch release = new CountDownLatch(1);
    private volatile int apiStatus = 200;
    private volatile int kubeletStatus = 200;
    /** Who sends only the beginning of its answer. */
    private volatile String stalled;
    private HttpServer api;
    private HttpsServer nodes;
    private KubernetesClient client;
    private KubeletUsageReader reader;

    @BeforeEach
    void startCluster() throws Exception {
        api = HttpServer.create(loopback(), 0);
        api.createContext("/", exchange -> {
            requests.add(exchange.getRequestURI().toString());
            answer(exchange, apiStatus, apiStatus == 200
                    ? Serialization.asJson(new PodListBuilder().withNewMetadata().endMetadata().withItems(pods).build())
                    : "{\"kind\":\"Status\",\"apiVersion\":\"v1\",\"status\":\"Failure\",\"message\":\"pods is forbidden\",\"code\":403}");
        });
        api.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        api.start();
        nodes = HttpsServer.create(loopback(), 0);
        nodes.setHttpsConfigurator(new HttpsConfigurator(certificate()));
        nodes.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        nodes.createContext("/", exchange -> {
            String node = exchange.getRequestURI().getPath().substring(1);
            requests.add(node);
            tokens.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            String metrics = kubelets.get(node);
            if (metrics == null) {
                await(release);
                metrics = "";
            }
            answer(exchange, kubeletStatus, metrics);
        });
        nodes.start();
        connect("server-ca.crt");
    }

    @AfterEach
    void stopCluster() {
        release.countDown();
        client.close();
        api.stop(0);
        nodes.stop(0);
    }

    @Test
    void oneQuestionToEachNodeAnswersForEveryFunction() {
        run("a-1", "a", "10.0.0.1");
        run("a-2", "a", "10.0.0.2");
        run("b-1", "b", "10.0.0.1");
        run("c-1", "c", "10.0.0.2");
        kubelets.put("10.0.0.1", metrics("a-1", 1.5, 57_000_000) + metrics("b-1", 7, 1000));
        kubelets.put("10.0.0.2", metrics("a-2", 0.25, 2000) + metrics("c-1", 3, 3000));

        assertThat(reader.usage("a", SOON)).isEqualTo(available(
                new ReplicaUsage("a-1", AT, 1.5, 57_000_000), new ReplicaUsage("a-2", AT, 0.25, 2000)));
        assertThat(reader.usage("b", SOON)).isEqualTo(available(new ReplicaUsage("b-1", AT, 7, 1000)));
        assertThat(reader.usage("c", SOON)).isEqualTo(available(new ReplicaUsage("c-1", AT, 3, 3000)));
        assertThat(requests).hasSize(3).contains("10.0.0.1", "10.0.0.2")
                .first().asString().startsWith("/api/v1/namespaces/functions/pods?")
                .contains("labelSelector=app%3Dnanofaas").contains("resourceVersion=0");
        assertThat(tokens).containsOnly("Bearer secret");

        reader.sharedFor = Duration.ZERO;
        reader.usage("a", SOON);
        assertThat(requests).hasSize(6);
    }

    @Test
    void onlyTheContainerOfTheFunctionCounts() {
        run("a-1", "a", "10.0.0.1");
        kubelets.put("10.0.0.1", """
                # HELP container_cpu_usage_seconds_total [STABLE] Cumulative cpu time consumed by the container in core-seconds
                # TYPE container_cpu_usage_seconds_total counter
                """ + metrics("a-1", 1.5, 5000) + """
                container_cpu_usage_seconds_total{container="proxy",namespace="functions",pod="a-1"} 100 1798448412298
                container_cpu_usage_seconds_total{container="function",namespace="other",pod="a-1"} 200 1798448412298
                container_memory_working_set_bytes{container="proxy",namespace="functions",pod="a-1"} 100 1798448412298
                container_memory_working_set_bytes{container="function",namespace="other",pod="a-1"} 200 1798448412298
                pod_cpu_usage_seconds_total{namespace="functions",pod="a-1"} 300 1798448412298
                """);
        assertThat(reader.usage("a", SOON)).isEqualTo(available(new ReplicaUsage("a-1", AT, 1.5, 5000)));
    }

    @Test
    void podsThatDoNotRunOrAreGoingAwayDoNotCount() {
        pods.add(pod("a-1", "a", null).editStatus().withPhase("Pending").endStatus().build());
        pods.add(pod("a-2", "a", "10.0.0.1").editMetadata().withDeletionTimestamp("2026-12-28T09:00:00Z").endMetadata().build());
        pods.add(pod("a-3", "a", "10.0.0.1").editStatus().withPhase("Succeeded").endStatus().build());
        // Its phase stays "Running" between a crash and the next.
        pods.add(pod("a-4", "a", "10.0.0.1").editStatus().editMatchingContainerStatus(it -> "function".equals(it.getName()))
                .withNewState().withNewWaiting().withReason("CrashLoopBackOff").endWaiting().endState()
                .endContainerStatus().endStatus().build());
        assertThat(reader.usage("a", SOON)).isEqualTo(available());
        assertThat(reader.usage("never seen", SOON)).isEqualTo(available());
        assertThat(requests).hasSize(1);
    }

    @Test
    void aPodNotMeasuredYetIsMissingAndNotZero() {
        run("a-1", "a", "10.0.0.1");
        run("a-2", "a", "10.0.0.1");
        // Both lines, or none: the CPU alone is there for a moment after a container starts.
        kubelets.put("10.0.0.1", metrics("a-1", 1, 1000) + metrics("a-2", 2, 1000).lines().findFirst().orElseThrow() + "\n");
        var usage = reader.usage("a", SOON);
        assertThat(usage.status()).isEqualTo(Status.PARTIAL);
        assertThat(usage.replicas()).containsExactly(new ReplicaUsage("a-1", AT, 1, 1000));
        assertThat(usage.reason()).contains("a-2").contains("not measured");
    }

    @Test
    void aNodeThatDoesNotAnswerOnlyLosesItsOwnPods() {
        run("a-1", "a", "10.0.0.1");
        run("b-1", "b", "10.0.0.2");
        kubelets.put("10.0.0.1", metrics("a-1", 1, 1000));
        reader.answerWithin = Duration.ofSeconds(1);
        long start = System.nanoTime();
        assertThat(reader.usage("a", SOON).status()).isEqualTo(Status.AVAILABLE);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));

        var stuck = reader.usage("b", SOON);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).as("long before the deadline").isLessThan(Duration.ofSeconds(2));
        assertThat(stuck.status()).isEqualTo(Status.UNAVAILABLE);
        assertThat(stuck.reason()).contains("10.0.0.2").contains("did not answer in time");
    }

    /** A node or an API server went away in the middle of its answer, and nobody closed the connection. */
    /** The producer reads four functions at a time: the silent node must let go of them before its deadline. */
    @Test
    void manyFunctionsOnASilentNodeDoNotHideTheOthers() {
        var functions = new ArrayList<RegisteredFunction>();
        for (String name : List.of("s1", "s2", "s3", "s4", "s5", "s6", "good")) {
            run(name + "-1", name, name.equals("good") ? "10.0.0.1" : "10.0.0.9");
            functions.add(new RegisteredFunction(new FunctionSpec(name, "image", null, null, null, 1000, 1, 1, 0,
                    null, ExecutionMode.DEPLOYMENT, null, null, null),
                    new DeploymentMetadata(ExecutionMode.DEPLOYMENT, ExecutionMode.DEPLOYMENT, "k8s", null, null,
                            Map.of(), 1, null, null)));
        }
        kubelets.put("10.0.0.1", metrics("good-1", 1.5, 57_000_000));
        var registry = new SimpleMeterRegistry();
        long start = System.nanoTime();

        try (var producer = new FunctionUsageProducer(registry, () -> functions, Map.of("k8s", reader::usage))) {
            producer.read(120_000);
        }

        assertThat(Duration.ofNanos(System.nanoTime() - start)).as("before the deadline").isLessThan(SOON);
        assertThat(registry.find("function_replicas_measured").gauges())
                .filteredOn(gauge -> gauge.value() == 1)
                .extracting(gauge -> gauge.getId().getTag("function")).containsExactly("good");
    }

    @Test
    void anAnswerThatNeverEndsIsAskedAgain() {
        run("a-1", "a", "10.0.0.1");
        kubelets.put("10.0.0.1", metrics("a-1", 1, 1000));
        reader.sharedFor = Duration.ZERO;
        Duration enough = reader.answerWithin;
        for (String endless : List.of("/api/v1/namespaces/functions/pods", "10.0.0.1")) {
            stalled = endless;
            reader.answerWithin = Duration.ofMillis(300);
            assertThat(reader.usage("a", SOON).reason()).contains(endless.startsWith("/")
                    ? "did not list the pods in time" : "10.0.0.1 did not answer in time");
            stalled = null;
            reader.answerWithin = enough;
            assertThat(reader.usage("a", SOON)).isEqualTo(available(new ReplicaUsage("a-1", AT, 1, 1000)));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403})
    void aRefusalNamesThePermissionToGive(int status) {
        run("a-1", "a", "10.0.0.1");
        kubelets.put("10.0.0.1", "Forbidden");
        kubeletStatus = status;
        var usage = reader.usage("a", SOON);
        assertThat(usage.status()).isEqualTo(Status.UNAVAILABLE);
        assertThat(usage.reason()).contains("10.0.0.1").contains("'get'").contains("'nodes/metrics'").contains("rbac.nodeMetrics");
    }

    @Test
    void anotherFailureSaysWhatTheKubeletAnswered() {
        run("a-1", "a", "10.0.0.1");
        kubelets.put("10.0.0.1", "");
        kubeletStatus = 500;
        assertThat(reader.usage("a", SOON).reason()).contains("10.0.0.1").contains("500");
    }

    /** The token opens the whole cluster to whoever gets it. */
    @Test
    void aKubeletTheClusterDidNotCertifyNeverSeesTheToken() {
        connect("other-ca.crt");
        run("a-1", "a", "10.0.0.1");
        kubelets.put("10.0.0.1", metrics("a-1", 1, 1000));
        var usage = reader.usage("a", SOON);
        assertThat(usage.status()).isEqualTo(Status.UNAVAILABLE);
        assertThat(usage.reason()).contains("10.0.0.1").contains("certificate");
        assertThat(tokens).isEmpty();
    }

    @Test
    void anUnreachableNodeSaysSoAtOnce() {
        connect("server-ca.crt", node -> "https://127.0.0.1:1/metrics/resource");
        run("a-1", "a", "10.0.0.1");
        long start = System.nanoTime();
        assertThat(reader.usage("a", SOON).reason()).contains("10.0.0.1").contains("cannot be reached");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
    }

    @Test
    void podsThatCannotBeListedAreAReason() {
        apiStatus = 403;
        var usage = reader.usage("a", SOON);
        assertThat(usage.status()).isEqualTo(Status.UNAVAILABLE);
        assertThat(usage.reason()).contains("pods is forbidden");
    }

    @Test
    void anAddressOfVersionSixGoesInBrackets() {
        assertThat(KubeletUsageReader.metricsUrl("10.0.0.1")).isEqualTo("https://10.0.0.1:10250/metrics/resource");
        assertThat(KubeletUsageReader.metricsUrl("fd00::1")).isEqualTo("https://[fd00::1]:10250/metrics/resource");
    }

    private void connect(String ca) {
        connect(ca, node -> "https://127.0.0.1:" + nodes.getAddress().getPort() + "/" + node);
    }

    private void connect(String ca, UnaryOperator<String> kubeletUrl) {
        if (client != null) {
            client.close();
        }
        client = new KubernetesClientBuilder().withConfig(new ConfigBuilder(Config.empty())
                .withMasterUrl("http://127.0.0.1:" + api.getAddress().getPort()).withOauthToken("secret")
                .withCaCertFile(resource(ca)).build()).build();
        reader = new KubeletUsageReader(() -> client, () -> "functions", kubeletUrl);
    }

    private static String resource(String name) {
        try {
            return Path.of(KubeletUsageReaderTest.class.getResource("/fake-api-server/" + name).toURI()).toString();
        } catch (java.net.URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    private void run(String name, String function, String node) {
        pods.add(pod(name, function, node).build());
    }

    private static PodBuilder pod(String name, String function, String node) {
        return new PodBuilder().withNewMetadata().withName(name).withNamespace("functions")
                .addToLabels("app", "nanofaas").addToLabels("function", function).endMetadata()
                .withNewStatus().withPhase("Running").withHostIP(node)
                .addNewContainerStatus().withName("proxy").withNewState().withNewRunning().endRunning().endState().endContainerStatus()
                .addNewContainerStatus().withName("function").withNewState().withNewRunning().endRunning().endState().endContainerStatus()
                .endStatus();
    }

    private static String metrics(String pod, double cpuSeconds, long memoryBytes) {
        String labels = "{container=\"function\",namespace=\"functions\",pod=\"" + pod + "\"} ";
        return "container_cpu_usage_seconds_total" + labels + cpuSeconds + " " + AT.toEpochMilli() + "\n"
                + "container_memory_working_set_bytes" + labels + (double) memoryBytes + " " + AT.toEpochMilli() + "\n";
    }

    private static FunctionUsage available(ReplicaUsage... replicas) {
        return new FunctionUsage(Status.AVAILABLE, null, List.of(replicas));
    }

    private static InetSocketAddress loopback() {
        return new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
    }

    private static SSLContext certificate() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream in = KubeletUsageReaderTest.class.getResourceAsStream("/fake-api-server/server.p12")) {
            keyStore.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(keyStore, "changeit".toCharArray());
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(keys.getKeyManagers(), null, null);
        return tls;
    }

    private void answer(HttpExchange exchange, int status, String content) throws IOException {
        byte[] body = content.getBytes(StandardCharsets.UTF_8);
        if (stalled != null && exchange.getRequestURI().getPath().endsWith(stalled)) {
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body, 0, 20);
            exchange.getResponseBody().flush();
            await(release);
        }
        exchange.getResponseHeaders().add("Content-Type", content.startsWith("{") ? "application/json" : "text/plain");
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }
}
