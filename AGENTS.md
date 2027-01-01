# Repository Guidelines

## Project Structure & Module Organization

- `platform/libs/protocol/` contains shared DTOs and runtime interfaces (e.g., handler contracts used by both services).
- `platform/control-plane/app/` composes the mandatory `core-services`, `execution-runtime`, `metrics` and `http` modules under `platform/control-plane/core/`. `http` composes routes and OpenAPI, including bindings from `platform/modules/managed-deployment` when a provider is selected. See `docs/architecture/component-model.md`.
- `platform/modules/` contains the selectable implementations, APIs, CLI extensions and tests. The queue engine and its API live in `platform/libs/scheduler/`.
- The SDKs, watchdog and generator live in `Nanofaas/nanofaas-sdks`. Functions and warm-echo live in `Nanofaas/nanofaas-functions`.
- `docs/` holds architecture and operational documentation; the API spec is composed at build time from `platform/control-plane/core/http/api/openapi/core.yaml` plus per-module `platform/modules/<id>/openapi.yaml` fragments into a generated `/openapi.yaml` packaged into each artifact (see `docs/control-plane.md`).
- The platform repository (`Nanofaas/nanofaas`) owns Helm, Compose, observability and the rootless containerd launcher. This checkout owns the Java recipe Dockerfiles in `packaging/` and build helpers in `scripts/`.
- Module and library tests live in `tests/java`, with nested contract and CLI tests under `api/src/test/java` and `cli/src/test/java`. Application tests live in `src/test/java` with E2E tests under `platform/control-plane/app/src/test/java/.../e2e`.

## Build, Test, and Development Commands

- `./gradlew build` — compile all modules and assemble artifacts.
- `./gradlew test` — run unit/integration/E2E tests (requires container runtime).
- `./gradlew :control-plane:bootRun` — run the control plane locally.
- `docker build -f platform/control-plane/app/Dockerfile -t nanofaas/control-plane platform/control-plane/app` — create a JVM image on Distroless Java 25.
- `scripts/native-java-image.sh control-plane` — create a native control-plane image on Distroless.
- `scripts/native-build.sh` — build the Java control plane and CLI with the configured GraalVM release.
- `./nanolab.sh run deployment-lifecycle-container.yaml` (run from a `nanolab` checkout with `NANOFAAS_ROOT` set to the platform checkout and `NANOFAAS_FUNCTIONS_ROOT` to its pinned functions catalog) — run local container E2E validation.
- `./nanolab.sh run deployment-lifecycle-k8s.yaml --environment multipass.yaml` — provision a VM with k3s, deploy via Helm, and validate the platform through HTTP and Kubernetes resource assertions (requires NanoLab and a VM environment).

## Coding Style & Naming Conventions

- Java 25 toolchain; 4-space indentation; `it.unimib.datai.nanofaas` package root.
- Python 3.12 or newer for every Python project (SDK, tools, functions); function images use `python:3.12-alpine` in both build stages with dependencies precompiled (`uv pip install --compile-bytecode`), except a function whose dependencies ship only glibc wheels (such as `mlimage` with PyTorch), which uses `python:3.12-slim`.
- Class names `PascalCase`, methods/fields `camelCase` (test methods too, no underscores), constants `SCREAMING_SNAKE_CASE` except the logger `log`. `./gradlew namingStyle` enforces it and is part of `check` and `releaseChecks`.
- Configuration lives in `platform/control-plane/app/src/main/resources/application.yml`.

## Testing Guidelines

- JUnit 5 is the primary framework; tests are named `*Test.java`.
- Kubernetes end-to-end validation is owned by NanoLab (`deployment-lifecycle-k8s` scenario). NanoFaaS does not provision infrastructure for E2E tests.

## Project Constraints & Requirements (FaaS MVP)

- Language: Java with Spring Boot; native image support via GraalVM build tools.
- A single control-plane pod handles direct dispatch. Queue strategies add in-memory queueing and a dedicated scheduler thread.
- Functions run through a selected deployment provider (Kubernetes, Docker or rootless containerd) in `DEPLOYMENT` mode, or at a supplied endpoint in `EXTERNAL` mode.
- No authentication/authorization in scope.
- Prometheus metrics exposed via Micrometer/Actuator.
- Retry default is 3 and must be user-configurable; clients handle idempotency.
- Performance and low latency take priority over feature breadth.

## Commit & Pull Request Guidelines

- Use short, imperative commits (e.g., `Add queue backpressure`).
- PRs should include a summary, tests run, and updates to `docs/` and the relevant `platform/control-plane/core/http/api/openapi/core.yaml` or module `openapi.yaml` fragment when behavior changes. Coordinate deployment changes in `Nanofaas/nanofaas`.

<!-- gitnexus:start -->
# GitNexus — Code Intelligence

This project is indexed by GitNexus as **nanofaas** (13942 symbols, 38947 relationships, 300 execution flows).

> Index stale? Run `node .gitnexus/run.cjs analyze --index-only` from the project root — it auto-selects an available runner. No `.gitnexus/run.cjs` yet? Bootstrap with `npx`, `bunx`, or `pnpm dlx` — e.g. `bunx gitnexus@latest analyze` (npm 11 npx crash; #1939).

## Always Do

- **MUST run impact before editing.** Use `impact({target: "symbolName", direction: "upstream"})` or `node .gitnexus/run.cjs impact "symbolName" --direction upstream --repo .`; report callers, processes, and risk. Never substitute grep for graph analysis.
- **MUST analyze graph changes before committing.** Use `detect_changes({scope: "all"})` (MCP) or `node .gitnexus/run.cjs detect-changes --scope all --repo .` (CLI fallback). `partial: true` or `truncated: true` is not a clean check — a zero means unseen, not unaffected; re-run it. For regression review: `detect_changes({scope: "compare", base_ref: "main"})` or `node .gitnexus/run.cjs detect-changes --scope compare --base-ref "main" --repo .`.
- MUST warn on HIGH/CRITICAL `risk` pre-edit; never use `riskSharedAxes` to waive a HIGH/CRITICAL `risk` warning. Compare File/symbol: MCP File omits axes; Graph-RAG expands File.
- **MUST treat `risk: UNKNOWN` as unresolved, not as low.** An empty caller set is not evidence the symbol is unused — it can also mean the callers are not resolvable by the index (plain-object property access, dynamic dispatch, cross-language calls). `impact` pairs `UNKNOWN` with a `riskNote` saying so. Confirm with a text search before treating the symbol as safe to change or delete; do not proceed on the strength of a zero.
- **MUST use `query({search_query: "concept"})` for concepts/flows, `context({name: "symbolName"})` for a named symbol, or `impact` for blast radius, on read-only callers, dependencies, imports, or execution flow.** Graph first; text search only for empty/`UNKNOWN`/literals.
- For security review, `explain({target: "fileOrSymbol"})` lists taint findings (source→sink flows; needs `analyze --pdg`).

## Never Do

- NEVER edit a function, class, or method before MCP/CLI impact analysis.
- NEVER ignore HIGH or CRITICAL risk warnings from impact analysis, and never read `UNKNOWN` as an all-clear — it means the walk could not answer, which is the one verdict that requires confirming by other means.
- NEVER rename symbols with find-and-replace — use `rename` which understands the call graph.
- NEVER commit before MCP/CLI graph change analysis.

## Resources

| Resource | Use for |
| --- | --- |
| `gitnexus://repo/nanofaas/context` | Codebase overview, check index freshness |
| `gitnexus://repo/nanofaas/clusters` | All functional areas |
| `gitnexus://repo/nanofaas/processes` | All execution flows |
| `gitnexus://repo/nanofaas/process/{name}` | Step-by-step execution trace |

## CLI

| Task | Read this skill file |
| --- | --- |
| Understand architecture / "How does X work?" | `.claude/skills/gitnexus-exploring/SKILL.md` |
| Blast radius / "What breaks if I change X?" | `.claude/skills/gitnexus-impact-analysis/SKILL.md` |
| Trace bugs / "Why is X failing?" | `.claude/skills/gitnexus-debugging/SKILL.md` |
| Rename / extract / split / refactor | `.claude/skills/gitnexus-refactoring/SKILL.md` |
| Tools, resources, schema reference | `.claude/skills/gitnexus-guide/SKILL.md` |
| Index, status, clean, wiki CLI commands | `.claude/skills/gitnexus-cli/SKILL.md` |

<!-- gitnexus:end -->
