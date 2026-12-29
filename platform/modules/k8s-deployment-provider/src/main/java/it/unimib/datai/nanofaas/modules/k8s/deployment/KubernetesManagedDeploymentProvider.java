package it.unimib.datai.nanofaas.modules.k8s.deployment;

import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodStatus;
import io.fabric8.kubernetes.client.KubernetesClient;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.ResourceQuantity;
import it.unimib.datai.nanofaas.containerdeployment.ManagedReplicaPoolFactory;
import it.unimib.datai.nanofaas.containerdeployment.ManagedReplicaSet;
import it.unimib.datai.nanofaas.deploymentproviderapi.FunctionUsage;
import it.unimib.datai.nanofaas.deploymentproviderapi.FunctionUsageSource;
import it.unimib.datai.nanofaas.deploymentproviderapi.ManagedDeploymentProvider;
import it.unimib.datai.nanofaas.deploymentproviderapi.ManagedTargetResolution;
import it.unimib.datai.nanofaas.deploymentproviderapi.ProvisionResult;
import it.unimib.datai.nanofaas.deploymentproviderapi.ReplicaStatus;
import it.unimib.datai.nanofaas.deploymentproviderapi.ResourceStatus;
import it.unimib.datai.nanofaas.modules.k8s.dispatch.KubernetesDeploymentBuilder;
import it.unimib.datai.nanofaas.modules.k8s.dispatch.KubernetesResourceManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Kubernetes backend. The control plane picks the pod of every invocation itself, from the ready
 * endpoints of the function's headless Service, through the same replica pool the local container
 * providers use: kube-proxy balanced per connection, so pods added by a scale-up could stay idle
 * behind the connections the control plane kept open.
 */
@Component
public class KubernetesManagedDeploymentProvider implements ManagedDeploymentProvider, FunctionUsageSource, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(KubernetesManagedDeploymentProvider.class);

    public static final String BACKEND_ID = "k8s";
    private static final int DEFAULT_CONCURRENCY = 4;
    private static final long DEFAULT_TIMEOUT_MS = 30_000;

    private final KubernetesResourceManager resourceManager;
    private final ObjectProvider<KubernetesClient> clients;
    private final KubeletUsageReader usageReader;
    private final ManagedReplicaPoolFactory pools = new ManagedReplicaPoolFactory();
    /** Keyed by Service name, which is what an EndpointSlice names. */
    private final ConcurrentMap<String, FunctionPods> functions = new ConcurrentHashMap<>();
    private volatile EndpointSliceWatcher watcher;

    private static final class FunctionPods {
        final ManagedReplicaSet pool;
        volatile FunctionSpec spec;
        volatile int backends;
        /** New pods are born with the template's limits, which are no longer the function's. */
        volatile boolean resized;
        /** Held while pods are resized, so that older limits are never applied after newer ones. */
        final ReentrantLock resizing = new ReentrantLock();
        final AtomicBoolean resizeQueued = new AtomicBoolean();

        FunctionPods(ManagedReplicaSet pool, FunctionSpec spec) {
            this.pool = pool;
            this.spec = spec;
        }
    }

    public KubernetesManagedDeploymentProvider(KubernetesResourceManager resourceManager,
                                               ObjectProvider<KubernetesClient> clients) {
        this.resourceManager = resourceManager;
        this.clients = clients;
        this.usageReader = new KubeletUsageReader(() -> clients.getObject(), () -> resourceManager.getResolvedNamespace());
    }

    @Override
    public String backendId() {
        return BACKEND_ID;
    }

    @Override
    public boolean isAvailable() {
        // Bean creation already proves the Fabric8 client boundary is wired for this module.
        return true;
    }

    @Override
    public boolean supports(FunctionSpec spec) {
        return spec.executionMode() == ExecutionMode.DEPLOYMENT;
    }

    @Override
    public ManagedTargetResolution acquireInvocationTarget(String functionName, Map<String, String> deploymentObjects,
                                                           String executionId, String dispatchAttempt) {
        // No lifecycle lock: the pool's own monitor fences what matters, and dispatch must not wait
        // for provisioning or scaling of this or any other function.
        var pods = functions.get(KubernetesDeploymentBuilder.serviceName(functionName));
        if (pods == null) return ManagedTargetResolution.UNAVAILABLE;
        var target = pods.pool.acquire(executionId, dispatchAttempt);
        return target == null ? ManagedTargetResolution.UNAVAILABLE : ManagedTargetResolution.reserved(target);
    }

    @Override
    public ProvisionResult provision(FunctionSpec spec) {
        // Watcher first: one that cannot start (no endpointslices permission) must fail the
        // registration before anything is created, not leave its Deployment and Service behind.
        startWatching();
        resourceManager.provision(spec);
        follow(spec);
        return new ProvisionResult(null, backendId(), Map.of(
                ProvisionResult.DEPLOYMENT, KubernetesDeploymentBuilder.deploymentName(spec.name()),
                ProvisionResult.SERVICE, KubernetesDeploymentBuilder.serviceName(spec.name()),
                ProvisionResult.NAMESPACE, resourceManager.getResolvedNamespace()));
    }

    @Override
    public ProvisionResult reconcile(FunctionSpec spec,
                                     int desiredReplicas,
                                     Map<String, String> deploymentObjects) {
        startWatching();
        ProvisionResult result = resourceManager.reconcile(spec, desiredReplicas, deploymentObjects);
        follow(spec);
        if (resourceManager.limitsDiffer(spec)) {
            String service = KubernetesDeploymentBuilder.serviceName(spec.name());
            functions.get(service).resized = true;
            resizeNewPods(service);
        }
        return result;
    }

    @Override
    public void updateSpec(FunctionSpec spec) {
        String service = KubernetesDeploymentBuilder.serviceName(spec.name());
        var pods = functions.get(service);
        if (pods == null) return;
        pods.spec = spec;
        refresh(service);
        // The pool's limits first: they cannot fail, and a failure below leaves the update pending
        // for a retry that repeats both.
        resourceManager.updatePodEnvironment(spec);
    }

    @Override
    public void awaitRollout(FunctionSpec spec) {
        int desired = resourceManager.awaitRollout(spec);
        String service = KubernetesDeploymentBuilder.serviceName(spec.name());
        var pods = functions.get(service);
        if (pods == null || watcher == null) throw new IllegalStateException("Function pool missing");
        // Deployment availability can precede removal of the old pod from the informer.
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        do {
            var current = clients.getObject().pods().inNamespace(resourceManager.getResolvedNamespace())
                    .withLabel("function", spec.name()).list().getItems();
            if (routesMatch(current, desired, refresh(service))) return;
            try {
                Thread.sleep(200);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted waiting for function routes", interrupted);
            }
        } while (System.nanoTime() < deadline);
        throw new IllegalStateException("Function routes have not converged");
    }

    static boolean routesMatch(List<Pod> pods, int desired, List<String> backends) {
        var addresses = new java.util.HashSet<String>();
        for (String backend : backends) {
            String host = java.net.URI.create(backend).getHost();
            addresses.add(host.startsWith("[") ? host.substring(1, host.length() - 1) : host);
        }
        int active = 0;
        for (Pod pod : pods) {
            if (pod.getMetadata().getDeletionTimestamp() != null) continue;
            var status = pod.getStatus();
            if (status == null) return false;
            if (!removeAddresses(status, addresses)) return false;
            active++;
        }
        return active == desired && addresses.isEmpty();
    }

    /** Whether the pod had at least one. */
    private static boolean removeAddresses(PodStatus status, Set<String> addresses) {
        boolean found = addresses.remove(status.getPodIP());
        if (status.getPodIPs() != null) {
            for (var ip : status.getPodIPs()) found |= addresses.remove(ip.getIp());
        }
        return found;
    }

    @Override
    public void verifyDeploymentObjects(String functionName, Map<String, String> deploymentObjects) {
        resourceManager.verifyDeploymentObjects(functionName, deploymentObjects);
    }

    @Override
    public void deprovision(String functionName) {
        // Resources first: when a delete fails the function is restored without a reconcile, and its
        // pods are still serving, so its pool must still be there. The generation fence already
        // stops new dispatch while the removal runs.
        resourceManager.deprovision(functionName);
        var pods = functions.remove(KubernetesDeploymentBuilder.serviceName(functionName));
        if (pods != null) pods.pool.close();
    }

    @Override
    public void setReplicas(String functionName, int replicas) {
        resourceManager.setReplicas(functionName, replicas);
    }

    @Override
    public boolean supportsResourceControl() {
        return true;
    }

    @Override
    public void validateLimits(String functionName, ResourceQuantity limits) {
        resourceManager.validateMemory(functionName, limits.memoryMiB());
    }

    @Override
    public void setResources(String functionName, ResourceQuantity limits) {
        var pods = requireFunction(functionName);
        pods.resizing.lock();
        try {
            pods.spec = pods.spec.withResources(pods.spec.resources().withLimits(limits));
            pods.resized = true;
            resourceManager.resizePods(pods.spec);
        } finally {
            pods.resizing.unlock();
        }
    }

    @Override
    public ResourceStatus getResourceStatus(String functionName) {
        return resourceManager.getResourceStatus(requireFunction(functionName).spec);
    }

    private FunctionPods requireFunction(String functionName) {
        var pods = functions.get(KubernetesDeploymentBuilder.serviceName(functionName));
        if (pods == null) {
            throw new IllegalStateException("Function '" + functionName + "' is not deployed on backend '" + backendId() + "'");
        }
        return pods;
    }

    /**
     * Resizes the pods created since the last pass, off the informer's thread. At most one pass runs
     * and one waits for a function; the watcher's periodic resync retries what failed.
     */
    private void resizeNewPods(String service) {
        var pods = functions.get(service);
        if (pods == null || !pods.resized || !pods.resizeQueued.compareAndSet(false, true)) return;
        Thread.startVirtualThread(() -> {
            pods.resizing.lock();
            try {
                // Before the pods are listed: a change from here on queues another pass.
                pods.resizeQueued.set(false);
                if (functions.get(service) == pods) resourceManager.resizePods(pods.spec);
            } catch (RuntimeException failure) {
                log.warn("New pods of {} still have the limits of their template: {}", service, failure.getMessage());
            } finally {
                pods.resizing.unlock();
            }
        });
    }

    @Override
    public FunctionUsage usage(String functionName, Duration timeout) {
        return usageReader.usage(functionName, timeout);
    }

    @Override
    public int getReadyReplicas(String functionName) {
        return getReplicaStatus(functionName).readyReplicas();
    }

    /**
     * Desired is the Deployment's; ready is what both the Deployment and the pool agree on. The
     * wake-up gate releases the first dispatch on ready, and each source lags the other at one end:
     * the Deployment can count a new pod before its endpoint reaches the pool (dispatch would meet
     * an empty pool), and the pool can still hold a terminating pod the Deployment already stopped
     * counting (dispatch would meet a dying pod).
     */
    @Override
    public ReplicaStatus getReplicaStatus(String functionName) {
        ReplicaStatus deployment = resourceManager.getReplicaStatus(functionName);
        var pods = functions.get(KubernetesDeploymentBuilder.serviceName(functionName));
        int reachable = pods == null ? 0 : pods.backends;
        return new ReplicaStatus(deployment.desiredReplicas(),
                Math.min(deployment.desiredReplicas(), Math.min(deployment.readyReplicas(), reachable)));
    }

    @Override
    public void close() {
        var current = watcher;
        if (current != null) current.close();
        functions.values().forEach(pods -> pods.pool.close());
        functions.clear();
        pools.close();
    }

    private void follow(FunctionSpec spec) {
        String service = KubernetesDeploymentBuilder.serviceName(spec.name());
        functions.compute(service, (name, existing) -> {
            if (existing == null) return new FunctionPods(pools.create(spec.name()), spec);
            existing.spec = spec;
            return existing;
        });
        // Slices listed before the function existed produced no event for it: read them now.
        refresh(service);
    }

    private void startWatching() {
        if (watcher != null) return;
        synchronized (this) {
            if (watcher != null) return;
            var started = new EndpointSliceWatcher(clients.getObject(), resourceManager.getResolvedNamespace(), service -> {
                refresh(service);
                resizeNewPods(service);
            });
            started.start();
            watcher = started;
        }
    }

    /**
     * Applies a Service's current ready pods. It reads the watcher's store when it applies, under the
     * function's lock, never an event's payload: whatever order events are handled in, the last
     * refresh applies the latest state.
     */
    private List<String> refresh(String service) {
        var pods = functions.get(service);
        var current = watcher;
        if (pods == null || current == null) return List.of();
        synchronized (pods) {
            if (functions.get(service) != pods) return List.of();   // removed meanwhile
            List<String> backends = current.readyBackends(service);
            int perPod = perPodConcurrency(pods.spec);
            // getReplicaStatus reads the count without this lock: lower it before the pool drops a
            // pod and raise it only after the pool has one, so it never counts an unreachable pod.
            pods.backends = Math.min(pods.backends, backends.size());
            pods.pool.updateBackends(backends);
            // In long, as the local provider does (#314): two pods at 2^30 each wrapped negative (#301).
            int global = Math.clamp((long) backends.size() * perPod, 1, Integer.MAX_VALUE);
            pods.pool.updateLimits(global, perPod, timeout(pods.spec));
            pods.backends = backends.size();
            return backends;
        }
    }

    private static int perPodConcurrency(FunctionSpec spec) {
        return spec.concurrency() == null ? DEFAULT_CONCURRENCY : Math.max(1, spec.concurrency());
    }

    private static Duration timeout(FunctionSpec spec) {
        return Duration.ofMillis(spec.timeoutMs() == null ? DEFAULT_TIMEOUT_MS : spec.timeoutMs());
    }
}
