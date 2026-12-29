package it.unimib.datai.nanofaas.modules.k8s.deployment;

import io.fabric8.kubernetes.api.model.ListOptionsBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodStatus;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.RequestConfigBuilder;
import io.fabric8.kubernetes.client.http.HttpClient;
import io.fabric8.kubernetes.client.http.HttpResponse;
import it.unimib.datai.nanofaas.deploymentproviderapi.FunctionUsage;
import it.unimib.datai.nanofaas.deploymentproviderapi.FunctionUsage.Status;
import it.unimib.datai.nanofaas.deploymentproviderapi.ReplicaUsage;

import java.security.cert.CertPathBuilderException;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the kubelets measure of the pods of functions. One question to each node answers for every
 * function: they share it when they are read at the same time.
 */
final class KubeletUsageReader {
    private static final int PORT = 10250;
    /** Part of the stable metrics of Kubernetes, whose labels do not change and are sorted. */
    private static final Pattern MEASUREMENT = Pattern.compile("^container_(cpu_usage_seconds_total|memory_working_set_bytes)"
            + "\\{container=\"function\",namespace=\"([^\"]*)\",pod=\"([^\"]*)\"} (\\S+) (\\d{1,18})$", Pattern.MULTILINE);

    private record Snapshot(Map<String, List<Pod>> podsByFunction,
                            Map<String, CompletableFuture<Map<String, ReplicaUsage>>> usageByNode) { }

    /** Shorter than the time between two readings. */
    Duration sharedFor = Duration.ofSeconds(5);
    /**
     * Shorter than a reading lasts: the functions with a pod on a node that is silent must not keep
     * the others waiting until it is too late.
     */
    Duration answerWithin = Duration.ofSeconds(3);

    private final Supplier<KubernetesClient> clients;
    private final Supplier<String> namespace;
    private final UnaryOperator<String> kubeletUrl;
    private CompletableFuture<Snapshot> latest;
    private long takenAt;

    KubeletUsageReader(Supplier<KubernetesClient> clients, Supplier<String> namespace) {
        this(clients, namespace, KubeletUsageReader::metricsUrl);
    }

    KubeletUsageReader(Supplier<KubernetesClient> clients, Supplier<String> namespace, UnaryOperator<String> kubeletUrl) {
        this.clients = clients;
        this.namespace = namespace;
        this.kubeletUrl = kubeletUrl;
    }

    static String metricsUrl(String node) {
        return "https://" + (node.contains(":") ? "[" + node + "]" : node) + ":" + PORT + "/metrics/resource";
    }

    /** Waits only for the nodes that run a pod of this function. */
    FunctionUsage usage(String functionName, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        var read = new ArrayList<ReplicaUsage>();
        String reason = null;
        try {
            Snapshot snapshot = answer(snapshot(), deadline);
            for (Pod pod : snapshot.podsByFunction().getOrDefault(functionName, List.of())) {
                String node = pod.getStatus().getHostIP();
                String name = pod.getMetadata().getName();
                try {
                    ReplicaUsage usage = answer(snapshot.usageByNode().get(node), deadline).get(name);
                    if (usage == null) {
                        reason = "the kubelet of node " + node + " has not measured pod " + name + " yet";
                    } else {
                        read.add(usage);
                    }
                } catch (TimeoutException _) {
                    reason = "the kubelet of node " + node + " did not answer in time";
                } catch (ExecutionException failure) {
                    reason = "the kubelet of node " + node + " " + why(failure.getCause());
                }
            }
        } catch (TimeoutException _) {
            reason = "Kubernetes did not list the pods in time";
        } catch (ExecutionException failure) {
            reason = "Kubernetes did not list the pods: " + failure.getCause().getMessage();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return FunctionUsage.unavailable("the control plane is stopping");
        }
        if (reason == null) {
            return new FunctionUsage(Status.AVAILABLE, null, read);
        }
        return read.isEmpty() ? FunctionUsage.unavailable(reason) : new FunctionUsage(Status.PARTIAL, reason, read);
    }

    private static <T> T answer(Future<T> future, long deadline)
            throws InterruptedException, ExecutionException, TimeoutException {
        try {
            return future.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof TimeoutException late) {
                throw late;
            }
            throw failure;
        }
    }

    private synchronized CompletableFuture<Snapshot> snapshot() {
        if (latest == null || latest.isDone() && System.nanoTime() - takenAt >= sharedFor.toNanos()) {
            takenAt = System.nanoTime();
            latest = inTime(CompletableFuture.supplyAsync(this::take, Thread::startVirtualThread));
        }
        return latest;
    }

    /** The timeout of the client ends with the headers, and an answer can stop after them. */
    private <T> CompletableFuture<T> inTime(CompletableFuture<T> answer) {
        return answer.orTimeout(answerWithin.toMillis(), TimeUnit.MILLISECONDS);
    }

    private Snapshot take() {
        KubernetesClient client = clients.get();
        String functions = namespace.get();
        var podsByFunction = new HashMap<String, List<Pod>>();
        var usageByNode = new HashMap<String, CompletableFuture<Map<String, ReplicaUsage>>>();
        // A kubelet that fails is asked again at the next reading: trying at once would only hide why.
        HttpClient http = client.getHttpClient().newBuilder().tag(new RequestConfigBuilder()
                .withRequestRetryBackoffLimit(0).build()).build();
        // Version 0 is what the API server has in memory: the list costs it nothing.
        for (Pod pod : client.pods().inNamespace(functions).withLabel("app", "nanofaas")
                .list(new ListOptionsBuilder().withResourceVersion("0").build()).getItems()) {
            if (pod.getMetadata().getDeletionTimestamp() == null && runs(pod.getStatus())) {
                podsByFunction.computeIfAbsent(pod.getMetadata().getLabels().get("function"), _ -> new ArrayList<>()).add(pod);
                usageByNode.computeIfAbsent(pod.getStatus().getHostIP(), node -> inTime(ask(http, node, functions)));
            }
        }
        return new Snapshot(podsByFunction, usageByNode);
    }

    /** The phase of a pod that keeps crashing stays "Running", but no container is measured. */
    private static boolean runs(PodStatus status) {
        return status != null && "Running".equals(status.getPhase()) && status.getHostIP() != null
                && status.getContainerStatuses().stream().anyMatch(container -> "function".equals(container.getName())
                        && container.getState() != null && container.getState().getRunning() != null);
    }

    /** The client gives its token only to a node with a certificate of the cluster. */
    private CompletableFuture<Map<String, ReplicaUsage>> ask(HttpClient http, String node, String functions) {
        // After the answer was given up, this closes the connection to a node that is silent.
        var request = http.newHttpRequestBuilder().uri(kubeletUrl.apply(node))
                .timeout(answerWithin.plusSeconds(1).toMillis(), TimeUnit.MILLISECONDS).build();
        return http.sendAsync(request, String.class).thenApply(answer -> read(answer, functions));
    }

    private static Map<String, ReplicaUsage> read(HttpResponse<String> answer, String functions) {
        if (answer.code() == 401 || answer.code() == 403) {
            throw new IllegalStateException("refuses to say what its pods use: the service account of the control plane"
                    + " needs 'get' on 'nodes/metrics', which the chart gives with rbac.nodeMetrics");
        }
        if (!answer.isSuccessful()) {
            throw new IllegalStateException("answered with status " + answer.code());
        }
        var cpuSeconds = new HashMap<String, Double>();
        var memoryBytes = new HashMap<String, Double>();
        var measuredAt = new HashMap<String, Instant>();
        for (Matcher found = MEASUREMENT.matcher(answer.body()); found.find();) {
            if (found.group(2).equals(functions)) {
                String pod = found.group(3);
                double value = Double.parseDouble(found.group(4));
                if (found.group(1).startsWith("cpu")) {
                    cpuSeconds.put(pod, value);
                    measuredAt.put(pod, Instant.ofEpochMilli(Long.parseLong(found.group(5))));
                } else {
                    memoryBytes.put(pod, value);
                }
            }
        }
        var usages = new HashMap<String, ReplicaUsage>();
        cpuSeconds.forEach((pod, seconds) -> {
            if (memoryBytes.containsKey(pod)) {
                usages.put(pod, new ReplicaUsage(pod, measuredAt.get(pod), seconds, memoryBytes.get(pod).longValue()));
            }
        });
        return usages;
    }

    private static String why(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof CertificateException || cause instanceof CertPathValidatorException
                    || cause instanceof CertPathBuilderException) {
                return "has a certificate this cluster did not sign: " + cause.getMessage();
            }
        }
        return failure instanceof IllegalStateException ? failure.getMessage() : "cannot be reached: " + failure;
    }
}
