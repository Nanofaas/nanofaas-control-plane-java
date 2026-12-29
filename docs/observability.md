# Observability (Detailed)

## Metrics (Prometheus)

### Metrics profiles

Each metric declares a level next to the code that records it. The profile
picks the levels Prometheus is shown.

`nanofaas.metrics.profile` selects a cumulative metrics profile:

| Profile | Metrics enabled |
|---|---|
| `basic` | Production-essential metrics |
| `advanced` | `basic` plus histograms and detailed operational metrics |
| `soak` | The same as `advanced`. The name stays for the settings that use it |

`basic` keeps every per-function counter, the `function_queue_depth`,
`function_inFlight` and `function_dispatchable_backlog` gauges, the
`gateway_service_target_load` gauge that the rules of the platform chart need,
and the `function_latency_ms` and `function_e2e_latency_ms` timers (count and
sum, no histogram). It drops what only `advanced` publishes. Queries on these
return nothing under the default profile:

- every timer histogram;
- the `function_init_duration_ms`, `function_queue_wait_ms` and
  `function_completion_latency_ms` timers;
- `function_effective_concurrency`, `function_target_inflight_per_pod` and
  `function_concurrency_controller_mode`;
- the CPU and memory of functions;
- the per-function `sync_queue_*` series (the global `function=""` series stay);
- the ticket totals of the scheduler: `scheduler_pending`, `scheduler_claimed`,
  `scheduler_submitting` and `scheduler_delayed`;
- the times and bytes of HTTP requests as Netty measures them:
  `reactor_netty_http_server_response_time_seconds` and
  `reactor_netty_http_server_data_*`. `http_server_requests_seconds` times the
  same requests in every profile; nothing else counts the bytes. To have them
  under `basic`, start with `--management.metrics.enable.reactor.netty.http.server=true`;
- the runtime-config meters and the lifecycle-owner gauges below.

#### Choosing single metrics

`management.metrics.enable.<name>` shows (`true`) or hides (`false`) one metric
or one dotted group, whatever the profile. `<name>` is the name in the code:
`function_latency_ms`, `http.server`. These rules apply in order:

1. The setting for the metric, or for its closest dotted group.
2. `management.metrics.enable.all=false` hides everything else.
   `all=true` changes nothing: the profile still decides.
3. The level of the metric, compared with the profile.

Pass these settings on the command line
(`--management.metrics.enable.function_latency_ms=false`), in a configuration file
or in `SPRING_APPLICATION_JSON`. A plain environment variable does not work for a
name with underscores: Spring reads
`MANAGEMENT_METRICS_ENABLE_FUNCTION_LATENCY_MS` as `function.latency.ms`, which is
no metric, and reports nothing.

`management.metrics.distribution.percentiles-histogram.<name>` decides about the
buckets of a metric in the same way, and also wins over the profile.

A module can read a metric that Prometheus is not shown. For example,
`concurrency-control` reads `function_latency_ms`: hiding it does not affect the
module. The control plane keeps recording it and leaves it out of the scrape. A
metric that is neither shown nor read by a module is not recorded.

The Kubernetes HPA reads `function_queue_depth`, `function_inFlight` and
`function_dispatch_total` from Prometheus. If a function scales on one that is
hidden, or that a build without a queue module does not record, the control plane
logs a warning when the function is registered.

A metric without a declared level appears from `advanced`. The control plane logs
its name once.

Timers named `*_ms` are exported by Prometheus in **seconds**, as
`<name>_seconds_count`, `<name>_seconds_sum` and, with a histogram,
`<name>_seconds_bucket`: `function_latency_ms` is scraped as
`function_latency_ms_seconds_*`.

The lifecycle-owner gauges tell whether something is retained longer than it
should. The five of the control plane are `advanced`. The one of the Java SDK is
published by a function whose own `nanofaas.metrics.profile` is `soak`. They are
aggregate and unlabelled, so each has cardinality `1` per process.

| Component | Metric | Unit | Authoritative owner | Settlement/release event | Cardinality |
|---|---|---|---|---|---|
| Control plane | `invocation_execution_reservations` | reservations | Global logical-execution reservations in `InvocationCapacity` | The logical execution reservation closes on terminal settlement or abandonment | `1` |
| Control plane | `invocation_canonical_input_bytes` | bytes | Global canonical-input reservations in `InvocationCapacity` | The canonical-input reservation closes with its logical execution | `1` |
| Control plane | `execution_waiters_retained` | waiters | Retained synchronous waiters in `WaiterCapacity` | The waiter detaches on completion, cancellation, or timeout | `1` |
| Control plane | `execution_expiry_queue_depth` | tasks | The execution-expiry executor queue | The expiry task executes or is cancelled and removed | `1` |
| Control plane | `function_capacity_retired_generations` | generations | Retired and draining generations in `FunctionCapacityRegistry` | A retired generation finishes draining and is released | `1` |
| Java SDK | `runtime_active_handlers` | handlers | Reserved permits in `HandlerExecutor` | The physical handler task releases its permit in its `finally` block | `1` |

The JavaScript SDK adds no `soak`-specific metrics. NanoLab uses its existing
runtime ownership gauges when that role is present.

- function_queue_depth{function}
- function_inFlight{function}
- function_effective_concurrency{function} (`advanced`)
- function_dispatchable_backlog{function}
- function_enqueue_total{function}
- function_dispatch_total{function}
- function_success_total{function}
- function_error_total{function}
- function_retry_total{function}
- function_latency_ms{function}
- function_e2e_latency_ms{function}
- function_queue_wait_ms{function}
- function_cold_start_total{function}, function_warm_start_total{function}
- function_init_duration_ms{function} (`advanced`: how long a cold start initialized)

#### Counters that are easy to confuse

| Counter | Counts |
|---|---|
| `function_enqueue_total` | Entries into a queue, one more for each retry. An invocation dispatched without a queue is not there |
| `function_admitted_total{path}` | Invocations accepted, once each, with or without a queue |
| `function_queue_rejected_total` | Refusals by a full queue, those of a retry included |
| `function_refused_total{path}` | Invocations refused at admission. A retry that finds the queue full is not there |

`path` is `sync` or `async`. Use `function_admitted_total` and
`function_refused_total` for what callers experienced, the other two for the work
of the queue.

#### What the three duration timers actually sample

These three are easy to confuse, and they deliberately do NOT have the same
sample count. All are measured on monotonic time, so a clock step between
admission and completion cannot fabricate a duration.

| Metric | Interval | Recorded for |
|---|---|---|
| `function_e2e_latency_ms` | original admission → the invocation's conclusion | every admitted invocation, **exactly once**, whatever concluded it |
| `function_latency_ms` | this attempt's dispatch → its observed completion | only attempts that produced an observed completion |
| `function_queue_wait_ms` | this attempt's enqueue → its dispatch | only attempts that were dispatched |

The end-to-end timer measures the *invocation*, so retries and the waits between
them are inside it, and the interval starts at the ORIGINAL admission — a retry
does not restart the clock. It is recorded once per invocation on every terminal
policy: normal completion, a sync caller's timeout, a queue-wait timeout, an
administrative expiry, an offloaded call concluded by the remote plane, and a
function removed while its work was still queued.

`function_latency_ms` measures the *attempt*, not the invocation, and it is
censored on purpose: an invocation that timed out or expired while its dispatch
was still in flight records no service-time sample at all, because the attempt
never produced one and a truncated value would read as a fast success. So
`function_latency_ms` has fewer samples than `function_e2e_latency_ms` under
load, and the gap is not a bug — it is the censored population. Read
`function_e2e_latency_ms` for what a caller experienced, and `function_latency_ms`
only for how long the runtime took on the attempts it finished.

The four common per-function workload gauges above have one provider,
`EngineWorkloadMetricsSource`, whichever queue module or scheduling strategy is
selected. Dashboards, HPA rules, and autoscaling should use those names
independently of the selected queue module.

### CPU and memory of functions

What the replicas of a managed function use, added up by the control plane. All
six are `advanced`:

| Metric | Meaning |
|---|---|
| `function_cpu_seconds_total{function}` | CPU time used by all replicas, also by those already gone |
| `function_memory_working_set_bytes{function}` | Memory in use, without the file cache the kernel can drop |
| `function_memory_working_set_max_bytes{function}` | The same, for the replica that uses most |
| `function_replicas_measured{function}` | Replicas that were read |
| `function_cpu_limit_cores{function}` | CPU limit of one replica, absent when there is none |
| `function_memory_limit_bytes{function}` | Memory limit of one replica, absent when there is none |

The control plane asks the deployment provider every 15 seconds, and only when at
least one of the six is shown to Prometheus or kept in the history below. When a
replica cannot be read, memory becomes `NaN` and the CPU counter stays where it
was; the next complete reading includes what was missed. The log names the reason
once.

Every provider reports them, each in its own way:

| Provider | Where the numbers come from | What it needs |
| --- | --- | --- |
| `container-deployment-provider`, Docker | The Docker API, with the command line adapter too | With that adapter, a context whose address is a `unix://` or `tcp://` one, without TLS |
| `container-deployment-provider`, Podman | The cgroup of each container | The control plane on the same machine, not inside a container, and cgroup version 2. Without root also systemd, or the containers have no cgroup of their own |
| `containerd-deployment-provider` | containerd | cgroup version 2 |
| `k8s-deployment-provider` | The kubelet of each node, port 10250 | [A permission for the whole cluster](k8s.md#reading-the-cpu-and-memory-of-functions) |

The first three measure when they are asked. A kubelet answers with its last
measurement, which can be 20 seconds old, so on Kubernetes the values at each multiple
of 15 seconds are computed on the line between the measurements before and after it.
Rows of the history below therefore come up to half a minute late, and the CPU of a
row can be a few hundredths of a core away from the truth when the load changes
quickly. Use `step=30s` to fit a model. A pod that has just started is unknown until
its kubelet measures it, usually within the same half minute; when that takes longer,
the row is `null` instead of a guess. Rows are also `null` when the clocks of a node and
of the control plane are more than half a minute apart.

CPU counts from the first reading of a function after the control plane started.
What its replicas had used before is left out, so a restart does not look like a peak
to Prometheus. A replica that appears later counts in full.

### The last ten minutes over HTTP

The control plane can keep the last ten minutes of chosen metrics and give them as
rows, for a model or a script that has no Prometheus. Name them as Prometheus
exposes them; nothing is kept by default:

```yaml
nanofaas:
  metrics:
    keep: [function_cpu_seconds_total, function_memory_working_set_bytes, function_success_total]
```

`NANOFAAS_METRICS_KEEP` takes the same list, separated by commas. The profile does
not matter: a metric can be kept and still be hidden from Prometheus.

```bash
curl "localhost:8080/v1/metrics?name=function_cpu_seconds_total&name=function_success_total&function=word-stats"
nanofaas control-plane metrics --name function_cpu_seconds_total --name function_success_total \
  --label function=word-stats --period 5m --step 15s
```

- `name` is repeated for each column, up to 20. `period` (default and maximum `10m`)
  and `step` (default `15s`) are seconds or minutes. The history is read every five
  seconds, so `step` is a multiple of `5s`, or of `15s` when one column is the CPU or
  memory of a function.
- Every other parameter is a label, so labels called `name`, `period` or `step`
  cannot be asked for. Labels that match exactly win, so
  `sync_queue_depth` without `function` is the total. Labels that match several
  series are refused.
- In each row, a counter is the increase between `from` and `to`; any other metric is
  its value at `to`. Rows end at multiples of `step`, so all columns of a row describe
  the same interval.
- `null` means unknown: a reading failed or came more than 0.75 seconds late (half a
  minute for the CPU and memory of functions), or no series of that name has the labels
  asked for. It never means zero.
- `configurationChanged` is `true` when the function was registered again, or its
  image, environment, concurrency settings, CPU limit or memory limit changed inside
  the interval. Leave those rows out when fitting a model. Replicas are replaced
  while a new image rolls out, so the rows right after it may still mix the two.

The history is in memory and restarts with the control plane. It holds up to 5000
series, about 10 MB; the log says when more are asked for.

`scripts/function_usage_check.py` compares these numbers with the cgroup of a real
container, on any provider.

### Sync Queue Metrics

- sync_queue_depth (`function=""` for the global series, function name otherwise)
- sync_queue_admitted_total
- sync_queue_rejected_total

The per-function series of all three are `advanced` only; `basic` keeps the global
`sync_queue_depth{function=""}`.

In the `SYNC_QUEUE` admission profile, `sync_queue_depth` reads the engine's
outstanding reservations: pending tickets plus a provisional claim or a submit
until it settles. In other
admission profiles it is zero. `sync_queue_wait_seconds` and
`sync_queue_timedout_total` no longer exist: nothing had recorded them since the
queue moved into the shared scheduler engine. A sync caller whose ticket passes
its queue deadline gets a `429` with reject reason `TIMEOUT`.

### Queue Contention Reading Guide

Several signals below are per-function `sync_queue_*` series and
`function_effective_concurrency`, which need the `advanced` profile.

- Rising `sync_queue_depth{function}` together with flat `function_dispatch_total{function}` usually means admission is succeeding faster than dispatch slots reopen.
- A high `sync_queue_rejected_total{function}` with low depth points to estimated-wait rejection, not raw queue-capacity exhaustion.
- If `function_dispatch_total{function}` keeps growing but `function_success_total{function}` and `function_error_total{function}` lag, look at completion latency rather than scheduler fairness.
- Compare queue depth against `function_inFlight{function}` and `function_effective_concurrency{function}`. Persistent depth with low in-flight implies the function is under-provisioned or slot-limited; persistent depth with high in-flight implies the runtime itself is slow.
- After the fairness changes, short bursts from colder functions should still show dispatch growth even while one hot function maintains backlog. If one function's dispatch counter starves completely while others are active, that is now a regression signal.

### Autoscaler Interpretation

- `function_dispatch_total{function}` is a cumulative Prometheus counter.
- Internal autoscaling for `rps` uses the delta between successive `function_dispatch_total` samples divided by elapsed sample time. The raw cumulative counter value is not used directly as load.
- INTERNAL scaling specs accept only `queue_depth`, `in_flight`, and `rps` metric types. Unsupported metric names are rejected during function registration/spec resolution.

### Perf Regression Coverage

- The repository includes structural hot-path regression tests instead of absolute microbenchmarks. They assert progress and allocation-sensitive behavior such as replay reuse, sync queue forward progress behind a blocked head, and async fairness between hot and cold functions.
- When tuning queueing behavior, prefer preserving those structural guarantees over chasing a fixed local timing number. Absolute timings are environment-sensitive; fairness and reuse guarantees are not.
- The Go function SDK exposes its own Prometheus endpoint at `/metrics`, including runtime-side counters for invocations, handler duration and cold starts.

## Example PromQL queries

Metrics are exposed at `/actuator/prometheus` on port 8081. The bundled
Prometheus (installed by the [platform Helm chart](https://github.com/Nanofaas/nanofaas/tree/main/deploy/helm/nanofaas))
discovers them via service annotations; without the chart, point Prometheus at
the actuator endpoint directly.

```promql
# Error rate per function (percent)
rate(function_error_total{function="word-stats"}[5m])
  / (rate(function_success_total{function="word-stats"}[5m])
     + rate(function_error_total{function="word-stats"}[5m])) * 100

# Invocation latency p95, in seconds (advanced profile: needs the histogram)
histogram_quantile(0.95, sum by (le) (rate(function_latency_ms_seconds_bucket{function="word-stats"}[5m])))

# Invocation latency mean, in seconds (any profile: count and sum)
rate(function_latency_ms_seconds_sum{function="word-stats"}[5m]) / rate(function_latency_ms_seconds_count{function="word-stats"}[5m])

# Cold starts: share of dispatches that started cold (any profile)
rate(function_cold_start_total{function="word-stats"}[1h])
  / (rate(function_cold_start_total{function="word-stats"}[1h]) + rate(function_warm_start_total{function="word-stats"}[1h]))

# Cold start: average initialization time, in seconds (advanced profile)
rate(function_init_duration_ms_seconds_sum{function="word-stats"}[1h]) / rate(function_init_duration_ms_seconds_count{function="word-stats"}[1h])

# Queue backlog: pending async work per function
function_queue_depth{function!=""}

# Sync admission pressure: rejection ratio by reason (advanced profile)
rate(sync_queue_rejected_total{function="word-stats"}[5m]) / rate(sync_queue_admitted_total{function="word-stats"}[5m])

# Autoscaling: effective load per replica (the autoscaler's rps signal)
rate(function_dispatch_total{function="word-stats"}[1m]) / max by (function) (kube_deployment_status_replicas{deployment="fn-word-stats"})

# Offload activity (offload module)
rate(nanofaas_offload_total[5m])
```

See the queue-contention and autoscaler interpretation notes above before
acting on a query result: a high rejection ratio with low depth means
estimated-wait rejection, not capacity exhaustion.

## Health

- /actuator/health/liveness
- /actuator/health/readiness

## Logging

- Structured logs with:
  - executionId
  - functionName
  - traceId
  - attempt
  - status
- In the Java function runtime, `executionId` in logs comes from `X-Execution-Id` first and falls back to configured `EXECUTION_ID` only when the header is missing or blank.
- In the Go function runtime, request-scoped logging resolves `executionId` and `traceId` from request headers first and falls back to `EXECUTION_ID` / `TRACE_ID` only for cold-mode compatibility.
- The runtime does not synthesize placeholder execution IDs for logging. If neither the request header nor `EXECUTION_ID` is available, MDC stays empty for `executionId`.

## Tracing

- Propagate X-Trace-Id header from gateway to function pod.
- Function runtimes resolve `X-Trace-Id` from `/invoke` for the handler and its logs, falling back to configured `TRACE_ID` when the header is absent. Warm runtimes send no completion callback: the result and its status travel in the `/invoke` response. The one-shot watchdog alone still sends `X-Trace-Id` on its completion callback.
- Successful `/invoke` responses from the Java function runtime can carry `X-Cold-Start: true` and `X-Init-Duration-Ms` only for the first invocation attempt handled by that runtime process.
- Successful `/invoke` responses from the Go function runtime also expose `X-Cold-Start: true` and `X-Init-Duration-Ms` only on the first handled invocation of that process.
- Optional: OpenTelemetry export in later phase.

## Shared logging contract

Structured logging uses [logging schema v1](https://github.com/Nanofaas/nanofaas-sdks/blob/main/runtime-contract/logging-schema.json) and a shared cross-language corpus. Each event is one UTF-8 JSON line with `schemaVersion`, UTC `timestamp`, uppercase `level`, `service`, `logger`, and `message`. Invocation fields `executionId`, `traceId`, `functionName`, and positive `attempt` are optional and omitted when unavailable. Application fields belong under `attributes`; they cannot overwrite runtime correlation.

`NANOFAAS_LOG_FORMAT=json|text` selects the application format (default text); `NANOFAAS_LOG_SERVICE` optionally selects its service name. SDK embedding does not automatically replace the host logger. Python JSON output migrates `execution_id`/`trace_id` to the canonical camelCase names. Modules in one process share its backend; independent executables configure their own logging. No runtime sends directly to the log backend.

The optional [edge logging deployment](https://github.com/Nanofaas/nanofaas/blob/main/deploy/observability/README.md) provides
one Fluent Bit per Docker/CRI node and a separately hosted Loki/Grafana backend.
It is disabled by default in Helm, supports an existing push endpoint, persists
checkpoints/chunks and exposes collector metrics. Select JSON separately in each
autonomous process and managed function's `env`; modules inside a process inherit
its backend. Request IDs are searchable JSON fields, never Loki labels. Buffer
limits, rotation and the possibility of loss/duplicates are documented there.

## Physical release receipts in experiment logs

The Rust SDK emits one `runtime.execution.released` event when an attempt releases
its last handler reservation. The JSON envelope carries `executionId`; attributes
carry `receiptSchemaVersion: 1`, `incarnation`, `dispatchAttempt`, `state: RELEASED`,
`occupancySeconds`, `responseStatus` and `handlerStarted`. A timeout response can
precede this event if a blocking handler still holds capacity. The receipt records
the resolved response outcome, including output-validation errors.

For Docker experiment VMs, use
[`fluent-bit-journal.conf`](https://github.com/Nanofaas/nanofaas/blob/main/deploy/observability/fluent-bit-journal.conf) with
Docker's `journald` log driver and a persistent host journal. Mount the journal and
machine ID read-only into the collector; keep its cursor and chunk directory on
persistent storage. Container removal then does not delete unread receipt logs.
The existing json-file/CRI collector configuration remains available for other
deployments. NanoLab provisions the owned VMs and the Workbench collector role
supplies the mounts; neither SDK nor control plane calls Loki directly.

NanoLab correlates these events with client terminal execution identities and
validates attempt, node, schema and release state before writing `physical.jsonl`.
Duplicate delivery is deduplicated; contradictory receipts fail collection, and
missing releases remain incomplete evidence. k6 records client-visible responses,
Prometheus aggregates measurements, and these logs provide per-attempt release
evidence. Journal retention and collector buffers are bounded: disk exhaustion,
retention expiry or abrupt process/host loss can still leave missing receipts.
