package it.unimib.datai.nanofaas.controlplane.api;

import it.unimib.datai.nanofaas.common.model.ResourceQuantity;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionRemovalPendingException;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionService;
import it.unimib.datai.nanofaas.controlplane.service.RateLimiter;
import it.unimib.datai.nanofaas.controlplaneapi.registry.ReplicaOwnershipException;
import it.unimib.datai.nanofaas.deploymentproviderapi.ResourceStatus;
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

@WebFluxTest(controllers = ResourcesController.class)
@Import({GlobalExceptionHandler.class, RateLimiter.class})
class FunctionControllerResourcesTest {
    private static final String RESOURCES = "/v1/functions/echo/resources";
    private static final ResourceQuantity LIMITS = new ResourceQuantity(new BigDecimal("1.5"), 512);
    private static final String BODY = "{\"limits\":{\"cpu\":1.5,\"memoryMiB\":512}}";

    @Autowired
    private WebTestClient webClient;

    @MockitoBean
    private FunctionService functionService;

    @Test
    void theLimitsAreChanged() {
        when(functionService.setResources("echo", LIMITS)).thenReturn(Optional.of(LIMITS));

        put(BODY).expectStatus().isOk().expectBody().json("{\"function\":\"echo\",\"limits\":{\"cpu\":1.5,\"memoryMiB\":512}}");

        verify(functionService).setResources("echo", LIMITS);
    }

    @Test
    void oneLimitIsEnoughAndTheAnswerHasBoth() {
        when(functionService.setResources("echo", new ResourceQuantity(null, 512))).thenReturn(Optional.of(LIMITS));
        when(functionService.setResources("echo", new ResourceQuantity(new BigDecimal("1.5"), null)))
                .thenReturn(Optional.of(LIMITS));

        put("{\"limits\":{\"memoryMiB\":512}}").expectStatus().isOk().expectBody()
                .json("{\"function\":\"echo\",\"limits\":{\"cpu\":1.5,\"memoryMiB\":512}}");
        put("{\"limits\":{\"cpu\":1.5}}").expectStatus().isOk().expectBody()
                .json("{\"function\":\"echo\",\"limits\":{\"cpu\":1.5,\"memoryMiB\":512}}");
    }

    @Test
    void theCpuAloneHasNoRouteOfItsOwn() {
        webClient.get().uri("/v1/functions/echo/cpu").exchange().expectStatus().isNotFound();
    }

    @Test
    void theStatusTellsTheRequestedLimitsFromTheAppliedOnes() {
        when(functionService.getResourceStatus("echo")).thenReturn(Optional.of(new ResourceStatus(LIMITS, 3, 2)));

        webClient.get().uri(RESOURCES).exchange().expectStatus().isOk().expectBody()
                .json("{\"function\":\"echo\",\"limits\":{\"cpu\":1.5,\"memoryMiB\":512},\"replicas\":3,\"appliedReplicas\":2}");
    }

    @Test
    void anUnknownFunctionIsNotFound() {
        when(functionService.setResources("echo", LIMITS)).thenReturn(Optional.empty());
        when(functionService.getResourceStatus("echo")).thenReturn(Optional.empty());

        expectError(put(BODY), 404, "FUNCTION_NOT_FOUND");
        expectError(webClient.get().uri(RESOURCES).exchange(), 404, "FUNCTION_NOT_FOUND");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{}", "{\"limits\":null}", "{\"limits\":{\"cpu\":\"fast\"}}", "{\"limits\":{\"cpu\":-1}}",
            "{\"limits\":{\"memoryMiB\":0}}", "{\"limits\":{\"disk\":1}}",
            "{\"limits\":{\"cpu\":1},\"requests\":{\"cpu\":1}}", "{\"limit\":1.5}"})
    void aBodyWithoutValidLimitsNeverReachesTheService(String body) {
        put(body).expectStatus().isBadRequest();

        verifyNoInteractions(functionService);
    }

    static Stream<Arguments> refusals() {
        return Stream.of(
                Arguments.of(new IllegalArgumentException("no limit declared"), 400, "BAD_REQUEST"),
                Arguments.of(new ReplicaOwnershipException("echo"), 409, "REPLICA_CONTROL_OWNED"),
                Arguments.of(new FunctionRemovalPendingException("echo", List.of("deployment/fn-echo")),
                        409, "FUNCTION_REMOVAL_PENDING"),
                Arguments.of(new UnsupportedOperationException("containerd"), 501, "RESOURCE_CONTROL_UNSUPPORTED"),
                Arguments.of(new IllegalStateException("runtime down"), 503, "SERVICE_UNAVAILABLE"));
    }

    @ParameterizedTest
    @MethodSource("refusals")
    void everyRefusalHasItsOwnStatus(RuntimeException refusal, int status, String code) {
        when(functionService.setResources("echo", LIMITS)).thenThrow(refusal);
        when(functionService.getResourceStatus("echo")).thenThrow(refusal);

        expectError(put(BODY), status, code);
        expectError(webClient.get().uri(RESOURCES).exchange(), status, code);
    }

    private WebTestClient.ResponseSpec put(String body) {
        return webClient.put().uri(RESOURCES).contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange();
    }

    private static void expectError(WebTestClient.ResponseSpec response, int status, String code) {
        response.expectStatus().isEqualTo(status).expectBody().jsonPath("$.error").isEqualTo(code)
                .jsonPath("$.message").isNotEmpty();
    }
}
