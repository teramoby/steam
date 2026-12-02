package io.speedle.steam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;

/**
 * Structured execution plan produced by a planning CLI.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record TaskPlan(
        PlanMode mode,
        String summary,
        String directResponse,
        List<TaskNode> tasks
) {
    public enum PlanMode {
        /** Read-only answer; no repository modifications needed. */
        ANSWER,
        /** One or more code-modifying tasks with optional DAG dependencies. */
        EXECUTE
    }

    public TaskPlan {
        mode = mode == null ? PlanMode.EXECUTE : mode;
        tasks = tasks == null ? List.of() : List.copyOf(tasks);
    }
}
