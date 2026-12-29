package it.unimib.datai.nanofaas.httpapi;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;
import java.util.Map;

@RequestMapping("/v1/admin/runtime-config")
public interface AdminRuntimeConfigRoutes<Snapshot, Patch> {
    @GetMapping
    Snapshot get();

    @GetMapping("/{namespace}")
    ResponseEntity<Object> getNamespace(@PathVariable("namespace") String namespace);

    @PostMapping("/{namespace}/validate")
    ResponseEntity<Object> validate(@PathVariable("namespace") String namespace, @RequestBody Map<String, Object> values);

    @PatchMapping("/{namespace}")
    Mono<ResponseEntity<Object>> patch(@PathVariable("namespace") String namespace, @RequestBody Patch request);
}
