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

/** The CPU and memory limits of a running function, changed without restarting its replicas. */
@RestController
@RequestMapping("/v1/functions/{name}/resources")
@Validated
// ResponseEntity<Object> hides the response records from native AOT inference.
@RegisterReflectionForBinding({ResourcesResponse.class, ResourcesStatusResponse.class})
public class ResourcesController {
    private final FunctionService functionService;

    public ResourcesController(FunctionService functionService) {
        this.functionService = functionService;
    }

    @PutMapping
    public Mono<ResponseEntity<Object>> setResources(
            @PathVariable @NotBlank(message = "Function name is required") String name,
            @Valid @RequestBody ResourcesRequest request) {
        return blocking(() -> functionService.setResources(name, request.limits())
                .map(limits -> ResponseEntity.ok().<Object>body(new ResourcesResponse(name, limits)))
                .orElse(notFound()));
    }

    @GetMapping
    public Mono<ResponseEntity<Object>> getResources(
            @PathVariable @NotBlank(message = "Function name is required") String name) {
        return blocking(() -> functionService.getResourceStatus(name)
                .map(status -> ResponseEntity.ok().<Object>body(new ResourcesStatusResponse(
                        name, status.limits(), status.replicas(), status.appliedReplicas())))
                .orElse(notFound()));
    }

    private static Mono<ResponseEntity<Object>> blocking(Callable<ResponseEntity<Object>> work) {
        return FunctionController.blocking(work)
                .onErrorResume(UnsupportedOperationException.class, ex -> Mono.just(
                        ResponseEntity.status(HttpStatus.NOT_IMPLEMENTED).body(
                                ApiErrorResponses.body("RESOURCE_CONTROL_UNSUPPORTED", ex.getMessage()))));
    }
}
