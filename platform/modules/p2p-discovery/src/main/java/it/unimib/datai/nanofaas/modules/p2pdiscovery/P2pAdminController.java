package it.unimib.datai.nanofaas.modules.p2pdiscovery;

import it.unimib.datai.nanofaas.httpapi.P2pAdminRoutes;
import org.springframework.http.ResponseEntity;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Always registered (see {@link P2pAdminGate}); answers only when nanofaas.p2p.enabled and nanofaas.p2p.admin.enabled are true. */
@RestController
public class P2pAdminController implements P2pAdminRoutes<P2pAdminController.PeerView, NodeInformationExchange.RemoteInformation, NodeInformation> {
    private static final String ERROR_KEY = "error";
    private static final String STATE = "state";

    private final PeerTable table;
    private final P2pSettings settings;
    private final P2pService service;

    public P2pAdminController(PeerTable table, P2pSettings settings, P2pService service) {
        this.service = service;
        this.table = table;
        this.settings = settings;
    }

    public record PeerView(String id, String address, String mode, Double rttMs, List<Double> coord,
                           boolean active, String reason) {}

    @Override
    public ResponseEntity<Map<String, String>> state() {
        return ResponseEntity.ok(Map.of(STATE, service.state().name()));
    }

    @Override
    public Mono<ResponseEntity<Object>> putState(Map<String, Object> body) {
        P2pService.State target;
        try {
            if (body.size() != 1 || !(body.get(STATE) instanceof String value)) {
                throw new IllegalArgumentException();
            }
            target = P2pService.State.valueOf(value);
            if (target == P2pService.State.DISABLED) throw new IllegalArgumentException();
        } catch (IllegalArgumentException _) {
            return Mono.just(ResponseEntity.badRequest().body(Map.of(ERROR_KEY, "state must be ACTIVE, ISOLATED or LEFT")));
        }
        return Mono.fromCallable(() -> ResponseEntity.ok((Object) Map.of(STATE, service.setState(target).name())))
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(IllegalStateException.class, e -> Mono.just(ResponseEntity.status(409)
                        .body(Map.of(ERROR_KEY, e.getMessage()))));
    }

    @Override
    public ResponseEntity<List<PeerView>> peers() {
        return ResponseEntity.ok(table.snapshot().stream()
                .map(p -> new PeerView(p.id(), p.address(), p.mode().name(), p.rttMs(), p.coord(), p.active(), p.reason()))
                .toList());
    }

    @Override
    public ResponseEntity<NodeInformation> information() {
        return ResponseEntity.ok(service.localInformation());
    }

    @Override
    public ResponseEntity<NodeInformationExchange.RemoteInformation> peerInformation(String id) {
        return service.peerInformation(id).map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.notFound().build());
    }

    @Override
    public ResponseEntity<Object> putPeer(String id, Map<String, Object> body) {
        PeerMode mode;
        try {
            mode = PeerMode.valueOf(String.valueOf(body.get("mode")));
        } catch (IllegalArgumentException _) {
            return ResponseEntity.badRequest().body(Map.of(ERROR_KEY, "mode must be one of AUTO, FORCE_ACTIVE, EXCLUDED"));
        }
        table.setApiMode(id, mode == PeerMode.AUTO ? null : mode);
        service.requestPersist();
        return ResponseEntity.ok(Map.of("id", id, "mode", mode.name()));
    }

    @Override
    public ResponseEntity<Map<String, Object>> config() {
        return ResponseEntity.ok(view());
    }

    @Override
    public ResponseEntity<Object> patchConfig(Map<String, Object> body) {
        try {
            settings.patch(body);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of(ERROR_KEY, e.getMessage()));
        }
        table.recompute();
        service.informationSettingsChanged();
        service.requestPersist();
        return ResponseEntity.ok(view());
    }

    @Override
    public ResponseEntity<Object> deleteOverrides() {
        settings.clearOverrides();
        table.loadApiModes(Map.of());
        service.informationSettingsChanged();
        service.requestPersist();
        return ResponseEntity.ok(view());
    }

    private Map<String, Object> view() {
        NeighborSelector.Settings e = settings.effective();
        Map<String, Object> effective = new HashMap<>();
        effective.put("maxNeighbors", e.maxNeighbors());
        effective.put("maxLatencyMs", e.maxLatencyMs());
        P2pSettings.Sharing sharing = settings.sharing();
        effective.put("shareFunctions", sharing.functions());
        effective.put("shareImages", sharing.images());
        effective.put("shareResources", sharing.resources());
        return Map.of("effective", effective, "overrides", settings.overrides());
    }
}
