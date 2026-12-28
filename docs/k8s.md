# Kubernetes deployment

The `k8s` deployment backend (`platform/modules/deployment-provider/k8s`)
implements the managed `DEPLOYMENT` execution mode on Kubernetes. Registering
a function in `DEPLOYMENT` mode provisions a Deployment + Service in the
cluster; invocations are dispatched to the warm pods. Functions registered in
`EXTERNAL` mode are never touched by this backend.

Backend selection: set `nanofaas.deployment.default-backend=k8s` (or build the
control plane with only this provider on the classpath).

## Control plane

- Deployment: 1 replica, ports 8080 (HTTP) and 8081 (actuator/metrics).
- Service: ClusterIP for internal access.
- ServiceAccount + RBAC: create/list/watch Deployments, Services, HPAs, Pods;
  get/list/watch EndpointSlices; patch `pods/resize` to
  [change the CPU and memory of a running function](#changing-the-cpu-and-memory-of-a-running-function).

## Function execution (DEPLOYMENT)

For each DEPLOYMENT function the provider provisions:

- **Deployment** with the function image, command and env from the
  `FunctionSpec`, `restartPolicy: Always`, and a Service pointing at it.
- **Service** (headless, `clusterIP: None`) on port 8080, selected by the
  `function=<name>` label. The control plane picks the pod of every invocation
  itself: it follows the Service's EndpointSlices, keeps the ready pods that are
  not terminating, and sends each invocation to the next pod in turn through the
  same replica pool the local container providers use. kube-proxy is not in the
  path, so pods added by a scale-up receive traffic as soon as they are ready,
  instead of waiting for connections to the old ones to close. A Service that is
  not headless (created by an earlier version) is deleted and recreated, since
  `clusterIP` cannot be changed. Because invocations go to pod addresses, the
  HTTP client's `nanofaas.http-client.max-connections` applies to each pod, not
  to the function as a whole.

Deployments and Services are **reconciled in place** during provisioning
updates instead of being deleted and recreated. HPA objects are reconciled
only when the function scaling strategy is `HPA`; stale HPAs are deleted when
a function is updated to another strategy. The `autoscaler` module's
`INTERNAL` strategy drives replica changes through the same provider.

### Per-function resources

Requests and limits use a backend-neutral contract:

```yaml
resources:
  requests:
    cpu: 0.25
    memoryMiB: 256
  limits:
    cpu: 1
    memoryMiB: 512
```

Kubernetes renders these as `250m`/`256Mi` requests and `1`/`512Mi` limits.
The `container-local` backend uses CPU shares/memory reservation for requests
and CPU quota/memory limit for limits. See [Function definition](function-definition.md)
for the resource contract and [catalog recovery](control-plane.md#persistent-function-catalog).

### Changing the CPU and memory of a running function

`PUT /v1/functions/{name}/resources`
([semantics](function-lifecycle.md#change-the-cpu-and-memory-of-a-running-function))
resizes the function's pods in place through the pod `resize` subresource. No pod
is restarted or replaced. It needs:

- **Kubernetes 1.33 or newer**, where in-place resize is enabled by default.
  **Lowering the memory needs 1.34**: an older API server refuses it on a running pod,
  so the request answers 400 and saves nothing.
- **`patch` on `pods/resize`** in the control plane's Role:

  ```yaml
  - apiGroups: [""]
    resources: ["pods/resize"]
    verbs: ["patch"]
  ```

Without resize support or the permission, the request answers 503 and says which one
is missing. The limits stay saved, so repeat the request once the cluster is fixed.

The Deployment's pod template keeps the declared limits, because changing it would
roll out every pod. A pod created later, by a scale-up or a rollout, is therefore
born with the declared limits and resized as soon as its endpoint appears; it can
serve briefly before that. The control plane retries a failed resize every 30
seconds. For the memory this means that:

- the function must be able to start with the memory it declares;
- a JVM always sizes its heap on the declared memory. To change the heap, delete the
  function and register it with other declared limits.

The kubelet can take a resize later. It defers one that raises a request the node has no
room for, and one that lowers the memory below what the container holds, CPU included.
`GET /v1/functions/{name}/resources` reads the pods' status, so `appliedReplicas` counts
only the pods that really run with all the limits.

**With an HPA on CPU or memory**, a declared request equal to the limit moves with it,
and the HPA measures utilization against that request: the same load then reads as
a different percentage and changes the replica count. Declare a request lower than
the limit, or do not combine the two.

### Reading the CPU and memory of functions

To report [what functions use](observability.md), the control plane asks the kubelet of
every node that runs one, at `https://<node>:10250/metrics/resource`. It needs:

- `get` on `nodes/metrics`, given with a ClusterRole. The platform chart creates it with
  `rbac.nodeMetrics=true`, which is off by default: the permission shows the usage of
  every pod of the cluster, not only of functions. It gives nothing else.
- Kubelets whose certificate is signed by the authority of the cluster, as in k3s. With
  kubeadm set `serverTLSBootstrap: true` in the kubelet configuration and approve the
  requests. The control plane never sends its token to a kubelet it cannot verify, unless its
  client was told to trust any certificate.
- Port 10250 of the nodes reachable from the pod of the control plane.

When one of these is missing the function works as before, its CPU and memory are
unknown, and the log says which node refused and why. Nothing is asked while no metric
of this kind is shown or kept.

### Image pull policy

Configurable through `nanofaas.k8s.image-pull-policy` (default `Always`, to
preserve mutable-tag behavior). Use `IfNotPresent` with immutable image
references to reduce registry pulls.

See [Function images and registries](image-registries.md#k3s-with-a-reachable-development-registry)
for a k3s registry, CA trust, private pull Secrets, node-level diagnostics and
pre-imported images. The function pull policy also applies to validation pods;
it is separate from the chart's `controlPlane.image.pullPolicy`.

## Labels & annotations

- Labels: `app=nanofaas`, `function=<name>`, `executionId=<id>`.
- Annotations: `traceId`, `idempotencyKey`.

## Network

- The control plane calls the Kubernetes API in-cluster and dispatches
  invocations over HTTP to the function Service.
- Function pods never call the control plane back in DEPLOYMENT mode (warm
  HTTP responses are returned directly); the watchdog is used for
  STDIO/FILE-mode runtimes that wrap non-HTTP processes.

## Secrets

- `FunctionSpec.env` accepts literal strings, which are persisted in the catalog.
  Application `secretKeyRef` and `envFrom` references are not supported. Reading
  a Secret during registration and passing its value as env creates a plaintext
  copy in that catalog. Portable bindings for Kubernetes, Docker and containerd
  are requested in [#248](https://github.com/Nanofaas/nanofaas-control-plane-java/issues/248).
- `imagePullSecrets` names existing Secrets for private image pulls; it does not
  inject application credentials.
- The control plane itself has no authentication (project constraint) — do
  not expose its API outside the cluster unless trusted.

## Setup and validation

For a source-built control plane on an existing cluster and a function you can
write, build, register, invoke and check after restart, follow
[Function lifecycle](function-lifecycle.md). The workflow below validates
infrastructure through NanoLab rather than developing an application.

Deploy the control plane with the [platform Helm chart](https://github.com/Nanofaas/nanofaas/tree/main/deploy/helm/nanofaas).
To render the six standalone Kubernetes resources, follow the
[platform instructions](https://github.com/Nanofaas/nanofaas#readme) with
[`values-raw.yaml`](https://github.com/Nanofaas/nanofaas/blob/main/deploy/helm/values-raw.yaml)
and the values generated from your distribution. Review resource ownership and
storage before replacing an existing deployment. This profile uses `emptyDir`.

Run the `deployment-lifecycle-k8s` scenario for end-to-end validation:

```bash
export NANOFAAS_FUNCTIONS_ROOT="$(cd ../nanofaas-functions && pwd)"
export NANOFAAS_ROOT="$(cd ../nanofaas && pwd)"
(cd ../nanolab && ./nanolab.sh run deployment-lifecycle-k8s.yaml \
  --environment multipass.yaml --provision)
```

See `docs/e2e-tutorial.md` for the Multipass and external-SSH variants.
