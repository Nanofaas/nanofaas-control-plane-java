# forecasting-wasm

This server feature registers no CLI commands (`cli=false`). Add the
following selection to the recipe, keeping any other required modules.

```yaml
controlPlane:
  modules: [forecasting, forecasting-wasm]
```

Select `forecasting` together with this module. The bundled Holt guest
is loaded by the forecasting service.
Enable `nanofaas.forecasting.enabled=true` and use the GraalVM version
pinned in `gradle.properties` or run the JVM tests with OpenJDK 25.

From the repository root, verify CLI ownership and run the API and server tests.

```sh
python3 scripts/check_components.py
./gradlew -PcontrolPlaneModules=forecasting,forecasting-wasm :forecasting-wasm-api:test :control-plane-modules:forecasting-wasm:test
```
