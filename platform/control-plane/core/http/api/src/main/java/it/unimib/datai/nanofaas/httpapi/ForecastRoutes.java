package it.unimib.datai.nanofaas.httpapi;

import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@RequestMapping("/v1/admin/forecasting/trace")
public interface ForecastRoutes<Summary> {
    @GetMapping
    Summary get();

    @PutMapping(consumes = "application/json")
    Mono<ResponseEntity<Summary>> replace(
            @RequestHeader("If-Match") long expected,
            @RequestBody Flux<DataBuffer> body);
}
