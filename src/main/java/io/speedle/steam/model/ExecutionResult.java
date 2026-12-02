package io.speedle.steam.model;

import java.util.List;

/**
 * Result of invoking a single CLI or a failover-backed logical step.
 */
public record ExecutionResult(
        String agentId,
        String vendor,
        TaskPhase phase,
        int exitCode,
        String stdout,
        String stderr,
        long durationMs,
        FailureKind failureKind,
        long suggestedCooldownSec,
        List<String> failoverTrail
) {
    public ExecutionResult {
        stdout = stdout == null ? "" : stdout;
        stderr = stderr == null ? "" : stderr;
        failureKind = failureKind == null ? FailureKind.NONE : failureKind;
        failoverTrail = failoverTrail == null ? List.of() : List.copyOf(failoverTrail);
    }

    public boolean isSuccess() {
        return exitCode == 0 && failureKind == FailureKind.NONE;
    }

    public ExecutionResult withFailoverTrail(List<String> trail) {
        return new ExecutionResult(
                agentId, vendor, phase, exitCode, stdout, stderr,
                durationMs, failureKind, suggestedCooldownSec, trail
        );
    }

    public String formattedFailureDetail() {
        String detail = (stderr == null || stderr.isBlank()) ? (stdout == null ? "" : stdout.strip()) : stderr.strip();
        if (detail.isBlank()) {
            detail = failureKind == null ? "unknown failure" : failureKind.name();
        }
        return agentId + " failed (" + failureKind + "): " + detail;
    }
}
