package it.unimib.datai.nanofaas.controlplane.api;

import it.unimib.datai.nanofaas.common.model.ExecutionStatus;
import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.common.model.InvocationResponse;
import it.unimib.datai.nanofaas.common.model.InvocationResult;
import it.unimib.datai.nanofaas.controlplaneapi.capacity.InvocationQuotaExceededException;
import it.unimib.datai.nanofaas.controlplaneapi.capacity.QueueFullException;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionNotFoundException;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionService;
import it.unimib.datai.nanofaas.controlplane.service.AsyncQueueUnavailableException;
import it.unimib.datai.nanofaas.controlplaneapi.routing.RemoteInvocationException;
import it.unimib.datai.nanofaas.controlplane.service.IdempotencyBudgetExhaustedException;
import it.unimib.datai.nanofaas.controlplane.service.IdempotencyKeyBusyException;
import it.unimib.datai.nanofaas.controlplane.service.InvocationService;
import it.unimib.datai.nanofaas.controlplane.service.OutcomeGoneException;
import it.unimib.datai.nanofaas.controlplane.service.SyncInvocation;
import it.unimib.datai.nanofaas.controlplane.service.RateLimiter;
import it.unimib.datai.nanofaas.controlplaneapi.service.AdmissionRejectedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webflux.test.autoconfigure.WebFluxTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@WebFluxTest(controllers = {InvocationController.class, FunctionController.class})
@Import({GlobalExceptionHandler.class, RateLimiter.class})
class InvocationControllerTest {

    @ParameterizedTest
    @CsvSource({"429,RUNTIME_HANDLER_SATURATED", "503,RUNTIME_STOPPING", "504,EXTERNAL_TIMEOUT", "502,EXTERNAL_ERROR"})
    void platformFailuresUseHttpErrorWithoutFunctionMarker(int status, String code) {
        var response = new InvocationResponse("platform-error", "error", null,
                new it.unimib.datai.nanofaas.common.model.ErrorInfo(code, "busy"), status, Map.of("Retry-After", "1"), null);
        when(invocationService.invokeSyncReactive(eq("echo"), any(), eq(null), eq(null), eq(null), any()))
                .thenReturn(Mono.just(SyncInvocation.local(response)));
        webClient.post().uri("/v1/functions/echo:invoke").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new InvocationRequest("p", Map.of())).exchange().expectStatus().isEqualTo(status)
                .expectHeader().doesNotExist("X-NanoFaaS-Function-Status")
                .expectHeader().valueEquals("Retry-After", "1")
                .expectBody().jsonPath("$.error.code").isEqualTo(code);
    }

    @Test
    void terminalExecutionTimeoutKeepsItsExistingHttpContract() {
        var response=new InvocationResponse("terminal-timeout","timeout",null,null);
        when(invocationService.invokeSyncReactive(eq("echo"),any(),eq(null),eq(null),eq(null),any()))
                .thenReturn(Mono.just(new SyncInvocation(response,null,"edge")));
        webClient.post().uri("/v1/functions/echo:invoke").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new InvocationRequest("p",Map.of())).exchange().expectStatus().isOk()
                .expectHeader().doesNotExist("X-NanoFaaS-Function-Status").expectBody().jsonPath("$.status").isEqualTo("timeout");
    }

    @Test
    void functionDecided408KeepsItsStatusMarker() {
        var response=new InvocationResponse("function-timeout","success","function output",null,408,Map.of(),null);
        when(invocationService.invokeSyncReactive(eq("echo"),any(),eq(null),eq(null),eq(null),any()))
                .thenReturn(Mono.just(SyncInvocation.local(response)));
        webClient.post().uri("/v1/functions/echo:invoke").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new InvocationRequest("p",Map.of())).exchange().expectStatus().isEqualTo(408)
                .expectHeader().valueEquals("X-NanoFaaS-Function-Status","true")
                .expectBody().jsonPath("$.output").isEqualTo("function output");
    }

    @Autowired
    private WebTestClient webClient;

    @MockitoBean
    private InvocationService invocationService;

    @MockitoBean
    private FunctionService functionService;

    @Test
    void invokeSyncSuccessReturnsExecutionHeaderAndBody() {
        InvocationRequest request = new InvocationRequest("payload", Map.of());
        InvocationResponse response = new InvocationResponse("exec-1", "success", "out", null);
        when(invocationService.invokeSyncReactive(eq("echo"), any(), eq(null), eq(null), eq(null), any()))
                .thenReturn(Mono.just(SyncInvocation.local(response)));

        webClient.post()
                .uri("/v1/functions/echo:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("X-Execution-Id", "exec-1")
                .expectBody()
                .jsonPath("$.executionId").isEqualTo("exec-1")
                .jsonPath("$.status").isEqualTo("success")
                .jsonPath("$.output").isEqualTo("out");
    }

    @Test
    void invokeSyncCapturesCallerHeadersIntoRequest() {
        InvocationResponse response = new InvocationResponse("exec-hdr", "success", "out", null);
        when(invocationService.invokeSyncReactive(eq("echo"), any(), eq("k-1"), eq("t-1"), eq(null), any()))
                .thenReturn(Mono.just(SyncInvocation.local(response)));

        webClient.post()
                .uri("/v1/functions/echo:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer x")
                .header("Connection", "keep-alive")
                .header("X-Trace-Id", "t-1")
                .header("Idempotency-Key", "k-1")
                .bodyValue(new InvocationRequest("payload", Map.of()))
                .exchange()
                .expectStatus().isOk();

        ArgumentCaptor<InvocationRequest> captor = ArgumentCaptor.forClass(InvocationRequest.class);
        verify(invocationService).invokeSyncReactive(eq("echo"), captor.capture(), eq("k-1"), eq("t-1"), eq(null), any());
        Map<String, String> capturedHeaders = captor.getValue().headers();
        assertThat(capturedHeaders)
                .containsEntry("authorization", "Bearer x")
                .doesNotContainKeys("connection", "x-trace-id", "idempotency-key");
    }

    @Test
    void invokeSyncConnectionNominatedHeadersAreStrippedFromCallerHeaders() {
        InvocationResponse response = new InvocationResponse("exec-hdr", "success", "out", null);
        when(invocationService.invokeSyncReactive(eq("echo"), any(), eq(null), eq(null), eq(null), any()))
                .thenReturn(Mono.just(SyncInvocation.local(response)));

        webClient.post()
                .uri("/v1/functions/echo:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer x")
                .header("Connection", "X-Hop-Data")
                .header("X-Hop-Data", "secret")
                .bodyValue(new InvocationRequest("payload", Map.of()))
                .exchange()
                .expectStatus().isOk();

        // RFC 9110: Connection nominates X-Hop-Data as hop-by-hop. It concerns only the
        // caller's connection, so it must not reach the handler (nor, later, the offload
        // gateway, which only ever sees this map).
        ArgumentCaptor<InvocationRequest> captor = ArgumentCaptor.forClass(InvocationRequest.class);
        verify(invocationService).invokeSyncReactive(eq("echo"), captor.capture(), eq(null), eq(null), eq(null), any());
        Map<String, String> capturedHeaders = captor.getValue().headers();
        assertThat(capturedHeaders)
                .containsEntry("authorization", "Bearer x")
                .doesNotContainKeys("connection", "x-hop-data");
    }

    @Test
    void invokeSyncEveryConnectionHeaderIsConsultedNotJustTheFirst() {
        InvocationResponse response = new InvocationResponse("exec-hdr2", "success", "out", null);
        when(invocationService.invokeSyncReactive(eq("echo"), any(), eq(null), eq(null), eq(null), any()))
                .thenReturn(Mono.just(SyncInvocation.local(response)));

        // RFC 9110 allows the field to be sent more than once; the nominations are the union.
        // Reading only the first left the rest crossing to the handler and, through an offload
        // hop, to a remote plane — a hole in the very mechanism that strips them.
        webClient.post()
                .uri("/v1/functions/echo:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Connection", "X-First-Hop")
                .header("Connection", "X-Second-Hop")
                .header("X-First-Hop", "one")
                .header("X-Second-Hop", "two")
                .header("X-Tenant", "acme")
                .bodyValue(new InvocationRequest("payload", Map.of()))
                .exchange()
                .expectStatus().isOk();

        ArgumentCaptor<InvocationRequest> captor = ArgumentCaptor.forClass(InvocationRequest.class);
        verify(invocationService).invokeSyncReactive(eq("echo"), captor.capture(), eq(null), eq(null), eq(null), any());
        assertThat(captor.getValue().headers())
                .containsEntry("x-tenant", "acme")
                .doesNotContainKeys("connection", "x-first-hop", "x-second-hop");
    }

    @Test
    void invokeSyncCallerCannotForgeHeadersViaBody() {
        InvocationResponse response = new InvocationResponse("exec-forge", "success", "out", null);
        when(invocationService.invokeSyncReactive(eq("echo"), any(), eq(null), eq(null), eq(null), any()))
                .thenReturn(Mono.just(SyncInvocation.local(response)));

        webClient.post()
                .uri("/v1/functions/echo:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new InvocationRequest(Map.of(), Map.of(), Map.of("authorization", "forged")))
                .exchange()
                .expectStatus().isOk();

        ArgumentCaptor<InvocationRequest> captor = ArgumentCaptor.forClass(InvocationRequest.class);
        verify(invocationService).invokeSyncReactive(eq("echo"), captor.capture(), eq(null), eq(null), eq(null), any());
        assertThat(captor.getValue().headers()).doesNotContainKey("authorization");
    }

    @Test
    void invokeSyncSyncQueueRejectedFromMonoMapsTo429WithHeaders() {
        InvocationRequest request = new InvocationRequest("payload", Map.of());
        when(invocationService.invokeSyncReactive(eq("echo"), any(), eq(null), eq(null), eq(null), any()))
                .thenReturn(Mono.error(new AdmissionRejectedException(AdmissionRejectedException.Pressure.WAIT,
                        Map.of("Retry-After", "7", "X-Queue-Reject-Reason", "est_wait"))));

        webClient.post()
                .uri("/v1/functions/echo:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isEqualTo(429)
                .expectHeader().valueEquals("Retry-After", "7")
                .expectHeader().valueEquals("X-Queue-Reject-Reason", "est_wait");
    }

    @Test
    void invokeSyncSyncQueueRejectedThrownSynchronouslyMapsTo429WithHeaders() {
        InvocationRequest request = new InvocationRequest("payload", Map.of());
        when(invocationService.invokeSyncReactive(eq("echo"), any(), eq(null), eq(null), eq(null), any()))
                .thenThrow(new AdmissionRejectedException(AdmissionRejectedException.Pressure.CAPACITY,
                        Map.of("Retry-After", "3", "X-Queue-Reject-Reason", "depth")));

        webClient.post()
                .uri("/v1/functions/echo:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isEqualTo(429)
                .expectHeader().valueEquals("Retry-After", "3")
                .expectHeader().valueEquals("X-Queue-Reject-Reason", "depth");
    }

    @Test
    void invokeSyncQueueFullReturns429() {
        InvocationRequest request = new InvocationRequest("payload", Map.of());
        when(invocationService.invokeSyncReactive(eq("echo"), any(), eq(null), eq(null), eq(null), any()))
                .thenThrow(new QueueFullException());

        webClient.post()
                .uri("/v1/functions/echo:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isEqualTo(429);
    }

    @Test
    void invokeSyncQueueFullFromReactiveCoordinatorReturns429() {
        InvocationRequest request = new InvocationRequest("payload", Map.of());
        when(invocationService.invokeSyncReactive(eq("echo"), any(), eq(null), eq(null), eq(null), any()))
                .thenReturn(Mono.error(new QueueFullException()));

        webClient.post()
                .uri("/v1/functions/echo:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isEqualTo(429);
    }

    @ParameterizedTest
    @CsvSource({
            "EXECUTION,execution",
            "INPUT,input",
            "WAITER,waiter"
    })
    void invokeSyncQuotaRefusalPrecedesGenericQueueMapping(
            InvocationQuotaExceededException.Resource resource, String wireResource) {
        when(invocationService.invokeSyncReactive(eq("echo"), any(), eq(null), eq(null), eq(null), any()))
                .thenReturn(Mono.error(new InvocationQuotaExceededException(resource)));

        webClient.post()
                .uri("/v1/functions/echo:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new InvocationRequest("payload", Map.of()))
                .exchange()
                .expectStatus().isEqualTo(429)
                .expectHeader().valueEquals("Retry-After", "1")
                .expectBody()
                .jsonPath("$.error").isEqualTo("INVOCATION_QUOTA_EXCEEDED")
                .jsonPath("$.message").isEqualTo("Invocation " + wireResource + " quota exhausted")
                .jsonPath("$.resource").isEqualTo(wireResource);
    }


    @Test
    void invokeSyncFunctionDecidedStatusCodeUsedAsRealHttpStatus() {
        InvocationRequest request = new InvocationRequest("payload", Map.of());
        InvocationResponse response = new InvocationResponse("ex-1", "success", "out", null, 404,
                Map.of("Location", "/x"), null);
        when(invocationService.invokeSyncReactive(eq("echo"), any(), eq(null), eq(null), eq(null), any()))
                .thenReturn(Mono.just(SyncInvocation.local(response)));

        webClient.post()
                .uri("/v1/functions/echo:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isEqualTo(404)
                .expectHeader().valueEquals("Location", "/x")
                .expectHeader().valueEquals("X-NanoFaaS-Function-Status", "true")
                .expectHeader().valueEquals("X-Execution-Id", "ex-1");
    }

    @Test
    void invokeSyncFunctionDecidedEncodingIsExposedOnEnvelopeResponse() {
        InvocationRequest request = new InvocationRequest("payload", Map.of());
        InvocationResponse response = new InvocationResponse("ex-encoding", "success", "AAEC", null, 200,
                Map.of("Content-Type", "application/octet-stream"), "base64");
        when(invocationService.invokeSyncReactive(eq("echo"), any(), eq(null), eq(null), eq(null), any()))
                .thenReturn(Mono.just(SyncInvocation.local(response)));

        webClient.post()
                .uri("/v1/functions/echo:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("X-NanoFaaS-Function-Status", "true")
                .expectHeader().valueEquals("X-NanoFaaS-Encoding", "base64")
                .expectBody()
                .jsonPath("$.encoding").isEqualTo("base64");
    }

    @Test
    void invokeSyncCopiesAllowedHeaderButExcludesContentTypeFromRealResponse() {
        // Content-Type and Location arrive together so a regression that short-circuits the
        // whole header-copy loop when Content-Type is present (copying nothing) cannot pass
        // this test the way it could if the two headers were asserted in isolation. Location
        // being a REAL header also fails against a full revert of Task 10 (pre-Task-10 code
        // never copies any handler-supplied header onto the response).
        InvocationRequest request = new InvocationRequest("payload", Map.of());
        InvocationResponse response = new InvocationResponse("ex-2", "success", "out", null, 200,
                Map.of("Content-Type", "application/pdf", "Location", "/x"), null);
        when(invocationService.invokeSyncReactive(eq("echo"), any(), eq(null), eq(null), eq(null), any()))
                .thenReturn(Mono.just(SyncInvocation.local(response)));

        webClient.post()
                .uri("/v1/functions/echo:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().contentType(MediaType.APPLICATION_JSON)
                .expectHeader().valueEquals("Location", "/x")
                .expectBody()
                .jsonPath("$.headers['Content-Type']").isEqualTo("application/pdf");
    }

    @Test
    void invokeSyncNoStatusCodeDefaultsTo200AsToday() {
        InvocationRequest request = new InvocationRequest("payload", Map.of());
        InvocationResponse response = new InvocationResponse("ex-3", "success", "out", null, null, null, "base64");
        when(invocationService.invokeSyncReactive(eq("echo"), any(), eq(null), eq(null), eq(null), any()))
                .thenReturn(Mono.just(SyncInvocation.local(response)));

        webClient.post()
                .uri("/v1/functions/echo:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().doesNotExist("X-NanoFaaS-Function-Status")
                .expectHeader().doesNotExist("X-NanoFaaS-Encoding");
    }

    @Test
    void invokeSyncOutOfRangeStatusCodeTreatedAsPlatformDefaultNot200Lie() {
        // Defense-in-depth: statusCode is already validated upstream (ExternalDispatcher via
        // ResponseHeaderPolicy.isStatusCodeValid), so this should never happen in practice.
        // If it ever did, the out-of-range value must not reach ResponseEntity.status(int) as
        // a real status. A co-present allowed header (Location) is asserted too: the header
        // copy loop is unconditional (runs regardless of functionDecided), so seeing it land
        // as a real header also fails against a full revert of Task 10, where no
        // handler-supplied header is ever copied at all — a bare "falls back to 200" assertion
        // would pass identically pre- and post-Task-10 and prove nothing happened.
        InvocationRequest request = new InvocationRequest("payload", Map.of());
        InvocationResponse response = new InvocationResponse("ex-4", "success", "out", null, 999,
                Map.of("Location", "/x"), null);
        when(invocationService.invokeSyncReactive(eq("echo"), any(), eq(null), eq(null), eq(null), any()))
                .thenReturn(Mono.just(SyncInvocation.local(response)));

        webClient.post()
                .uri("/v1/functions/echo:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().doesNotExist("X-NanoFaaS-Function-Status")
                .expectHeader().valueEquals("Location", "/x");
    }

    @Test
    void invokeSyncOffloadedAddsOffloadedHeader() {
        InvocationRequest request = new InvocationRequest("payload", Map.of());
        InvocationResponse response = new InvocationResponse("exec-off", "success", "out", null);
        when(invocationService.invokeSyncReactive(eq("echo"), any(), eq(null), eq(null), eq(null), any()))
                .thenReturn(Mono.just(new SyncInvocation(response, "http://cloud:8080")));

        webClient.post()
                .uri("/v1/functions/echo:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("X-NanoFaaS-Offloaded", "http://cloud:8080")
                .expectBody()
                .jsonPath("$.executionId").isEqualTo("exec-off");
    }

    @Test
    void invokeSyncRemoteAdmissionRefusalPreservesReasonWithoutInventingExecution() {
        InvocationRequest request = new InvocationRequest("payload", Map.of());
        String reason = "remote http://peer:8080 returned 429: {\"error\":\"ONE_SHOT_ADMISSION_REJECTED\",\"message\":\"inbound assignment absent or quota exhausted\"}";
        when(invocationService.invokeSyncReactive(eq("echo"), any(), eq(null), eq(null), eq(null), any()))
                .thenReturn(Mono.error(new RemoteInvocationException("http://peer:8080", 429, "1", reason)));

        webClient.post()
                .uri("/v1/functions/echo:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isEqualTo(429)
                .expectHeader().valueEquals("Retry-After", "1")
                .expectHeader().valueEquals("X-NanoFaaS-Offloaded", "http://peer:8080")
                .expectHeader().doesNotExist("X-NanoFaaS-Terminal-Execution-Id")
                .expectBody()
                .jsonPath("$.error").isEqualTo("OFFLOAD_FAILED")
                .jsonPath("$.message").isEqualTo(reason)
                .jsonPath("$.executionId").doesNotExist();
    }

    @Test
    void invokeSyncOffloadFailedReturns502WithTargetHeader() {
        InvocationRequest request = new InvocationRequest("payload", Map.of());
        when(invocationService.invokeSyncReactive(eq("echo"), any(), eq(null), eq(null), eq(null), any()))
                .thenReturn(Mono.error(new RemoteInvocationException("http://cloud:8080", false, "unreachable")));

        webClient.post()
                .uri("/v1/functions/echo:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isEqualTo(502)
                .expectHeader().valueEquals("X-NanoFaaS-Offloaded", "http://cloud:8080");
    }

    @Test
    void invokeSyncOffloadGatewayTimeoutReturns504() {
        InvocationRequest request = new InvocationRequest("payload", Map.of());
        when(invocationService.invokeSyncReactive(eq("echo"), any(), eq(null), eq(null), eq(null), any()))
                .thenReturn(Mono.error(new RemoteInvocationException("http://cloud:8080", true, "timed out")));

        webClient.post()
                .uri("/v1/functions/echo:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isEqualTo(504);
    }

    @Test
    void invokeAsyncSuccessReturns202AndDelegatesHeaders() {
        InvocationRequest request = new InvocationRequest("payload", Map.of("x", "y"));
        InvocationResponse response = new InvocationResponse("exec-2", "queued", null, null);
        when(invocationService.invokeAsync(eq("echo"), any(), eq("idem-1"), eq("trace-1"))).thenReturn(response);

        webClient.post()
                .uri("/v1/functions/echo:enqueue")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", "idem-1")
                .header("X-Trace-Id", "trace-1")
                .bodyValue(request)
                .exchange()
                .expectStatus().isAccepted()
                .expectBody()
                .jsonPath("$.executionId").isEqualTo("exec-2")
                .jsonPath("$.status").isEqualTo("queued");

        ArgumentCaptor<InvocationRequest> captor = ArgumentCaptor.forClass(InvocationRequest.class);
        verify(invocationService).invokeAsync(eq("echo"), captor.capture(), eq("idem-1"), eq("trace-1"));
        assertThat(captor.getValue().input()).hasToString("\"payload\"");
        assertThat(captor.getValue().metadata()).isEqualTo(Map.of("x", "y"));
    }

    @ParameterizedTest
    @CsvSource({
            "EXECUTION,execution",
            "INPUT,input",
            "WAITER,waiter"
    })
    void invokeAsyncQuotaRefusalPrecedesGenericQueueMapping(
            InvocationQuotaExceededException.Resource resource, String wireResource) {
        when(invocationService.invokeAsync(eq("echo"), any(), eq(null), eq(null)))
                .thenThrow(new InvocationQuotaExceededException(resource));

        webClient.post()
                .uri("/v1/functions/echo:enqueue")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new InvocationRequest("payload", Map.of()))
                .exchange()
                .expectStatus().isEqualTo(429)
                .expectHeader().valueEquals("Retry-After", "1")
                .expectBody()
                .jsonPath("$.error").isEqualTo("INVOCATION_QUOTA_EXCEEDED")
                .jsonPath("$.message").isEqualTo("Invocation " + wireResource + " quota exhausted")
                .jsonPath("$.resource").isEqualTo(wireResource);
    }

    @Test
    void invokeAsyncCapturesCallerHeadersIntoRequest() {
        InvocationResponse response = new InvocationResponse("exec-async-hdr", "queued", null, null);
        when(invocationService.invokeAsync(eq("echo"), any(), eq("k-1"), eq("t-1"))).thenReturn(response);

        webClient.post()
                .uri("/v1/functions/echo:enqueue")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer x")
                .header("Connection", "keep-alive")
                .header("X-Trace-Id", "t-1")
                .header("Idempotency-Key", "k-1")
                .bodyValue(new InvocationRequest("payload", Map.of()))
                .exchange()
                .expectStatus().isAccepted();

        ArgumentCaptor<InvocationRequest> captor = ArgumentCaptor.forClass(InvocationRequest.class);
        verify(invocationService).invokeAsync(eq("echo"), captor.capture(), eq("k-1"), eq("t-1"));
        Map<String, String> capturedHeaders = captor.getValue().headers();
        assertThat(capturedHeaders)
                .containsEntry("authorization", "Bearer x")
                .doesNotContainKeys("connection", "x-trace-id", "idempotency-key");
    }

    @Test
    void invokeAsyncFunctionNotFoundReturns404() {
        InvocationRequest request = new InvocationRequest("payload", Map.of());
        when(invocationService.invokeAsync(eq("missing"), any(), eq(null), eq(null)))
                .thenThrow(new FunctionNotFoundException("missing"));

        webClient.post()
                .uri("/v1/functions/missing:enqueue")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isNotFound();
    }

    @Test
    void invokeAsyncWhenAsyncQueueUnavailableReturns501() {
        InvocationRequest request = new InvocationRequest("payload", Map.of());
        when(invocationService.invokeAsync(eq("echo"), any(), eq(null), eq(null)))
                .thenThrow(new AsyncQueueUnavailableException());

        webClient.post()
                .uri("/v1/functions/echo:enqueue")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectStatus().isEqualTo(501);
    }

    @Test
    void getExecutionNotFoundReturns404() {
        when(invocationService.getStatus("exec-missing")).thenReturn(Optional.empty());

        webClient.get()
                .uri("/v1/executions/exec-missing")
                .exchange()
                .expectStatus().isNotFound();
    }

    @Test
    void getExecutionFoundReturns200() {
        when(invocationService.getStatus("exec-3"))
                .thenReturn(Optional.of(new ExecutionStatus("exec-3", "queued", null, null, null, null, false, null)));

        webClient.get()
                .uri("/v1/executions/exec-3")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.executionId").isEqualTo("exec-3")
                .jsonPath("$.status").isEqualTo("queued");
    }

    @Test
    void completeExecutionReturns204AndCallsService() {
        InvocationResult result = InvocationResult.success("ok");

        webClient.post()
                .uri("/v1/internal/executions/exec-4:complete")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(result)
                .exchange()
                .expectStatus().isNoContent();

        verify(invocationService).completeExecution("exec-4", result);
    }

    @Test
    void completeExecutionWithDispatchAttemptHeaderPassesAttemptToService() {
        InvocationResult result = InvocationResult.success("ok");

        webClient.post()
                .uri("/v1/internal/executions/exec-attempt:complete")
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Dispatch-Attempt", "7")
                .bodyValue(result)
                .exchange()
                .expectStatus().isNoContent();

        verify(invocationService).completeExecution("exec-attempt", result, 7);
    }

    @Test
    void completeExecutionWithMalformedDispatchAttemptHeaderUsesLegacyCompletionPath() {
        InvocationResult result = InvocationResult.success("ok");

        webClient.post()
                .uri("/v1/internal/executions/exec-malformed-attempt:complete")
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Dispatch-Attempt", "not-an-int")
                .bodyValue(result)
                .exchange()
                .expectStatus().isNoContent();

        verify(invocationService).completeExecution("exec-malformed-attempt", result);
    }

    @Test
    void completeExecutionWithNonPositiveDispatchAttemptHeaderUsesLegacyCompletionPath() {
        InvocationResult result = InvocationResult.success("ok");

        webClient.post()
                .uri("/v1/internal/executions/exec-zero-attempt:complete")
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Dispatch-Attempt", "0")
                .bodyValue(result)
                .exchange()
                .expectStatus().isNoContent();

        verify(invocationService).completeExecution("exec-zero-attempt", result);
    }

    @Test
    void completeExecutionAcceptsStructuredJsonObjectOutput() {
        webClient.post()
                .uri("/v1/internal/executions/exec-structured:complete")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        {
                          "success": true,
                          "output": {"wordCount": 4, "topWords": [{"word":"the","count":1}]},
                          "error": null
                        }
                        """)
                .exchange()
                .expectStatus().isNoContent();
    }

    @Test
    void invokeSyncOutcomeGoneMapsTo410WithExecutionId() {
        InvocationRequest request = new InvocationRequest("payload", Map.of());
        when(invocationService.invokeSyncReactive(eq("echo"), any(), eq("k"), eq(null), eq(null), any()))
                .thenReturn(Mono.error(new OutcomeGoneException("exec-gone")));

        webClient.post()
                .uri("/v1/functions/echo:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", "k")
                .bodyValue(request)
                .exchange()
                .expectStatus().isEqualTo(410)
                .expectHeader().valueEquals("X-Execution-Id", "exec-gone");
    }

    @Test
    void invokeSyncKeyBudgetExhaustedMapsTo429() {
        InvocationRequest request = new InvocationRequest("payload", Map.of());
        when(invocationService.invokeSyncReactive(eq("echo"), any(), eq("k"), eq(null), eq(null), any()))
                .thenReturn(Mono.error(new IdempotencyBudgetExhaustedException()));

        webClient.post()
                .uri("/v1/functions/echo:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", "k")
                .bodyValue(request)
                .exchange()
                .expectStatus().isEqualTo(429);
    }

    @Test
    void invokeSyncKeyStillClaimedByAnotherRequestMapsTo409() {
        InvocationRequest request = new InvocationRequest("payload", Map.of());
        when(invocationService.invokeSyncReactive(eq("echo"), any(), eq("k"), eq(null), eq(null), any()))
                .thenReturn(Mono.error(new IdempotencyKeyBusyException()));

        webClient.post()
                .uri("/v1/functions/echo:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", "k")
                .bodyValue(request)
                .exchange()
                .expectStatus().isEqualTo(409)
                .expectBody().jsonPath("$.error").isEqualTo("IDEMPOTENCY_KEY_IN_USE");
    }

    @Test
    void invokeAsyncKeyStillClaimedByAnotherRequestMapsTo409() {
        InvocationRequest request = new InvocationRequest("payload", Map.of());
        when(invocationService.invokeAsync(eq("echo"), any(), eq("k"), eq(null)))
                .thenThrow(new IdempotencyKeyBusyException());

        webClient.post()
                .uri("/v1/functions/echo:enqueue")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", "k")
                .bodyValue(request)
                .exchange()
                .expectStatus().isEqualTo(409)
                .expectBody().jsonPath("$.error").isEqualTo("IDEMPOTENCY_KEY_IN_USE");
    }

    @Test
    void invokeAsyncOutcomeGoneMapsTo410WithExecutionId() {
        InvocationRequest request = new InvocationRequest("payload", Map.of());
        when(invocationService.invokeAsync(eq("echo"), any(), eq("k"), eq(null)))
                .thenThrow(new OutcomeGoneException("exec-gone-async"));

        webClient.post()
                .uri("/v1/functions/echo:enqueue")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", "k")
                .bodyValue(request)
                .exchange()
                .expectStatus().isEqualTo(410)
                .expectHeader().valueEquals("X-Execution-Id", "exec-gone-async");
    }

    @Test
    void invokeAsyncKeyBudgetExhaustedMapsTo429() {
        InvocationRequest request = new InvocationRequest("payload", Map.of());
        when(invocationService.invokeAsync(eq("echo"), any(), eq("k"), eq(null)))
                .thenThrow(new IdempotencyBudgetExhaustedException());

        webClient.post()
                .uri("/v1/functions/echo:enqueue")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", "k")
                .bodyValue(request)
                .exchange()
                .expectStatus().isEqualTo(429);
    }
}
