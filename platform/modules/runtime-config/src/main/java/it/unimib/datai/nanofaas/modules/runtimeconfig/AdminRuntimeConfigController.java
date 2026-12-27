package it.unimib.datai.nanofaas.modules.runtimeconfig;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.server.ServerWebInputException;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

@RestController
@RequestMapping("/v1/admin/runtime-config")
@ConditionalOnProperty(name = "nanofaas.admin.runtime-config.enabled", havingValue = "true")
public class AdminRuntimeConfigController {
    private static final String ERROR = "error";
    private static final String MESSAGE = "message";

    private final RuntimeConfigService service;
    private final ExecutorService adminExecutor;

    public AdminRuntimeConfigController(RuntimeConfigService service, ExecutorService adminExecutor) {
        this.service = service;
        this.adminExecutor = adminExecutor;
    }

    private static ResponseEntity<Object> unknownNamespace() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(
                ERROR, "RUNTIME_CONFIG_NAMESPACE_NOT_FOUND", MESSAGE, "Runtime configuration namespace not found"));
    }

    private static ResponseEntity<Object> invalidValues(List<String> errors) {
        return ResponseEntity.unprocessableEntity().body(Map.of(
                ERROR, "RUNTIME_CONFIG_VALIDATION_FAILED", MESSAGE, "Runtime configuration validation failed",
                "errors", errors));
    }

    @ExceptionHandler(ServerWebInputException.class)
    public ResponseEntity<Object> invalidBody() {
        return ResponseEntity.badRequest().body(Map.of(
                ERROR, "INVALID_RUNTIME_CONFIG_REQUEST", MESSAGE, "Invalid runtime-config body"));
    }

    @GetMapping
    public RuntimeConfigSnapshot get() {
        return service.getSnapshot();
    }

    @GetMapping("/{namespace}")
    public ResponseEntity<Object> getNamespace(@PathVariable("namespace") String namespace) {
        RuntimeConfigSnapshot snapshot = service.getSnapshot();
        return snapshot.namespaces().containsKey(namespace)
                ? ResponseEntity.ok(snapshot.namespaces().get(namespace))
                : unknownNamespace();
    }

    // 422 without an exception is the point of this endpoint: it reports whether a
    // patch would be accepted, and the contract (openapi.yaml) declares that status
    // as the "invalid values" answer. The CLI reads it as an answer, not a failure.
    @SuppressWarnings("java:S6863")
    @PostMapping("/{namespace}/validate")
    public ResponseEntity<Object> validate(@PathVariable("namespace") String namespace, @RequestBody Map<String, Object> values) {
        try {
            List<String> errors = service.validate(namespace, values);
            return errors.isEmpty()
                    ? ResponseEntity.ok(Map.of("valid", true))
                    : invalidValues(errors);
        } catch (UnknownRuntimeConfigNamespaceException _) {
            return unknownNamespace();
        }
    }

    /**
     * Runs the actual update off the Netty event loop, on a single-worker/single-queue-slot
     * admin executor: {@link RuntimeConfigService#update} may block until a namespace's
     * two-phase change commits (e.g. the scheduler switch's linearization point), and a 200
     * must never be returned before that commit happens. Admission to the executor is checked
     * BEFORE the service is invoked at all, so a busy admin path fails fast with 503 rather
     * than queuing indefinitely or blocking a reactor thread.
     */
    @PatchMapping("/{namespace}")
    public Mono<ResponseEntity<Object>> patch(@PathVariable("namespace") String namespace, @RequestBody PatchRequest request) {
        if (request.expectedRevision() == null || request.values() == null) {
            return Mono.just(ResponseEntity.badRequest().body(Map.of(
                    ERROR, "INVALID_RUNTIME_CONFIG_REQUEST", MESSAGE, "expectedRevision and values are required")));
        }
        CompletableFuture<ResponseEntity<Object>> future;
        try {
            future = CompletableFuture.supplyAsync(() -> applyPatch(namespace, request), adminExecutor);
        } catch (RejectedExecutionException _) {
            return Mono.just(ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of(ERROR, "RUNTIME_CONFIG_BUSY",
                            MESSAGE, "Admin runtime-config is busy processing another change; retry shortly")));
        }
        return Mono.fromFuture(future);
    }

    private ResponseEntity<Object> applyPatch(String namespace, PatchRequest request) {
        try {
            RuntimeConfigSnapshot updated = service.update(request.expectedRevision(), namespace, request.values());
            return ResponseEntity.ok(new PatchResponse(updated.revision(), updated, Instant.now().toString(),
                    UUID.randomUUID().toString(), List.of()));
        } catch (UnknownRuntimeConfigNamespaceException _) {
            return unknownNamespace();
        } catch (RevisionMismatchException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of(ERROR, "RUNTIME_CONFIG_REVISION_CONFLICT",
                            MESSAGE, e.getMessage(), "currentRevision", e.getActual()));
        } catch (RuntimeConfigValidationException e) {
            return invalidValues(e.errors());
        } catch (RuntimeConfigApplyException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of(ERROR, "RUNTIME_CONFIG_APPLY_FAILED", MESSAGE, "Apply failed; not committed",
                            "detail", java.util.Objects.toString(e.getMessage(), "Unknown failure")));
        }
    }

    public record PatchRequest(Long expectedRevision, Map<String, Object> values) {
    }

    public record PatchResponse(long revision, RuntimeConfigSnapshot effectiveConfig, String appliedAt,
                                String changeId, List<String> warnings) {
    }
}
