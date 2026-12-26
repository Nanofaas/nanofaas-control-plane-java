package it.unimib.datai.nanofaas.controlplane.api;

import it.unimib.datai.nanofaas.controlplane.registry.FunctionRemovalPendingException;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionService;
import it.unimib.datai.nanofaas.controlplane.service.RateLimiter;
import it.unimib.datai.nanofaas.controlplaneapi.registry.ReplicaOwnershipException;
import it.unimib.datai.nanofaas.deploymentproviderapi.CpuStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webflux.test.autoconfigure.WebFluxTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@WebFluxTest(controllers = CpuController.class)
@Import({GlobalExceptionHandler.class, RateLimiter.class})
class FunctionControllerCpuTest {
    private static final String CPU = "/v1/functions/echo/cpu";
    private static final BigDecimal LIMIT = new BigDecimal("1.5");

    @Autowired
    private WebTestClient webClient;

    @MockitoBean
    private FunctionService functionService;

    @Test
    void theLimitIsChanged() {
        when(functionService.setCpu("echo", LIMIT)).thenReturn(Optional.of(LIMIT));

        put("{\"limit\":1.5}").expectStatus().isOk().expectBody().json("{\"function\":\"echo\",\"limit\":1.5}");

        verify(functionService).setCpu("echo", LIMIT);
    }

    @Test
    void theStatusTellsTheRequestedLimitFromTheAppliedOne() {
        when(functionService.getCpuStatus("echo")).thenReturn(Optional.of(new CpuStatus(LIMIT, 3, 2)));

        webClient.get().uri(CPU).exchange().expectStatus().isOk().expectBody()
                .json("{\"function\":\"echo\",\"limit\":1.5,\"replicas\":3,\"appliedReplicas\":2}");
    }

    @Test
    void anUnknownFunctionIsNotFound() {
        when(functionService.setCpu("echo", LIMIT)).thenReturn(Optional.empty());
        when(functionService.getCpuStatus("echo")).thenReturn(Optional.empty());

        expectError(put("{\"limit\":1.5}"), 404, "FUNCTION_NOT_FOUND");
        expectError(webClient.get().uri(CPU).exchange(), 404, "FUNCTION_NOT_FOUND");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"limit\":null}", "{\"limit\":\"fast\"}", "{\"limit\":1,\"request\":1}", ""})
    void aBodyWithoutALimitNeverReachesTheService(String body) {
        put(body).expectStatus().isBadRequest();

        verifyNoInteractions(functionService);
    }

    static Stream<Arguments> refusals() {
        return Stream.of(
                Arguments.of(new IllegalArgumentException("no limit declared"), 400, "BAD_REQUEST"),
                Arguments.of(new ReplicaOwnershipException("echo"), 409, "REPLICA_CONTROL_OWNED"),
                Arguments.of(new FunctionRemovalPendingException("echo", List.of("deployment/fn-echo")),
                        409, "FUNCTION_REMOVAL_PENDING"),
                Arguments.of(new UnsupportedOperationException("containerd"), 501, "CPU_CONTROL_UNSUPPORTED"),
                Arguments.of(new IllegalStateException("runtime down"), 503, "SERVICE_UNAVAILABLE"));
    }

    @ParameterizedTest
    @MethodSource("refusals")
    void everyRefusalHasItsOwnStatus(RuntimeException refusal, int status, String code) {
        when(functionService.setCpu("echo", LIMIT)).thenThrow(refusal);
        when(functionService.getCpuStatus("echo")).thenThrow(refusal);

        expectError(put("{\"limit\":1.5}"), status, code);
        expectError(webClient.get().uri(CPU).exchange(), status, code);
    }

    private WebTestClient.ResponseSpec put(String body) {
        return webClient.put().uri(CPU).contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange();
    }

    private static void expectError(WebTestClient.ResponseSpec response, int status, String code) {
        response.expectStatus().isEqualTo(status).expectBody().jsonPath("$.error").isEqualTo(code)
                .jsonPath("$.message").isNotEmpty();
    }
}
