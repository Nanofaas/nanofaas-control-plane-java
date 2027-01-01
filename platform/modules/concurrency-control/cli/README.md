# concurrency-control

This server feature registers no CLI commands (`cli=false`). Add the
following selection to the recipe, keeping any other required modules.

```yaml
controlPlane:
  modules: [async-queue, forecasting, concurrency-control]
```

The concurrency controller requires `forecasting` and at least one of
`async-queue` or `sync-queue`. Keep the selected queue enabled when
checking admission under load.

From the repository root, verify CLI ownership and run the API and server tests.

```sh
python3 scripts/check_components.py
./gradlew -PcontrolPlaneModules=async-queue,forecasting,concurrency-control :concurrency-control-api:test :control-plane-modules:concurrency-control:test
```
