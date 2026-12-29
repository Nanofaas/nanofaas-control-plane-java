package it.unimib.datai.nanofaas.modules.runtimeconfig;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AdminRuntimeConfigControllerTest {
    private final RuntimeConfigService service = mock(RuntimeConfigService.class);
    private final AdminRuntimeConfigController.PatchRequest patch =
            new AdminRuntimeConfigController.PatchRequest(0L, Map.of("rateMaxPerSecond", 10));

    @Test
    void rejectedSubmissionDoesNotReachService() {
        try (var executor = Executors.newSingleThreadExecutor()) {
            executor.shutdown();
            var response = new AdminRuntimeConfigController(service, executor)
                    .patch("control-plane", patch).block(Duration.ofSeconds(5));

            assertThat(response).isNotNull();
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(response.getBody()).isEqualTo(Map.of(
                    "error", "RUNTIME_CONFIG_BUSY",
                    "message", "Admin runtime-config is busy processing another change; retry shortly"));
            verifyNoInteractions(service);
        }
    }

    @Test
    void applyFailureIncludesDetailAndDistinctCode() {
        when(service.update(0, "control-plane", patch.values()))
                .thenThrow(new RuntimeConfigApplyException("prepare failed", null));
        try (var executor = Executors.newSingleThreadExecutor()) {
            var response = new AdminRuntimeConfigController(service, executor)
                    .patch("control-plane", patch).block(Duration.ofSeconds(5));

            assertThat(response).isNotNull();
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(response.getBody()).isEqualTo(Map.of(
                    "error", "RUNTIME_CONFIG_APPLY_FAILED",
                    "message", "Apply failed; not committed",
                    "detail", "prepare failed"));
        }
    }
}
