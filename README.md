# NanoFaaS · Java control plane

[![CI](https://github.com/Nanofaas/nanofaas-control-plane-java/actions/workflows/gitops.yml/badge.svg)](https://github.com/Nanofaas/nanofaas-control-plane-java/actions/workflows/gitops.yml)
[![CodeQL](https://github.com/Nanofaas/nanofaas-control-plane-java/actions/workflows/codeql.yml/badge.svg)](https://github.com/Nanofaas/nanofaas-control-plane-java/actions/workflows/codeql.yml)
[![JDK 25](https://img.shields.io/badge/JDK-25-276749)](gradle.properties)
[![MIT license](https://img.shields.io/badge/license-MIT-2563eb)](LICENSE)

NanoFaaS is a modular **Function-as-a-Service (FaaS)** platform. Register an
HTTP service you already run or deploy a container image on Kubernetes, Docker
or rootless containerd. Invoke either through the same API.

This repository contains the **Java control plane and CLI**. The server runs as
one Spring Boot process. At build time, choose which modules to include in the
JAR or GraalVM native executable, from queueing and autoscaling to peer discovery.

[Quick start](#quick-start) · [Architecture](#architecture) · [Modules](#modules) · [Deployment](#deployment) · [Documentation](docs/README.md) · [Project site](https://nanofaas.github.io/)

> [!IMPORTANT]
> Run a single control plane on a trusted network. NanoFaaS has no built-in
> authentication. The function catalog persists to disk, but queued requests
> and execution records are lost on restart.

## Quick start

Run the `word-stats` function on your machine and invoke it through NanoFaaS.
You need **Git, JDK 25 and a POSIX shell**. Keep ports `8080` (API), `8081`
(management) and `9090` (function) free. This example uses loopback only
and requires no container runtime.

### 1. Build the server, CLI and example

Start in an empty directory. The first build downloads Gradle dependencies
and the [pinned SDK](docs/gradle-plugin.md).

```bash
git clone https://github.com/Nanofaas/nanofaas-control-plane-java.git
git clone --recurse-submodules https://github.com/Nanofaas/nanofaas-functions.git
cd nanofaas-control-plane-java
./gradlew -PnanofaasRole=java -Precipe=recipes/cli-core.yaml :control-plane:bootJar :nanofaas-cli:installDist
(cd ../nanofaas-functions/functions/word-stats/java && ./gradlew bootJar)
```

### 2. Start both processes

Run each block in a separate terminal from `nanofaas-control-plane-java/`.

**Terminal 1 · Control plane** — use a temporary catalog to keep the demo
separate from any existing registrations.

```bash
demo=$(mktemp -d)
java -jar platform/control-plane/app/build/libs/app.jar \
  --server.address=127.0.0.1 --management.server.address=127.0.0.1 \
  --nanofaas.registry.path="$demo/functions.json"
```

**Terminal 2 · Function** — the example serves requests at `/invoke`.

```bash
java -jar ../nanofaas-functions/functions/word-stats/java/build/libs/word-stats.jar \
  --server.address=127.0.0.1 --server.port=9090
```

### 3. Register and invoke

Wait for `http://127.0.0.1:8081/actuator/health` to report `UP` and
`http://127.0.0.1:9090/health` to report `ok`.

In a **third terminal**, run the following from `nanofaas-control-plane-java/`.
In `EXTERNAL` mode NanoFaaS sends requests to `endpointUrl`. It never pulls
the image named in the manifest.

```bash
cli=clients/cli/build/install/nanofaas-cli/bin/nanofaas-cli
api=http://127.0.0.1:8080
manifest=$(mktemp)
cat > "$manifest" <<'YAML'
name: word-stats
image: nanofaas/java-word-stats
executionMode: EXTERNAL
endpointUrl: http://127.0.0.1:9090/invoke
YAML

"$cli" --endpoint "$api" fn apply -f "$manifest"
"$cli" --endpoint "$api" invoke word-stats -d '{"text":"to be or not to be","topN":2}'
```

The CLI returns an `executionId`, a `status` of `success` and the following
`output` object. Both “be” and “to” occur twice.

```json
{
  "uniqueWords": 4,
  "averageWordLength": 2.17,
  "wordCount": 6,
  "topWords": [
    { "count": 2, "word": "be" },
    { "count": 2, "word": "to" }
  ]
}
```

Remove the registration and temporary manifest, then stop both Java processes
with **Ctrl+C**.

```bash
"$cli" --endpoint "$api" fn delete word-stats
rm "$manifest"
```

Next, [write your own function](docs/tutorial-function.md) or
[deploy a container and verify recovery after a restart](docs/function-lifecycle.md).

## Architecture

For a synchronous call, clients send `POST /v1/functions/{name}:invoke`.
The same API reaches an existing HTTP service (`EXTERNAL`) or replicas
that a deployment provider creates from an image (`DEPLOYMENT`).

```mermaid
flowchart LR
    client["CLI or HTTP client"] --> api["Invocation API"]
    subgraph server["Java control plane"]
        api --> dispatch["Dispatch"]
        api --> queue["Optional scheduler"]
        queue --> dispatch
        catalog["Function catalog"] --> dispatch
    end
    dispatch -->|EXTERNAL| endpoint["Your HTTP endpoint"]
    dispatch -->|DEPLOYMENT| replicas["Managed replicas"]
```

The CLI wraps raw input in the HTTP request's `input` field. The control plane
resolves the function, applies admission limits and dispatches the request.
With `async-queue`, clients can also use `:enqueue` and retrieve the result
by execution ID. A core-only build returns HTTP 501 for `:enqueue`.

See the [HTTP contract](docs/function-lifecycle.md#runtime-and-gateway-contracts),
[timeouts and retries](docs/control-plane.md) and [CLI reference](docs/nanofaas-cli.md).

## Building

Omit `-PcontrolPlaneModules` for the default Kubernetes build. Use `none` for
direct calls to external endpoints, or pass a comma-separated list to select
exactly the modules you need.

```bash
# Server and CLI from the same Kubernetes recipe
./gradlew :control-plane:bootJar -PnanofaasRole=java -Precipe=recipes/cli-k8s.yaml :nanofaas-cli:installDist

# Docker with asynchronous scheduling and replica scaling
./gradlew :control-plane:bootJar \
  -PcontrolPlaneModules=container-deployment-provider,async-queue,autoscaler
```

The [Gradle plugin](https://github.com/Nanofaas/nanofaas-gradle-plugin) checks
dependencies and conflicts before running any tasks. It combines the
[core API](platform/control-plane/core/http/api/openapi/core.yaml) with the selected modules' routes. Read
`/openapi.yaml` on the running server for the contract of that build.

### Modules

| Module | What it adds | Default |
| --- | --- | :---: |
| `k8s-deployment-provider` | Kubernetes deployments and services | Yes |
| `container-deployment-provider` | Managed containers on a Docker-compatible host | No |
| `containerd-deployment-provider` | Rootless containerd on Linux | No |
| `async-queue` | Per-function queues and asynchronous invocation | Yes |
| `sync-queue` | Shared scheduling and backpressure for synchronous calls | Yes |
| `autoscaler` | Replica scaling based on workload metrics | Yes |
| `concurrency-control` | Fixed, adaptive or budgeted concurrency limits | Yes |
| `forecasting` | Per-function arrival rate forecasts | Yes |
| `forecasting-wasm` | Experimental WebAssembly forecasting algorithms | No |
| `offload` | Forwarding synchronous requests to a remote NanoFaaS instance | Yes |
| `p2p-discovery` | Peer discovery and exchange of workload information | No |
| `runtime-config` | An opt-in API for changing settings at runtime | Yes |
| `build-metadata` | An endpoint for inspecting build details | Yes |

Select at most one deployment provider. `all` chooses Kubernetes and skips the
two conflicting providers. Both `autoscaler` and `concurrency-control` need a
queue module. The concurrency controller also needs `forecasting`.
See [module selection rules](docs/control-plane.md#control-plane-modules).

## Deployment

| Goal | Start here |
| --- | --- |
| Connect an existing HTTP service | [Function manifest](docs/function-definition.md) and [SDKs](https://github.com/Nanofaas/nanofaas-sdks) |
| Run a local stack with Prometheus | [Docker Compose](https://github.com/Nanofaas/nanofaas/tree/main/deploy/compose) |
| Deploy on Kubernetes | [Helm chart](https://github.com/Nanofaas/nanofaas/tree/main/deploy/helm/nanofaas) and [provider guide](docs/k8s.md) |
| Run without a privileged container daemon | [Rootless containerd setup](docs/deployment-containerd.md) |
| Package a repeatable JVM or native build | [Java recipes](docs/recipes.md) and [platform distributions](https://github.com/Nanofaas/nanofaas) |

### Kubernetes function isolation

The provider requests the `RuntimeDefault` seccomp profile for image validation
and function pods. Test workloads that need unusual system
calls before replacing pods. Set `NANOFAAS_K8S_APPARMOR=true` only with
Kubernetes 1.31+ and AppArmor enabled on every eligible Linux node. Unsupported
nodes can reject pods. Verify `spec.securityContext` after rollout. These
profiles do not provide tenant isolation.

## Development

Run `./gradlew test` with a Docker-compatible runtime for integration tests.
Use `python3 scripts/check_guides.py` to check documentation links, shell
syntax and the module inventory. With SDKMAN! installed, run
[`scripts/native-build.sh`](scripts/native-build.sh) to build and smoke-test
the native server and CLI with GraalVM.

- [Source layout and module boundaries](docs/architecture/module-boundaries-and-layout.md)
- [Build plugin and offline SDK setup](docs/gradle-plugin.md)
- [Test suites](docs/testing.md) and [NanoLab end-to-end scenarios](https://github.com/Nanofaas/nanolab)
- [Metrics and tracing](docs/observability.md) and [release benchmarks](docs/performance/history.md)

## License

[MIT](LICENSE) © Michele Ciavotta
