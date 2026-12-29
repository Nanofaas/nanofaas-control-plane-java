# Module boundaries and repository layout

See the [migration and verification record](control-plane-verification.md) for package changes, commands and test results.

The platform separates host contracts, optional capabilities and shared implementation libraries. Selectable module IDs stay stable across source directory changes.

## Roles and names

| Location/name | Role and semantics |
| --- | --- |
| `platform/control-plane/app` | Process startup, dependency injection and lifecycle. |
| `platform/control-plane/core/core-services` | Pure registry and catalog logic in `:core-services`. |
| `platform/libs/container-runtime/api` | Shared `:deployment-provider-api` contracts. |
| `platform/libs/container-runtime` | Shared deployment backend runtime. |
| `platform/control-plane/core/core-services/api` (`:core-api`) | Host extension contracts, workload observations and capacity control. |
| `platform/libs/protocol` | Control-plane model and support code. The pinned SDK provides the shared Java libraries. |
| `platform/control-plane/core/execution-runtime` | Mandatory execution state and lifecycle. The nested `api/` provides `:execution-runtime-api`. Both projects are present in every server build. |
| `platform/control-plane/core/metrics` | Prometheus metric collection and history (`:metrics`). The nested `api/` provides `:metrics-api`, where modules declare the metrics they record or read. |
| `platform/libs/scheduler` | `:scheduler` owns the pending store, active index and worker lifecycle in `it.unimib.datai.nanofaas.scheduler`. Strategies compile against `:scheduler-api` in the nested `api/` directory. |
| `platform/control-plane/core/http` | HTTP routes, bindings and OpenAPI composition. |
| `platform/libs/forecasting-math` | Holt weights, state and numerical update shared by forecasting and concurrency control. |
| `platform/modules/*-deployment-provider` | Independently selected deployment adapters. |
| `platform/modules/forecasting/api` (`:forecasting-api`), `platform/modules/p2p-discovery/api` (`:p2p-discovery-api`) | Consumer contracts for the named capabilities, inside the module that owns them. `api` denotes what consumers may reference. |
| `platform/modules/<capability>` | Optional implementations, identified by their descriptor ID. Queue, offload, forecasting and configuration names retain their semantics. |
| [SDK catalog](https://github.com/Nanofaas/nanofaas-sdks) | `sdks/<language>`, `libraries/java/`, the generator and `runtime-contract/`. |
| [Function catalog](https://github.com/Nanofaas/nanofaas-functions) | `functions/<name>/<runtime>` for functions and `services/java/warm-echo` for the long-running example. |

The [component inventory](component-model.md) distinguishes mandatory and
optional modules from libraries. Modules own `api/`, `cli/`, `src/` and
`tests/`. Libraries have no CLI. Only selectable modules use recipe
descriptors. Java test sources live in `tests/java`. Nested API and CLI
targets retain standard Gradle source sets. A feature with `cli=false`
supplies neither a registration class nor a CLI test.

The HTTP module owns the Spring routes and OpenAPI composition. Its
`api/` project declares the mapping interfaces for optional capabilities.
Implement these interfaces in the feature module and keep its OpenAPI fragment
beside its descriptor. Extend existing operations with the composer's
`x-nanofaas-overlays`. The server applies `http.gradle` for the selected
handlers, including one-shot filtering. `OpenApiRouteCoverageTest` verifies
the compiled controllers against the selected document.

Optional deployment implementations retain `*-deployment-provider` IDs. The `container-deployment-provider` module implements the `container-local` backend: a module ID and a public runtime backend identifier have different roles.

Gradle composition and recipe JSON Schemas belong to the external [nanofaas-gradle-plugin](https://github.com/Nanofaas/nanofaas-gradle-plugin) repository. The Java control plane owns the static JVM and native Dockerfiles in `packaging/`, the shared native builder in `tools/native-java`, and checks of its real build files in `tools/build-tests`. The [platform repository](https://github.com/Nanofaas/nanofaas/tree/main/deploy) owns Helm, Compose, observability and the rootless containerd launcher. `platform/control-plane/app/Dockerfile` packages a prebuilt JAR; `Dockerfile.from-source` compiles from the repository-root context. The source filename now identifies its build semantics, independently of Compose. Recipe Dockerfiles remain filesystem inputs and are not copied into application staging.

## Publication decisions

Keep the wire contract and fixtures with the SDK implementations so SDK and
watchdog changes can be tested against the same revision. The control plane
pins that revision through `gradle/protocol-sdk.gradle`. A separate contracts
repository would add another version to reconcile. The function catalog
already distinguishes services from functions, so there is no second examples
tree in the host. The plugin has its own release cycle outside the host.

Keep historical measurements and plans at their [recorded paths](../README.md#historical).
Moving them would break relative references in retained evidence. Publish
current guidance through the documentation index and keep generated reports
out of that navigation.

Keep Java package changes separate from source moves. Before changing a
remaining shared namespace, map public SPI consumers and reflective lookups,
then migrate one owner and its tests together. Verify the ArchUnit boundaries,
Spring AOT registrations, native startup and the affected recipe selections
before removing old names. Preserve module IDs and published coordinates.

## Dependency boundaries

Production optional modules depend on contracts and shared libraries. Module integration tests can use the control plane, execution runtime and scheduler implementations. Sync queue owns its strategy, admission policy, wait estimator, settings and metrics. The app binds them to the shared engine when selected.

The contract map and its Gradle projects are listed in [the control-plane guide](../control-plane.md#what-a-module-compiles-against). The production graph check verifies descriptor requirements on sibling APIs and blocks implementation dependencies. Bytecode checks select classes by code source and enforce the API shape and allowed dependencies. The [testing guide](../testing.md#module-boundaries) describes the module and core-only profiles.

## Scheduling and verification

The host wires `:scheduler` and `:execution-runtime` independently. The engine
holds pending tickets while the runtime coordinates attempts and owns capacity.
Queue modules supply the ordering policies. Neither structural library can
depend on the other in production. Consumers that used the engine directly
must update its imports from `it.unimib.datai.nanofaas.execution` to
`it.unimib.datai.nanofaas.scheduler` and recompile. The public strategy
interfaces remain in `it.unimib.datai.nanofaas.executionruntimeapi`.

| Recipe | Available strategies | Scheduler suites |
| --- | --- | --- |
| `core` | None | Direct dispatch and retry without the engine or scheduler API |
| `async-only` | `per-function` | Base suites plus async module tests |
| `sync-only` | `shared-queue` | Base suites plus sync module tests |
| `queues` | Both, with runtime configuration | Base suites, both modules, conformance, model and switch races |

Run `./gradlew :scheduler:test :execution-runtime:test :verifyModuleContracts`
for the library and dependency checks. Use `python3 scripts/verify-java-selection.py queues`
or substitute a profile from the table to assemble a recipe with unselected
module sources removed. Server verification with a queue strategy requires a successful
`PendingWorkStoreTest` in the same invocation. CLI-only assembly remains independent.

Queue observation events now use the logger
`it.unimib.datai.nanofaas.scheduler.QueueObservation`, which defaults to OFF.
Update collectors before using [per-attempt queue measurements](../testing/one-shot-roulette.md).

### Scheduler verification on 13 December 2026

These results compare Java `438079349` with nanofaas-rust `3c5d827`.
Counts are successful cases in the named suites. Each row compares
behavior across implementations. The two test inventories differ.

| Behavior | Java | Rust |
| --- | --- | --- |
| P1. Reservations and indexes | `PendingWorkStoreTest` (16), `SchedulerConformanceTest` (62) | Scheduler crate, `pending_work` (20) and `pending_work_root_review` (1) for the store |
| P2. Switching with ready and delayed work | `SchedulerEngineSwitchTest` (19), `SchedulerSwitchRaceTest` (10) | Host library, `scheduler_switch_tests` (24) |
| P3. Wakeups, retries and completion | `SchedulerModelTest` (1), `CapacitySignalWakesTheEngineTest` (2) | Host library, `scheduler_worker_tests` (17) and the seeded attempt model (1) |
| P4. Composition and capability | `CoreOnlyApiTest` (2 in core), `SchedulerCompositionTest` (4) | Core `external_contract` (1), runtime-config with zero or one queue (1 per profile) |
| P5. HTTP switching and workload | `SchedulerSwitchHttpTest` (3), `SchedulerSwitchInvocationEquivalenceTest` (1), `EngineWorkloadMetricsTest` (3), two strategy independence cases | Both queues with runtime-config, five scheduler cases in `runtime_config` (10 total), `m3_async_queue` (25), `m3_sync_queue` (16) |

The host runs used both queues unless otherwise indicated. The two Java
core-only cases were skipped with queues enabled and passed in core.
The three Java suites using both real strategies are excluded when either
queue is absent. The Rust host library passed 513 cases and ignored one
environment-dependent TLS case. Latency requires a separate benchmark.
