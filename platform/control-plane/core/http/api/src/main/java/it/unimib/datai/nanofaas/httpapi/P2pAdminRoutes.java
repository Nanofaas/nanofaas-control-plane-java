package it.unimib.datai.nanofaas.httpapi;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;
import java.util.List;
import java.util.Map;

@RequestMapping(P2pAdminRoutes.PREFIX)
public interface P2pAdminRoutes<Peer, Remote, Local> {
    String PREFIX = "/v1/admin/p2p";

    @GetMapping("/state")
    ResponseEntity<Map<String, String>> state();

    @PutMapping("/state")
    Mono<ResponseEntity<Object>> putState(@RequestBody Map<String, Object> body);

    @GetMapping("/peers")
    ResponseEntity<List<Peer>> peers();

    @GetMapping("/information")
    ResponseEntity<Local> information();

    @GetMapping("/peers/{id}/information")
    ResponseEntity<Remote> peerInformation(@PathVariable("id") String id);

    @PutMapping("/peers/{id}")
    ResponseEntity<Object> putPeer(@PathVariable("id") String id, @RequestBody Map<String, Object> body);

    @GetMapping("/config")
    ResponseEntity<Map<String, Object>> config();

    @PatchMapping("/config")
    ResponseEntity<Object> patchConfig(@RequestBody Map<String, Object> body);

    @DeleteMapping("/overrides")
    ResponseEntity<Object> deleteOverrides();
}
