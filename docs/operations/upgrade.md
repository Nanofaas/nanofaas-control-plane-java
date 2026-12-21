# Upgrade and rollback of a single control plane

1. Record the running image digest, CLI version, configuration, selected modules,
   provider, chart revision and SDK pins. Compare them with the target
   [platform BOM](https://github.com/Nanofaas/nanofaas/blob/main/bom.yaml).
   Check each selected module and the generated OpenAPI of both builds.
   Verify that the target images support the worker architecture before rollout.
2. While the old binary is available, review `GET /v1/functions` and the
   [catalog migration rules](../control-plane.md#upgrading-legacy-function-registrations).
   Resolve obsolete execution modes, invalid timeouts and missing providers.
   Keep the original snapshot before making any changes.
3. Stop accepting writes and invocations, drain work and stop the sole writer.
   Save the catalog from the actual `NANOFAAS_REGISTRY_PATH` volume together
   with its ownership and permissions. Verify a restore to an isolated volume.
   A function list alone cannot restore the on-disk catalog. Queues, pending
   retries, execution history and live runtime settings are in-memory state.
4. Start the new binary on a copy of the catalog with isolated backends first.
   Check readiness, compare names, modes and provider selections, and invoke
   a disposable function. On Helm inspect the rendered volumes and update
   strategy before changing releases. Keep a single writer throughout.
5. Roll out with traffic paused. Check health, the function list, one known
   invocation and [metrics](../observability.md). Reapply reviewed runtime
   overrides against the new revision. Resume traffic only after these checks.

If a check fails, keep traffic paused. Stop the new writer, retain its catalog
for diagnosis and restore the old catalog, configuration, binary and provider
together. A Helm rollback alone does not revert a persistent volume. Recheck
readiness and the known invocation before reopening traffic. Reconcile any
writes accepted since the backup separately.

## Release record

For each rollout link the [Java tag](https://github.com/Nanofaas/nanofaas-control-plane-java/tags)
and the exact platform BOM commit in the release notes. Include the recipe,
generated API diff, image digests by architecture, SDK and CLI revisions,
required migrations and the last compatible snapshot. A source tag alone
does not guarantee published images. For an existing installation budget
downtime for draining, backup, startup and validation. Measure these steps
on a copy before scheduling the window.
