# Tutorial: Writing a nanofaas Function

This tutorial walks you through creating, building, and invoking a nanofaas
function from scratch. The example uses Python and includes the equivalent
handler changes for Java, JavaScript, Go and Rust. For a small HTTP function
without an SDK, backend setup and a restart verification, use
[Function lifecycle](function-lifecycle.md).

---

## Prerequisites

| Requirement | Version |
|---|---|
| nanofaas CLI (`nanofaas`) | built from the same revision as the server |
| Java (SDKMAN recommended) | 25 — *Java only* |
| Node.js + npm | 24 — *JavaScript only* |
| Git, uv and Python | Python 3.12 or newer |
| Go | 1.26 — *Go only* |
| Rust toolchain (rustup) | 1.85 or newer — *Rust only* |
| Docker or compatible runtime | required for local image builds only |
| nanofaas platform running | — |

Start the platform locally:

```bash
./gradlew :control-plane:bootRun   # API on http://localhost:8080
```

---

## Concepts

In managed HTTP examples, a function serves `POST /invoke` and `GET /health`
on port 8080. The SDK wires up the server; you write only the handler. STDIO and
FILE functions use a watchdog instead; runtimeMode and deployment backend are
separate choices. See the [manifest reference](function-definition.md).

The platform calls your handler with an `InvocationRequest`:

| Field | Type | Description |
|---|---|---|
| `input` | any | JSON body sent by the caller |
| `metadata` | map | Optional caller-supplied metadata |

The gateway wraps the result in InvocationResponse JSON. HTML or binary output
is not returned as a raw browser-facing response. See
[runtime and gateway contracts](function-lifecycle.md#runtime-and-gateway-contracts).

---

## Step 1 — Scaffold the project

Run these commands from the Java repository root. They use the
[SDK generator](https://github.com/Nanofaas/nanofaas-sdks#generate-a-function)
at the revision pinned by this control plane. Choose an empty output directory.

```bash
SDK_SHA=$(sed -n 's/^nanofaasSdkCommit=//p' gradle.properties)
uvx --from "git+https://github.com/Nanofaas/nanofaas-sdks@${SDK_SHA}" fn-init greet --sdk python --out ../my-functions --yes
cd ../my-functions/greet/python
./prepare.sh
```

For another language, replace `python` in both the command and directory name
with `java`, `javascript`, `go` or `rust`. Run the remaining commands from
that implementation directory. The parent contains the shared `function.yaml`,
`tests/` and `payloads/`. Each implementation has its own `deploy.yaml`.

## Step 2 — Implement the handler

Keep the generated validation for the required `text` field. Replace the
success response that returns `"ok"` with the line for your language.

| SDK | File | Replacement |
|---|---|---|
| Python | `handler.py` | `return {"result": f"Hello, {text}!"}` |
| Java | `src/main/java/.../GreetHandler.java` | `return Map.of("result", "Hello, " + input.get("text") + "!");` |
| JavaScript | `src/handler.ts` | `return { result: "Hello, " + input["text"] + "!" };` |
| Go | `main.go` | `return map[string]any{"result": "Hello, " + input["text"].(string) + "!"}, nil` |
| Rust | `src/main.rs` in `respond` | `HandlerResponse::new(json!({"result": format!("Hello, {}!", input.text)}), 200)` |

## Step 3 — Update the payloads

Use this case in `../payloads/happy-path.json` and replace the corresponding
entry in `../tests/correctness.json`. Keep the missing-input case.

```json
{
  "input": {"text": "Alice"},
  "expected": {"result": "Hello, Alice!"}
}
```

## Step 4 — Run unit tests

Update any generated test that asserts the literal result `"ok"` to expect
the greeting for its input. For example, `"hello"` produces `"Hello, hello!"`.

| SDK | Command |
|---|---|
| Python | `uv run --locked python -m pytest` |
| Java | `./gradlew test bootJar` |
| JavaScript | `npm test` |
| Go | `go test ./...` |
| Rust | `cargo test --locked` |

## Step 5 — Deploy

```bash
nanofaas deploy -f deploy.yaml
```

This builds the container image and registers the function on the control plane.
Set the registry and target architecture for your runtime. Changing image or env
on an existing function requires `--replace`, a delete/register sequence with
possible downtime; see [registration and updates](function-definition.md#registration-and-updates).

---

## Step 6 — Invoke

```bash
nanofaas invoke greet -d '{"text":"Alice"}'
```

Expected response — the `InvocationResponse` envelope, with the handler's
result nested under `output` (not returned raw):

```json
{
  "executionId": "...",
  "status": "success",
  "output": {"result": "Hello, Alice!"}
}
```

`statusCode`, `headers`, and `encoding` appear only when the handler sets them.
A handler-decided non-2xx status (marked by the `X-NanoFaaS-Function-Status`
response header) still prints this envelope, but the CLI exits `1` so pipelines
can distinguish it from a successful invocation.

---

## Step 7 — Run contract tests

```bash
nanofaas fn test greet --payloads ../payloads/
```

Runs every payload file against the deployed function and compares responses
to `expected`. A case also checks the HTTP status: `expectedStatusCode`,
200 when absent. `missing-input.json` declares the 422 the generated handler
returns for missing input.

---

## Step 8 — Invoke asynchronously (optional)

```bash
nanofaas enqueue greet -d '{"text":"Alice"}'
# returns {"executionId": "..."}

nanofaas exec get <executionId> --watch
```

---

## What's next

- Add more payload cases in `../payloads/` for edge cases and error paths.
- Deploy and verify catalog recovery: see [Function lifecycle](function-lifecycle.md).
- Deploy to Kubernetes: see [Kubernetes deployment](k8s.md).
- Run a full E2E load test: see [E2E tutorial](e2e-tutorial.md).
- Add the function key to a YAML scenario, inspect it with `nanolab.sh plan <scenario>`, then execute the same file with `nanolab.sh run <scenario>` (from a `nanolab` checkout with `NANOFAAS_ROOT` set to this repo).
