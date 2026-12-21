# Compatibility and API reference

This guide follows Java `main`. For a reproducible installation, use the
[platform BOM](https://github.com/Nanofaas/nanofaas/blob/main/bom.yaml)
at a specific commit. Record its plugin version, SDK version and source
revisions with the recipe and image digests. The control planes, CLI and
SDKs have independent version numbers. A matching version string alone
does not identify the same build.

## Choose a runtime

| Function | Build tools | Entry point |
| --- | --- | --- |
| Java or Java Lite | JDK 25, Gradle wrapper | Java SDK handler |
| Python | Python 3.12+, uv | Python SDK handler |
| JavaScript | Node.js 24, npm | JavaScript SDK handler |
| Go | Go 1.26 | Go SDK handler |
| Rust | Stable Rust, edition 2024, minimum 1.85 | Rust SDK handler |
| Bash or executable | Interpreter or executable in the function image | Watchdog |

Use the [SDK catalog and tests](https://github.com/Nanofaas/nanofaas-sdks)
for runtime details and the [function catalog](https://github.com/Nanofaas/nanofaas-functions)
for examples. The generator needs Python 3.12+ and uv even for other languages.
Native Java builds also require GraalVM 25 with Native Image.

## Choose an execution mode

| Mode | Who runs the endpoint | Requirements |
| --- | --- | --- |
| EXTERNAL | The operator | Reachable endpoint URL. The [first invocation](../README.md#quick-start) uses only core. |
| DEPLOYMENT | One selected provider | Kubernetes, a Docker-compatible local daemon or [rootless containerd](deployment-containerd.md) on Linux |

Queueing, forecasting and peer discovery are build selections. P2P discovery
does not replicate the catalog or provide high availability. Use one writer.
Read [limits, retries and persistence](control-plane.md) before choosing
[upgrade and rollback](operations/upgrade.md).

For Linux AMD64 or ARM64, verify the manifest of **each** control plane,
function and sidecar image against the node architecture. A JVM test on
macOS does not qualify a Linux native image. Treat custom or untested
recipe and architecture combinations as experimental. The optional
`forecasting-wasm` module is experimental and requires `forecasting`.

## Generate the API for one selection

From the Java repository root with JDK 25 and unzip, generate the core-only
reference in a new directory. No running server is required.

```bash
./gradlew :control-plane:bootJar -PcontrolPlaneModules=none
out=$(mktemp -d)
unzip -p platform/control-plane/app/build/libs/app.jar META-INF/resources/openapi.yaml > "$out/core.yaml"
test -s "$out/core.yaml" && echo "$out/core.yaml"
```

For a deployed server use its own artifact. Follow the
[composition rules](control-plane.md#openapi-contract) before enabling
optional routes. The [CLI](nanofaas-cli.md) and
[function manifest](function-definition.md) describe client inputs.
