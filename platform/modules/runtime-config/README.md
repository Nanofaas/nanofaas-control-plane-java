# runtime-config

Optional control-plane module: hot-updatable runtime configuration with an
admin HTTP API — change selected control-plane settings without a restart.

## Provides

- `RuntimeConfigRegistry` — collects the `RuntimeConfigExtension` implementations;
  modules contribute immutable, namespaced snapshots and own
  validation, preparation and activation. The `RuntimeConfigExtension` contract itself lives in
  `:runtime-config-api`, so a module can implement it without depending on this one.
- `RuntimeConfigService` — versioned snapshots with optimistic concurrency;
  stale revisions raise `RevisionMismatchException`.
- `AdminRuntimeConfigController` — namespaced GET, validate and PATCH endpoints,
  active only when `nanofaas.admin.runtime-config.enabled=true`.

## Configuration

```yaml
nanofaas:
  admin:
    runtime-config:
      enabled: false   # default: admin API off
```

## Usage example

With `nanofaas.admin.runtime-config.enabled=true`, read the current snapshot
and patch it with optimistic concurrency:

```bash
# 1. Read the current snapshot (note the revision)
curl http://localhost:8080/v1/admin/runtime-config

# 2. Validate the control-plane namespace without applying it
curl -X POST http://localhost:8080/v1/admin/runtime-config/control-plane/validate \
  -H 'Content-Type: application/json' \
  -d '{"rateMaxPerSecond": 500}'

# 3. Apply it — expectedRevision must match the current revision
curl -X PATCH http://localhost:8080/v1/admin/runtime-config/control-plane \
  -H 'Content-Type: application/json' \
  -d '{
    "expectedRevision": 3,
    "values": {"rateMaxPerSecond": 500}
  }'
```

- Each module owns one namespace and its patch format. The `control-plane`
  namespace exposes `rateMaxPerSecond` and partial updates for
  `maxExecutionsGlobal`, `maxExecutionsPerFunction`,
  `maxCanonicalInputBytesGlobal`, `maxCanonicalInputBytesPerFunction`,
  `maxWaitersGlobal`, and `maxWaitersPerFunction`.
- Reducing a quota below current occupancy does not evict or reassign work.
  New reservations remain blocked until the corresponding owner count drains;
  increases apply immediately without changing generation ownership.
- A stale `expectedRevision` returns `409` with the current revision in
  `currentRevision` — re-read, then retry.
- Invalid patches return `422` with an `errors` list; a failed update returns `503` and leaves
  the active settings and revision unchanged. Every extension implements
  `prepare(patch)` and returns a `PreparedRuntimeConfigChange`. The service
  constructs the full response before activating the change with `commit()`.
  A failed metric or cleanup after activation cannot undo the update.

## HTTP errors

When the controller is enabled, use the stable `error` code for decisions and
`message` for display. A disabled controller can return a plain 404.

| Status | Code | Additional fields |
| --- | --- | --- |
| 400 | `INVALID_RUNTIME_CONFIG_REQUEST` | Check the JSON body and required fields |
| 404 | `RUNTIME_CONFIG_NAMESPACE_NOT_FOUND` | Check the selected modules |
| 409 | `RUNTIME_CONFIG_REVISION_CONFLICT` | `currentRevision` |
| 422 | `RUNTIME_CONFIG_VALIDATION_FAILED` | `errors` |
| 503 | `RUNTIME_CONFIG_BUSY` | Retry after the pending change completes |
| 503 | `RUNTIME_CONFIG_APPLY_FAILED` | `detail` |

## Notes

- The API is unauthenticated like the rest of the control plane (project
  constraint) — enable it only where the admin port is trusted.
- HTTP coverage: `AdminRuntimeConfigIntegrationTest` and
  `SchedulerRuntimeConfigIntegrationTest` call the endpoints of a running
  control plane.
