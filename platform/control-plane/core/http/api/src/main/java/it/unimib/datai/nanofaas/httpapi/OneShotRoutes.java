package it.unimib.datai.nanofaas.httpapi;

import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import java.util.Map;

@RequestMapping("/v1/admin/offload/one-shot")
public interface OneShotRoutes<Snapshot, Profile, Activation> {
    @PutMapping(value = "/config", consumes = "application/json")
    Mono<Snapshot> configure(
            @RequestHeader("If-Match") long revision, @RequestBody Flux<DataBuffer> body);

    @PutMapping(value = "/profiles/{id}", consumes = "application/json")
    Mono<Profile> profile(
            @PathVariable("id") String id,
            @RequestHeader("If-Match") long revision,
            @RequestHeader("X-Content-SHA256") String hash,
            @RequestBody Flux<DataBuffer> body);

    @PostMapping("/drain-and-release")
    Mono<Boolean> release();

    @GetMapping("/status")
    Mono<Map<String, Object>> status();

    @GetMapping("/epochs/{epoch}/events")
    Map<String, Object> events(
            @PathVariable("epoch") long epoch,
            @RequestParam(value = "after", defaultValue = "0") long after,
            @RequestParam(value = "limit", defaultValue = "100") int limit);

    @PutMapping(value = "/clock-health", consumes = "application/json")
    Mono<Map<String, Object>> clock(@RequestBody Flux<DataBuffer> body);

    @PostMapping(value = "/epochs/{epoch}/prepare", consumes = "application/json")
    Mono<Activation> prepare(
            @PathVariable("epoch") long epoch, @RequestBody Flux<DataBuffer> body);

    @PostMapping(
            value = "/sessions/{sessionId}/epochs/{epoch}/prepare",
            consumes = "application/json")
    Mono<Activation> prepareLogical(
            @PathVariable("sessionId") String sessionId,
            @PathVariable("epoch") long epoch,
            @RequestBody Flux<DataBuffer> body);

    @PostMapping("/sessions/{sessionId}/epochs/{epoch}/activate")
    Mono<Activation> activate(
            @PathVariable("sessionId") String sessionId, @PathVariable("epoch") long epoch);

    @PostMapping(value = "/sessions/{sessionId}/start", consumes = "application/json")
    Mono<Map<String, Object>> startSession(
            @PathVariable("sessionId") String sessionId, @RequestBody Flux<DataBuffer> body);
}
