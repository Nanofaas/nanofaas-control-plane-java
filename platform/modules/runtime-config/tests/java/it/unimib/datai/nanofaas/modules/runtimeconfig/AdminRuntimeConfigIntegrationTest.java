package it.unimib.datai.nanofaas.modules.runtimeconfig;

import it.unimib.datai.nanofaas.controlplane.ControlPlaneApplication;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.test.web.reactive.server.WebTestClient;

@SpringBootTest(classes = ControlPlaneApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "nanofaas.admin.runtime-config.enabled=true",
                "sync-queue.enabled=false"
        })
@AutoConfigureWebTestClient
class AdminRuntimeConfigIntegrationTest {

    @Autowired
    private WebTestClient webTestClient;

    @Autowired
    private RuntimeConfigService configService;

    @Test
    void exposesNamespacedSnapshotAndPatch() {
        webTestClient.get().uri("/v1/admin/runtime-config")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.revision").isNumber()
                .jsonPath("$.namespaces.control-plane.rateMaxPerSecond").isNumber();

        long revision = configService.getSnapshot().revision();
        webTestClient.patch().uri("/v1/admin/runtime-config/control-plane")
                .bodyValue("{\"expectedRevision\":%d,\"values\":{\"rateMaxPerSecond\":777}}".formatted(revision))
                .header("Content-Type", "application/json")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.revision").isEqualTo(revision + 1)
                .jsonPath("$.effectiveConfig.namespaces.control-plane.rateMaxPerSecond").isEqualTo(777);
    }

    @Test
    void validatesAndRejectsUnknownNamespace() {
        webTestClient.post().uri("/v1/admin/runtime-config/control-plane/validate")
                .bodyValue("{\"rateMaxPerSecond\":0}")
                .header("Content-Type", "application/json")
                .exchange()
                .expectStatus().isEqualTo(422)
                .expectBody()
                .jsonPath("$.error").isEqualTo("RUNTIME_CONFIG_VALIDATION_FAILED")
                .jsonPath("$.message").isEqualTo("Runtime configuration validation failed")
                .jsonPath("$.errors").isArray();

        webTestClient.get().uri("/v1/admin/runtime-config/missing")
                .exchange()
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.error").isEqualTo("RUNTIME_CONFIG_NAMESPACE_NOT_FOUND")
                .jsonPath("$.message").isEqualTo("Runtime configuration namespace not found");
    }

    @Test
    void distinguishesInvalidRequestsFromConflicts() {
        for (String invalid : java.util.List.of("{}", "{")) {
            patch(invalid).expectStatus().isBadRequest().expectBody()
                    .jsonPath("$.error").isEqualTo("INVALID_RUNTIME_CONFIG_REQUEST")
                    .jsonPath("$.message").isNotEmpty();
        }
        long current = configService.getSnapshot().revision();
        patch("{\"expectedRevision\":%d,\"values\":{}}".formatted(current + 1))
                .expectStatus().isEqualTo(409).expectBody()
                .jsonPath("$.error").isEqualTo("RUNTIME_CONFIG_REVISION_CONFLICT")
                .jsonPath("$.message").isNotEmpty()
                .jsonPath("$.currentRevision").isEqualTo(current);
    }

    private WebTestClient.ResponseSpec patch(String body) {
        return webTestClient.patch().uri("/v1/admin/runtime-config/control-plane")
                .header("Content-Type", "application/json").bodyValue(body).exchange();
    }
}
