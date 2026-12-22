<div align="center">

# NanoFaaS

**A minimal, modular Function-as-a-Service control plane.**

[![CI](https://github.com/Nanofaas/nanofaas-control-plane-java/actions/workflows/gitops.yml/badge.svg)](https://github.com/Nanofaas/nanofaas-control-plane-java/actions/workflows/gitops.yml)
[![CodeQL](https://github.com/Nanofaas/nanofaas-control-plane-java/actions/workflows/codeql.yml/badge.svg)](https://github.com/Nanofaas/nanofaas-control-plane-java/actions/workflows/codeql.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
![Java 25](https://img.shields.io/badge/Java-25-orange)

[Project website](https://nanofaas.github.io/) · [Quick start](#quick-start) · [Architecture](#architecture) · [Documentation](docs/README.md) · [Write a function](docs/tutorial-function.md)

</div>

NanoFaaS registers, deploys and invokes containerized functions on Kubernetes or
on a single host. The control plane is one reactive Java service. Everything
beyond invocation (queueing, autoscaling, concurrency control, hot
reconfiguration, offloading, and each deployment backend) is a module you choose
at build time. A build contains only the modules it needs.

Build composition is provided by the standalone
[NanoFaaS Gradle plugin](https://github.com/Nanofaas/nanofaas-gradle-plugin).

### Build the Java host

With Git and JDK 25, run `./gradlew :control-plane:bootJar :nanofaas-cli:installDist`.
The first online run checks out the public [SDK catalog](https://github.com/Nanofaas/nanofaas-sdks)
under `$GRADLE_USER_HOME/nanofaas/protocol/<commit>/sdk` (default home
`~/.gradle`). Gradle checks the version and commit in `gradle.properties`
and requires a clean checkout before loading it. For offline builds, prefetch
the SDK and Gradle dependencies with the same command online first. To supply an
existing checkout, pass both `-PnanofaasProtocolSdkDir=/path/to/sdk` and
`-PnanofaasProtocolSdkRevision=<full-commit-sha>`. A mismatch stops the build.
Each pin uses its own directory. Existing project-local clones are left untouched.

This build owns the Java server and CLI and defaults to the Java role.
Use the [functions catalog](https://github.com/Nanofaas/nanofaas-functions) for functions and warm-echo,
the [SDK catalog](https://github.com/Nanofaas/nanofaas-sdks) for SDKs and the watchdog, and the
[platform](https://github.com/Nanofaas/nanofaas) for mixed v3 distributions.

See [plugin versions and local development](docs/gradle-plugin.md).

### Cross-repository checks and deployments

The [platform](https://github.com/Nanofaas/nanofaas/tree/main)
runs the dispatcher contract, the shared invocation classpath check and the
Kubernetes adapter rule test against its pinned Java and SDK revisions.
Follow the platform README to run `scripts/run_dispatcher.py` from that
checkout. Its Gradle init script adds `:dispatcher-contract` to the Java
build for that run and supplies the chart to the provider test.

For new deployments use the platform's
[Helm chart](https://github.com/Nanofaas/nanofaas/tree/main/deploy/helm/nanofaas)
or [Compose stack](https://github.com/Nanofaas/nanofaas/tree/main/deploy/compose).
Compose expects an assembled image. To use local Java sources, set
`NANOFAAS_PLATFORM_ROOT` to the platform checkout and run from this repository.

```bash
docker build -f platform/control-plane/app/Dockerfile.from-source \
  --build-arg NANOFAAS_CONTROL_PLANE_MODULES=container-deployment-provider \
  -t nanofaas/java:local .
NANOFAAS_CONTROL_PLANE_IMAGE=nanofaas/java:local docker compose \
  -f "$NANOFAAS_PLATFORM_ROOT/deploy/compose/compose.yaml" up -d
```

The raw Kubernetes manifests remain under `deploy/k8s`.

## Highlights

- **Build-time modularity.** Optional modules with declared defaults,
  requirements and conflicts, validated before a single task runs.
- **One API, three execution modes.** Managed deployments, passthrough to
  external endpoints, and in-process execution share the same invocation
  endpoints.
- **Interchangeable backends.** Kubernetes, a local Docker-compatible runtime,
  or rootless containerd.
- **Concurrency control with SLOs.** Per-function limits that are static,
  adapt to latency, or share a platform-wide budget with weighted max-min
  fairness.
- **Native builds.** The control plane, CLI and Java example functions compile
  to GraalVM native executables; services ship on Distroless images.
- **Any language.** Functions are HTTP services behind a small contract. There
  are SDKs for Java, Python, Go, JavaScript and Rust, and examples in each of
  them plus Bash.
- **Reproducible distributions.** One versioned YAML recipe builds a control
  plane and its functions, images included.

> [!NOTE]
> NanoFaaS is a research platform that favours latency and simplicity over
> availability. It runs as a single control-plane pod, keeps executions and
> queues in memory (the function catalog is persisted to a file), and has no
> authentication.

## Quick start

Run one EXTERNAL function on loopback with Git, a JDK 25 and a POSIX shell.
Reserve ports 8080, 8081 (management) and 9090. No cluster, Docker daemon or registry is needed.
In an empty directory, clone the two repositories and build the core, CLI
and example. The first build downloads dependencies.

```bash
git clone https://github.com/Nanofaas/nanofaas-control-plane-java.git
git clone --recurse-submodules https://github.com/Nanofaas/nanofaas-functions.git
cd nanofaas-control-plane-java
./gradlew :control-plane:bootJar :nanofaas-cli:installDist -PcontrolPlaneModules=none
(cd ../nanofaas-functions/functions/word-stats/java && ./gradlew bootJar)
```

Open three terminals in `nanofaas-control-plane-java`. In the first, start
the server. In the second, start the example. Wait for both to finish startup.

```bash
java -jar platform/control-plane/app/build/libs/app.jar --server.address=127.0.0.1 --management.server.address=127.0.0.1
```

```bash
java -jar ../nanofaas-functions/functions/word-stats/java/build/libs/word-stats.jar --server.address=127.0.0.1 --server.port=9090
```

In the third terminal, use the CLI from this build. Use a fresh server with
an empty catalog so that applying the example cannot replace an existing function.

```bash
cli=clients/cli/build/install/nanofaas-cli/bin/nanofaas-cli
api=http://127.0.0.1:8080
"$cli" --endpoint "$api" fn list
```

If the list is empty, register and invoke the function.

```bash
demo=$(mktemp -d)
cat > "$demo/word-stats.yaml" <<'EOF'
name: word-stats
image: nanofaas/java-word-stats
executionMode: EXTERNAL
endpointUrl: http://127.0.0.1:9090/invoke
EOF
"$cli" --endpoint "$api" fn apply -f "$demo/word-stats.yaml"
"$cli" --endpoint "$api" invoke word-stats -d '{"text": "to be or not to be", "topN": 2}'
```

Expect `status` to be `success`, with `wordCount` 6 and `uniqueWords` 4 in
`output`. The execution ID varies. A refused connection on 8080 means the
server is unavailable. For upstream errors check the function on 9090.
If Gradle cannot find the SDK, run `git -C ../nanofaas-functions submodule update --init --recursive`.

Clean up in the same terminal, then stop both Java processes with Ctrl+C.

```bash
"$cli" --endpoint "$api" fn delete word-stats
"$cli" --endpoint "$api" fn list
rm "$demo/word-stats.yaml"
rmdir "$demo"
```

The catalog should be empty again. This core build omits queues and managed
providers. See [compatibility and API reference](docs/compatibility.md),
[deployment](docs/quickstart.md) or [write a function](docs/tutorial-function.md).

## Architecture

```mermaid
flowchart LR
    client(["Client · SDK · CLI"])

    subgraph cp["Control plane"]
        direction TB
        core["<b>Core</b><br/>registry · invocation<br/>dispatch · execution store"]
        mods["<b>Optional modules</b><br/>queues · autoscaler<br/>concurrency control<br/>runtime config · offload"]
        prov["<b>Deployment provider</b><br/>k8s · container-local<br/>containerd"]
        mods --- core --- prov
    end

    client -- "HTTP :8080" --> core
    prov --> managed["Managed<br/>instances"]
    core --> external["External<br/>endpoint"]
```

A synchronous call (`POST /v1/functions/{name}:invoke`) is validated,
rate-limited and checked for idempotency, then recorded in the execution store.
It goes through `sync-queue` if that module is present, otherwise through
`async-queue`, otherwise straight to the function. Asynchronous calls
(`:enqueue`) require `async-queue`; without it the API answers
`501 Not Implemented`. Metrics and health are served on port 8081.

| Execution mode | Behaviour |
|---|---|
| `DEPLOYMENT` | The control plane owns the function's instances through a deployment backend. |
| `EXTERNAL` | The function runs elsewhere; invocations are forwarded to its `endpointUrl`. |

### Modules

| Module | Purpose | Default |
|---|---|:---:|
| `async-queue` | Per-function queues and scheduler for asynchronous calls | ✓ |
| `sync-queue` | Admission control and backpressure for synchronous calls | ✓ |
| `autoscaler` | Replica scaling driven by workload metrics | ✓ |
| `concurrency-control` | Per-function concurrency governor; requires `forecasting` | ✓ |
| `runtime-config` | Hot reconfiguration through an admin API | ✓ |
| `offload` | Transparent proxying of synchronous calls to a remote NanoFaaS | ✓ |
| `build-metadata` | Build diagnostics endpoint | ✓ |
| `k8s-deployment-provider` | Kubernetes backend | ✓ |
| `container-deployment-provider` | Docker-compatible local backend | |
| `containerd-deployment-provider` | Rootless containerd backend | |
| `forecasting` | Per-function arrival-rate forecasts (EWMA or an uploaded trace) and the shared Holt update | ✓ |
| `forecasting-wasm` | WebAssembly algorithms for the forecasting module | |
| `p2p-discovery` | Peer discovery, latency measurement and messaging between nodes | |

Select a set with `-PcontrolPlaneModules=<list|all|none>`; the three providers
are mutually exclusive. See [control-plane modules](docs/control-plane.md#control-plane-modules).

## Building

The [module composition workflow](.github/workflows/selected-java-modules.yml)
uses the [verifier's cases](scripts/verify-java-selection.py). A PR confined to
known modules runs their sparse compositions plus the direct selection check
with all sources installed. Changes limited to [maintained guides and their checker](scripts/check_guides.py)
run guide validation and the CI gates without Gradle, including when fenced
commands change. Edits to examples outside that list, shared build changes,
module descriptors, manual builds, release tags and unavailable Git history
still require the full matrix. A verified merge can reuse PR results.
Preview committed changes with `PR_BASE=$(git merge-base origin/main HEAD) python3 scripts/ci_matrix.py`.

The composition workflow prepares one Gradle dependency cache before the matrix.
On a cache miss the preparation job resolves external JVM artifacts for the full
module set. Each verifier restores that exact key and runs Gradle with
`--offline`, including the negative checks. If a new build configuration
needs an additional artifact, update [the preparation script](gradle/ci-dependencies.gradle).
The main release and native workflows manage their own dependencies.

On Linux AMD64, the Java suite, JVM one-shot cluster and static analysis run
in parallel for runtime changes. The release gate requires each selected job.
Native compilation and native cluster tests run on version tags and manual
runs of the nanoFaaS CI workflow. Use a manual run before merging native changes. The cluster job publishes its own
JUnit results and diagnostics even on failure.

<details>
<summary><strong>Full build and tests</strong></summary>

<br>

The full build includes the rootless containerd provider. Its libraries resolve
from Maven Central without credentials:

```bash
./gradlew build
```

For reproducible builds from the recorded source revisions, the same guide
documents the local Maven bootstrap and `-PcontainerdMavenLocal=true` override.

Docker-backed tests need a Docker-compatible runtime. End-to-end scenarios on
containers and Kubernetes run from [NanoLab](https://github.com/miciav/nanolab);
see the [testing guide](docs/testing.md) and the [E2E tutorial](docs/e2e-tutorial.md).

Before pushing, check unused private code and public reachability candidates:

```bash
./gradlew deadCode deadCodePublic -PcontrolPlaneModules=all -PdeadCodeStrict=true --continue
```

PMD findings fail this command; the public-code report remains advisory. See the
[testing guide](docs/testing.md#unused-java-code-before-pushing) for reports and framework keep rules.

</details>

<details>
<summary><strong>Selecting modules</strong></summary>

<br>

```bash
./gradlew :control-plane:bootJar -PcontrolPlaneModules=none
./gradlew :control-plane:bootJar -PcontrolPlaneModules=async-queue,autoscaler
./gradlew :control-plane:bootJar -PcontrolPlaneModules=all
```

Each module declares its ID, defaults, requirements and conflicts in the
`module.properties` at its root, usually `platform/modules/<id>/`; the three
deployment backends live under `platform/modules/deployment-provider/`. An
invalid selection fails before any task runs.

</details>

<details>
<summary><strong>Native executables and images</strong></summary>

<br>

With GraalVM Native Image available:

```bash
./gradlew :nanofaas-cli:nativeCompile          # standalone CLI
scripts/native-build.sh                        # Java control plane and CLI, smoke-tested
scripts/native-java-image.sh control-plane     # native Distroless image
```

JVM images use each module's Dockerfile on Distroless Java 25.

</details>

<details>
<summary><strong>Distribution recipes</strong></summary>

<br>

```bash
./gradlew validateRecipe -Precipe=recipes/cli-offload.yaml
./gradlew assembleRecipe -Precipe=recipes/cli-offload.yaml
```

A recipe fixes the control-plane modules and configuration, the JVM or native
build mode and the optional CLI. See
[distribution recipes](docs/recipes.md).

</details>

## Repository layout

| Path | Contents |
|---|---|
| `platform/` | Shared contracts, control plane and modules |
| `clients/cli/` | `nanofaas` command-line client |
| `recipes/` | Distribution recipes |
| `docs/` | Guides, architecture notes and reference |
| `monograph/` | Monograph on the design and its evaluation (Italian) |

Provisioning and end-to-end orchestration live in the companion
[NanoLab](https://github.com/miciav/nanolab) repository.

## Documentation

| | |
|---|---|
| [Quickstart](docs/quickstart.md) | Local builds, the CLI, and provisioning a Kubernetes VM |
| [Writing a function](docs/tutorial-function.md) | Scaffold, handler, tests, deployment and invocation |
| [Function lifecycle](docs/function-lifecycle.md) | Minimal HTTP function, three backend paths, invocation and catalog restart checks |
| [Function images and registries](docs/image-registries.md) | Registry setup and pull diagnostics for Docker, k3s and standalone containerd |
| [CLI guide](docs/nanofaas-cli.md) | Commands, payloads and `deploy` |
| [Control plane](docs/control-plane.md) | Modules, retries, admission, persistence |
| [Observability](docs/observability.md) | Metrics, health, logging and tracing |
| [Release performance](docs/performance/history.md) | Per-release load-test results |
| [All documentation](docs/README.md) | The complete index |

## License

Released under the [MIT License](LICENSE).

## Kubernetes function isolation

The Kubernetes provider requests the runtime default seccomp profile for
both image validation pods and managed function pods. Test workloads that
need unusual system calls before upgrading. Existing pods keep their
settings until replaced.

Set `NANOFAAS_K8S_APPARMOR=true` on the control plane to also request
the runtime default AppArmor profile. Leave it unset for mixed clusters.
Use Kubernetes 1.31 or newer with AppArmor enabled on every eligible Linux
node before opting in. An explicit profile can prevent pod admission on
unsupported nodes. Verify the pod's `spec.securityContext` after rollout.
These settings do not isolate tenants or change standalone runtimes.
See the [Kubernetes security context guide](https://kubernetes.io/docs/tasks/configure-pod-container/security-context/).
