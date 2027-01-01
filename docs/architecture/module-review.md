# Java control plane module review

Baseline `ef10da834` and the changes in this review. The inventory is [components.json](components.json).

## Ownership and test evidence

The four mandatory modules and all thirteen selectable modules have implementation, API, tests and a CLI directory. The six features marked `cli=false` have a selection guide and no commands. Libraries are shared dependencies and expose no CLI. Applications compose these contributions.

The table counts source files by directory. Tests include dedicated test sources and fixtures. API and CLI tests count in Tests. “Shared” means the backend exports the common deployment contract. “None” means a test checks that the API project exports no classes.

Peak is the highest estimated decision count for one routine in the component. Use the routine column to locate that code.

JaCoCo 0.8.16 line and branch coverage merges Gradle test execution data and the extra CLI runs. Each source file is assigned to its owning directory by package and filename, including code compiled into the host and CLI. The generated registry is excluded. A dash means there are no measurable branches.

| Component | Src | API | CLI | Tests | Peak before → after | Current routine | Lines / branches |
| --- | ---: | ---: | ---: | ---: | ---: | --- | ---: |
| `core-services` | 23 | 33 | 18 | 43 | 14 → 14 | `applyTo` | 92% / 79% |
| `execution-runtime` | 61 | 8 | 3 | 94 | 20 → 20 | `walk` | 93% / 79% |
| `metrics` | 10 | 8 | 1 | 11 | 9 → 9 | `read` | 99% / 93% |
| `http` | 20 | 5 | 12 | 28 | 24 → 24 | `hasImmutableDifferences` | 96% / 84% |
| `async-queue` | 2 | none | 2 | 8 | 9 → 9 | `remove` | 94% / 84% |
| `autoscaler` | 10 | 2 | guide | 19 | 13 → 13 | `evaluateAndScale` | 98% / 93% |
| `build-metadata` | 3 | 2 | 2 | 6 | 5 → 5 | `parseModules` | 91% / 84% |
| `concurrency-control` | 15 | 1 | guide | 20 | 13 → 13 | `estimate` | 95% / 76% |
| `container-deployment-provider` | 17 | shared | guide | 23 | 14 → 14 | `runContainer` | 94% / 82% |
| `containerd-deployment-provider` | 7 | shared | guide | 13 | 12 → 12 | `ContainerdProperties` | 95% / 81% |
| `forecasting` | 12 | 4 | 1 | 14 | 16 → 16 | `replace` | 98% / 77% |
| `forecasting-wasm` | 3 | none | guide | 9 | 18 → 12 | `validateInputs` | 95% / 90% |
| `k8s-deployment-provider` | 17 | shared | guide | 27 | 11 → 11 | `getReplicaStatus` | 91% / 70% |
| `offload` | 39 | 2 | 1 | 49 | 54 → 26 | `asMeasured` | 92% / 67% |
| `p2p-discovery` | 26 | 4 | 1 | 36 | 21 → 21 | `collectResources` | 96% / 78% |
| `runtime-config` | 12 | 2 | 10 | 10 | 10 → 10 | `validate` | 93% / 78% |
| `sync-queue` | 9 | 9 | 1 | 15 | 11 → 11 | `syncQueueRuntimeConfigExtension` | 95% / 87% |
| `protocol` | 2 | 15 | — | 4 | 10 → 10 | `withLimits` | 86% / 76% |
| `scheduler` | 9 | 5 | — | 15 | 10 → 10 | `prepare` | 95% / 94% |
| `container-runtime` | 17 | 15 | — | 22 | 11 → 11 | `resume` | 92% / 77% |
| `forecasting-math` | 1 | 1 | — | 1 | 1 → 1 | `update` | 100% / — |
| `app` | 52 | — | — | 76 | 13 → 13 | `protectAndScaleUp` | 95% / 80% |
| `cli` | 10 | — | host | 6 | 8 → 8 | `parse` | 92% / 77% |

## Maintainability

| Indicator | Before | After |
| --- | ---: | ---: |
| Nonblank production lines | 44063 | 44042 |
| Routines with bodies | 3225 | 3233 |
| Routines above 15 | 26 | 24 |
| Decisions above 15, summed per routine | 140 | 98 |
| Clone pairs | 7 | 6 |
| Duplicated lines | 107 (0.22%) | 87 (0.18%) |

The excess decision count sums max(0, score − 15) across routines. The cutoff of 15 is descriptive. No enforcement threshold or remediation time is implied. Measurements cover tracked Java files under `platform/` and `clients/cli/` in both revisions, excluding test directories, fixtures and test source sets.

Tree-sitter 0.27 with tree-sitter-java 0.23.5 estimates decisions as one per routine plus conditions, loops, catch clauses, ternaries, non-default case or match arms and short-circuit boolean operators. Recovered trees for 7 files in each revision make these estimates approximate. jscpd 4.0.5 scanned the same inputs with `-m weak -k 80 -l 8 -x 50000 -z 2mb`.

## Findings and follow-up

- The CLI now rejects a revision outside the signed 64-bit range before sending a patch. Get, validate and patch share capability checks, output and error mapping.
- Offload validates null entries and relative URIs before copying the function map. The constructor estimate fell from 54 to 11. The largest remaining concentration is offload calibration and planning. Preserve numeric boundaries and resource limits when splitting those methods.
- Wasm forecasting now reads its dependency version from the project property. Run JVM checks on OpenJDK 25 or a matching GraalVM distribution. The initial run with a mismatched GraalVM failed nine forecasting tests. The pinned 25.6.5.1 libraries passed on OpenJDK 25.
- All 13 API builds apply the same Gradle convention. Module-specific exports and empty-API tests stay in their owners. Next inspect immutable-field comparisons in HTTP and resource collection in P2P.

## Verification

OpenJDK 25 on Linux ARM64. Gradle XML recorded 3196 passes and 12 skips, including build tests. JaCoCo recorded 18,287 of 19,498 lines (93.8%) and 8,537 of 11,147 branches (76.6%) across the 545 mapped production sources. SpotBugs uses the existing project baseline. PMD checks five unused-code rules. Both checks passed.

The default CLI loads three optional contributions even with all server modules selected. Separate CLI runs passed for `cli-core` (182), `cli-admin` (221), `cli-offload` (208) and a temporary JVM recipe containing all seven contributions (247). These runs overlap. The combined recipe used `[async-queue, sync-queue, forecasting, offload, p2p-discovery, runtime-config, build-metadata]`. Each server-only guide was also checked with Gradle dry-run.

The graph review associated 20 flows with the change set, chiefly CLI configuration lookup and HTTP serialization. The high-impact offload constructor kept its signatures and wire fields. Check this path and the three configuration subcommands when reviewing the change.

```sh
./gradlew -PcontrolPlaneModules=all test :verifyModuleContracts :namingStyle :nanofaas-cli:verifyCliCommands
./gradlew -PcontrolPlaneModules=all spotbugsMain :deadCode -PdeadCodeStrict=true
for recipe in cli-core cli-admin cli-offload; do
    ./gradlew -Precipe="recipes/$recipe.yaml" :nanofaas-cli:test :nanofaas-cli:verifyCliCommands
done
python3 -m unittest discover -s scripts -p test_components.py
```
