package it.unimib.datai.nanofaas.controlplane.api;

import it.unimib.datai.nanofaas.controlplane.registry.FunctionService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.util.concurrent.Callable;

import static it.unimib.datai.nanofaas.controlplane.api.FunctionController.notFound;

/** The CPU limit of a running function, changed without restarting its replicas. */
@RestController
@RequestMapping("/v1/functions/{name}/cpu")
@Validated
// ResponseEntity<Object> hides the response records from native AOT inference.
@RegisterReflectionForBinding({CpuResponse.class, CpuStatusResponse.class})
public class CpuController {
    private final FunctionService functionService;

    public CpuController(FunctionService functionService) {
        this.functionService = functionService;
    }

    @PutMapping
    public Mono<ResponseEntity<Object>> setCpu(
            @PathVariable @NotBlank(message = "Function name is required") String name,
            @Valid @RequestBody CpuRequest request) {
        return blocking(() -> functionService.setCpu(name, request.limit())
                .map(limit -> ResponseEntity.ok().<Object>body(new CpuResponse(name, limit)))
                .orElse(notFound()));
    }

    @GetMapping
    public Mono<ResponseEntity<Object>> getCpu(
            @PathVariable @NotBlank(message = "Function name is required") String name) {
        return blocking(() -> functionService.getCpuStatus(name)
                .map(status -> ResponseEntity.ok().<Object>body(new CpuStatusResponse(
                        name, status.limit(), status.replicas(), status.appliedReplicas())))
                .orElse(notFound()));
    }

    private static Mono<ResponseEntity<Object>> blocking(Callable<ResponseEntity<Object>> work) {
        return FunctionController.blocking(work)
                .onErrorResume(UnsupportedOperationException.class, ex -> Mono.just(
                        ResponseEntity.status(HttpStatus.NOT_IMPLEMENTED).body(
                                ApiErrorResponses.body("CPU_CONTROL_UNSUPPORTED", ex.getMessage()))));
    }
}
