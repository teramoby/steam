package io.speedle.steam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.time.Instant;
import java.util.List;

/**
 * Immutable history entry for a single steam orchestration / race / review / ask run.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record RunRecord(
        String runId,
        Instant startedAt,
        Instant finishedAt,
        String mode,
        String goal,
        String coordinator,
        List<String> workersUsed,
        int totalTasks,
        int succeededTasks,
        int failedTasks,
        boolean success,
        String summary
) {
    public RunRecord {
        workersUsed = workersUsed == null ? List.of() : List.copyOf(workersUsed);
    }
}
