package it.unimib.datai.nanofaas.controlplane.execution;

import it.unimib.datai.nanofaas.common.model.ErrorInfo;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationKind;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ExecutionRecordStateTransitionTest {

    @Test
    void validTransitionQueuedToRunning() {
        ExecutionRecord executionRecord = createRecord("exec-1");
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.QUEUED);

        executionRecord.markRunning();
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.RUNNING);
    }

    @Test
    void validTransitionRunningToSuccess() {
        ExecutionRecord executionRecord = createRecord("exec-1");
        executionRecord.markRunning();

        executionRecord.markSuccess("output");
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.SUCCESS);
        assertThat(executionRecord.snapshot().output()).isEqualTo("output");
    }

    @Test
    void validTransitionRunningToError() {
        ExecutionRecord executionRecord = createRecord("exec-1");
        executionRecord.markRunning();

        ErrorInfo error = new ErrorInfo("TEST_ERROR", "something failed");
        executionRecord.markError(error);
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.ERROR);
        assertThat(executionRecord.lastError()).isEqualTo(error);
    }

    @Test
    void markErrorRetainsTerminalHeadersAfterCallerMutatesMap() {
        ExecutionRecord executionRecord = createRecord("exec-1");
        Map<String, String> headers = new HashMap<>(Map.of(
                "X-NanoFaaS-Terminal-Execution-Id", "remote-exec-1"));

        executionRecord.markError(new ErrorInfo("REMOTE_ERROR", "failed"), headers);
        headers.clear();
        executionRecord.publishTerminal();

        assertThat(executionRecord.snapshot().headers())
                .containsExactlyEntriesOf(Map.of("X-NanoFaaS-Terminal-Execution-Id", "remote-exec-1"));
        assertThat(executionRecord.toOutcome().headers())
                .containsEntry("X-NanoFaaS-Terminal-Execution-Id", "remote-exec-1");
        assertThat(executionRecord.completion().join().headers())
                .containsEntry("X-NanoFaaS-Terminal-Execution-Id", "remote-exec-1");
    }

    @Test
    void validTransitionRunningToTimeout() {
        ExecutionRecord executionRecord = createRecord("exec-1");
        executionRecord.markRunning();

        ExecutionFixtures.timeOut(executionRecord);
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.TIMEOUT);
    }

    @Test
    void validTransitionRunningToQueuedViaResetForRetry() {
        ExecutionRecord executionRecord = createRecord("exec-1");
        executionRecord.markRunning();

        InvocationTask retryTask = createTask("exec-1");
        executionRecord.resetForRetry(retryTask);
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.QUEUED);
        assertThat(executionRecord.snapshot().startedAt()).isNull();
        assertThat(executionRecord.snapshot().finishedAt()).isNull();
    }

    @Test
    void validTransitionQueuedToSuccess() {
        ExecutionRecord executionRecord = createRecord("exec-1");
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.QUEUED);

        executionRecord.markSuccess("output");
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.SUCCESS);
        assertThat(executionRecord.snapshot().output()).isEqualTo("output");
    }

    @Test
    void invalidTransitionSuccessToRunningIsIgnored() {
        ExecutionRecord executionRecord = createRecord("exec-1");
        executionRecord.markRunning();
        executionRecord.markSuccess("output");

        executionRecord.markRunning();
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.SUCCESS);
        assertThat(executionRecord.snapshot().output()).isEqualTo("output");
    }

    @Test
    void invalidTransitionErrorToSuccessIsIgnored() {
        ExecutionRecord executionRecord = createRecord("exec-1");
        executionRecord.markRunning();
        executionRecord.markError(new ErrorInfo("ERR", "failed"));

        executionRecord.markSuccess("output");
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.ERROR);
        assertThat(executionRecord.snapshot().output()).isNull();
    }

    @Test
    void invalidTransitionTimeoutToSuccessIsIgnored() {
        ExecutionRecord executionRecord = createRecord("exec-1");
        executionRecord.markRunning();
        ExecutionFixtures.timeOut(executionRecord);

        executionRecord.markSuccess("late-output");

        assertThat(executionRecord.state()).isEqualTo(ExecutionState.TIMEOUT);
        assertThat(executionRecord.snapshot().output()).isNull();
    }

    @Test
    void snapshotReturnsConsistentView() {
        ExecutionRecord executionRecord = createRecord("exec-1");
        executionRecord.markRunning();

        ExecutionRecord.Snapshot snapshot = executionRecord.snapshot();
        assertThat(snapshot.executionId()).isEqualTo("exec-1");
        assertThat(snapshot.state()).isEqualTo(ExecutionState.RUNNING);
        assertThat(snapshot.startedAt()).isNotNull();
        assertThat(snapshot.finishedAt()).isNull();
    }

    @Test
    void markColdStartSetsFieldsInSnapshot() {
        ExecutionRecord executionRecord = createRecord("exec-1");
        executionRecord.markRunning();
        executionRecord.markColdStart(350);

        ExecutionRecord.Snapshot snapshot = executionRecord.snapshot();
        assertThat(snapshot.coldStart()).isTrue();
        assertThat(snapshot.initDurationMs()).isEqualTo(350L);
    }

    @Test
    void markDispatchedAtSetsFieldInSnapshot() {
        ExecutionRecord executionRecord = createRecord("exec-1");
        executionRecord.markRunning();
        executionRecord.markDispatchedAt();

        ExecutionRecord.Snapshot snapshot = executionRecord.snapshot();
        assertThat(snapshot.dispatchedAt()).isNotNull();
    }

    @Test
    void resetForRetryClearsColdStartFields() {
        ExecutionRecord executionRecord = createRecord("exec-1");
        executionRecord.markRunning();
        executionRecord.markColdStart(200);
        executionRecord.markDispatchedAt();

        executionRecord.resetForRetry(createTask("exec-1"));

        ExecutionRecord.Snapshot snapshot = executionRecord.snapshot();
        assertThat(snapshot.coldStart()).isFalse();
        assertThat(snapshot.initDurationMs()).isNull();
        assertThat(snapshot.dispatchedAt()).isNull();
    }

    @Test
    void markSuccessWithStatusCodeAndHeadersReflectedInSnapshot() {
        ExecutionRecord executionRecord = createRecord("exec-1");

        executionRecord.markSuccess("body", 201, Map.of("Location", "/x"), "base64");

        ExecutionRecord.Snapshot snapshot = executionRecord.snapshot();
        assertThat(snapshot.statusCode()).isEqualTo(201);
        assertThat(snapshot.headers()).containsEntry("Location", "/x");
        assertThat(snapshot.encoding()).isEqualTo("base64");
    }

    @Test
    void markSuccessWithoutStatusCodeSnapshotHasNullEnvelopeFields() {
        ExecutionRecord executionRecord = createRecord("exec-1");

        executionRecord.markSuccess("body");

        ExecutionRecord.Snapshot snapshot = executionRecord.snapshot();
        assertThat(snapshot.statusCode()).isNull();
        assertThat(snapshot.headers()).isNull();
        assertThat(snapshot.encoding()).isNull();
    }

    @Test
    void resetForRetryAfterMarkSuccessIsIgnoredEnvelopeUnchanged() {
        // Terminal states are final (see class javadoc): resetForRetry() after
        // markSuccess() must be a no-op, same as any other post-terminal transition
        // attempt, so a completed envelope is never silently discarded either.
        ExecutionRecord executionRecord = createRecord("exec-1");
        executionRecord.markSuccess("body", 404, Map.of("Location", "/x"), "base64");

        executionRecord.resetForRetry(createTask("exec-1"));

        assertThat(executionRecord.state()).isEqualTo(ExecutionState.SUCCESS);
        ExecutionRecord.Snapshot snapshot = executionRecord.snapshot();
        assertThat(snapshot.statusCode()).isEqualTo(404);
        assertThat(snapshot.headers()).containsEntry("Location", "/x");
        assertThat(snapshot.encoding()).isEqualTo("base64");
    }

    private ExecutionRecord createRecord(String executionId) {
        return ExecutionFixtures.record(executionId, createTask(executionId));
    }

    private InvocationTask createTask(String executionId) {
        return new InvocationTask(executionId, "testFunc", null, null, null, null, null, 1, InvocationKind.SYNC);
    }
}
