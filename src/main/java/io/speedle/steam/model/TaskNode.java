package io.speedle.steam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;

/**
 * A single unit of work inside a decomposed DAG task plan.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record TaskNode(
        String id,
        String title,
        String description,
        String acceptance,
        List<String> dependsOn,
        List<String> targetFiles,
        String preferredSpecialty,
        String assignedWorker,
        boolean requiresDesign
) {
    public TaskNode {
        dependsOn = dependsOn == null ? List.of() : List.copyOf(dependsOn);
        targetFiles = targetFiles == null ? List.of() : List.copyOf(targetFiles);
        if (assignedWorker != null && assignedWorker.isBlank()) {
            assignedWorker = null;
        }
    }

    /**
     * Backward-compatible constructor used by existing callers and tests.
     * {@code assignedWorker} defaults to {@code null} (router chooses the coder) and
     * {@code requiresDesign} defaults to {@code false}.
     */
    public TaskNode(
            String id,
            String title,
            String description,
            String acceptance,
            List<String> dependsOn,
            List<String> targetFiles,
            String preferredSpecialty
    ) {
        this(id, title, description, acceptance, dependsOn, targetFiles, preferredSpecialty, null, false);
    }

    /**
     * Backward-compatible constructor with explicit {@code assignedWorker}.
     * {@code requiresDesign} defaults to {@code false}.
     */
    public TaskNode(
            String id,
            String title,
            String description,
            String acceptance,
            List<String> dependsOn,
            List<String> targetFiles,
            String preferredSpecialty,
            String assignedWorker
    ) {
        this(id, title, description, acceptance, dependsOn, targetFiles, preferredSpecialty, assignedWorker, false);
    }
}
