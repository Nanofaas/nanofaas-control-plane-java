# NanoFaaS documentation

Start at the [project site](https://nanofaas.github.io/) or choose a task.

- **Function developers** can follow the [first invocation](../README.md#quick-start) and
  [write a function](tutorial-function.md). The [SDK repository](https://github.com/Nanofaas/nanofaas-sdks)
  owns the runtime contract and generator. The [function catalog](https://github.com/Nanofaas/nanofaas-functions)
  owns runnable examples including warm-echo.
- **Operators** can check [execution modes and persistence](control-plane.md),
  [metrics](observability.md) and [upgrade and rollback](operations/upgrade.md).
  Use the [platform BOM](https://github.com/Nanofaas/nanofaas/blob/main/bom.yaml)
  for tested component combinations.
- **Contributors** can follow [module boundaries](architecture/module-boundaries-and-layout.md),
  [verification](architecture/control-plane-verification.md) and
  [engine ownership](architecture/adr-238-engine-boundaries.md). The
  [plugin](https://github.com/Nanofaas/nanofaas-gradle-plugin) owns recipe composition.

## Get started

See [compatibility and the generated API reference](compatibility.md) before choosing a build.

| Doc | What it covers |
| --- | --- |
| [Quickstart](quickstart.md) | Build the platform and CLI, provision and validate a platform |
| [Function lifecycle](function-lifecycle.md) | Write a minimal HTTP function, build, register, invoke and verify restart recovery on Kubernetes, Docker or containerd |
| [Tutorial: writing a function](tutorial-function.md) | End-to-end walkthrough: scaffold, handler, tests, deploy, invoke, contract tests (Java / Python / JavaScript / Go / Rust) |
| [Local development](local.md) | How to run and develop the control plane, nanofaas-cli, and functions locally |

## Guides

| Doc | What it covers |
| --- | --- |
| [CLI guide](nanofaas-cli.md) | `nanofaas` commands, payloads, and `deploy` behavior |
| [Function definition](function-definition.md) | `function.yaml` manifest reference |
| [Example functions](example-function.md) | Worked examples for every execution mode + examples in the function catalog |
| [Container-only validation](no-k8s-profile.md) | Run the platform without Kubernetes (`container-local` backend) |
| [Gradle build plugin](gradle-plugin.md) | Plugin ownership, pinned versions, local development and first-release bootstrap |
| [Distribution recipes](recipes.md) | Build a control plane and selected functions, their images and a push report from one YAML recipe |
| [Function images and registries](image-registries.md) | Docker, k3s and containerd registry setup, private pulls, imported images and pull diagnostics |
| [Rootless containerd deployment](deployment-containerd.md) | Prepare pinned Java dependencies, build the provider, and configure its rootless runtime |
| [E2E tutorial](e2e-tutorial.md) | Validation environments and scenarios (container, Multipass, SSH, load test) |

## Architecture

| Doc | What it covers |
| --- | --- |
| [Control-plane](control-plane.md) | Control-plane overview |
| [Function pod architecture](function-pod-architecture.md) | Watchdog, runtimes, and managed deployment model |
| [Kubernetes deployment](k8s.md) | k8s backend: resources, HPA, labels, credential limitations |
| [Observability](observability.md) | Metrics, PromQL queries, health, logging, tracing |

## Operations

| Doc | What it covers |
| --- | --- |
| [Testing](testing.md) | Test layers and commands |
| [Generated evidence](generated-artifacts.md) | What belongs in Git, artifact retention and recovery of historical logs/dumps |
| [SonarQube analysis](sonarqube.md) | On-demand local analysis via `scripts/sonar.sh` |
| [Image qualification](https://github.com/Nanofaas/nanofaas#readme) | Supported recipes, architectures and release evidence |
| [Release performance](performance/history.md) | Per-release benchmark records (also under `performance/releases/`) |
| [Control-plane outcome 2026-09](control-plane-outcome-2026-09.md) | What the v0.21.0 correctness+performance campaign produced: defects closed, tuning rejected with the measurement that rejected it, and open questions |

## Reference

| Doc | What it covers |
| --- | --- |
| [SLO and performance targets](slo.md) | Observed targets and how to measure them |
| [Load-test payload profiles](loadtest-payload-profile.md) | Corpus layout, generation, and the k6 matrix |

## Historical

[Experiments](experiments/), [plans](plans/) and [working notes](superpowers/)
retain their original paths so commit references, scripts and checksums remain
traceable. Use the revision recorded with a measurement to reproduce it.
Current operational guidance and decisions are indexed above.


`plans/` and `superpowers/plans/` hold dated design and implementation plans.
They are the design record of past work — do not edit them for freshness; if a
plan contradicts this documentation, this documentation wins.

- [Module boundaries and repository layout](architecture/module-boundaries-and-layout.md) — module roles, naming and intentional dependency boundaries.
