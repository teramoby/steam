package io.speedle.steam.router;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.model.ExecutionResult;
import io.speedle.steam.model.FailureKind;
import io.speedle.steam.model.TaskPhase;
import java.util.List;
import org.junit.jupiter.api.Test;

class FailoverTransientSignalTest {

    private static ExecutionResult result(FailureKind kind, int exit, String stdout, String stderr) {
        return new ExecutionResult("codex", "openai", TaskPhase.CODE, exit, stdout, stderr, 10L, kind, 0L, List.of());
    }

    @Test
    void transportErrorQuotedOnStdoutDoesNotTriggerRetry() {
        ExecutionResult res = result(FailureKind.EXECUTION_ERROR, 1,
                "Fixed the handler for ECONNRESET and 503 Service Unavailable responses.", "build failed");
        assertThat(FailoverExecutor.isTransient(res)).isFalse();
    }

    @Test
    void transportErrorOnStderrTriggersRetry() {
        ExecutionResult res = result(FailureKind.EXECUTION_ERROR, 1, "", "Error: stream disconnected before completion");
        assertThat(FailoverExecutor.isTransient(res)).isTrue();
    }

    @Test
    void realSubprocessTimeoutIsTransient() {
        assertThat(FailoverExecutor.isTransient(result(FailureKind.TIMEOUT, 124, "", ""))).isTrue();
    }

    @Test
    void nonExecutionFailuresAreNotRetriedEvenWithTransportText() {
        assertThat(FailoverExecutor.isTransient(
                result(FailureKind.RATE_LIMITED, 1, "", "ECONNRESET 429 too many requests"))).isFalse();
        assertThat(FailoverExecutor.isTransient(
                result(FailureKind.CANCELLED, 130, "", "connection reset"))).isFalse();
    }
}
