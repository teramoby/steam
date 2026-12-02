package io.speedle.steam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;
import java.util.Map;

public enum CoordinatorDecision {
    APPROVED, REVISE, BLOCKED, PENDING, SKIPPED;

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CoordinatorPrReview(
            CoordinatorDecision decision,
            String summary,
            Map<String, FindingPriority> triagedPriorities,
            Map<String, String> rejectedDispositions,
            List<PrReviewFinding> newFindings
    ) {
        public CoordinatorPrReview {
            triagedPriorities = triagedPriorities == null ? Map.of() : Map.copyOf(triagedPriorities);
            rejectedDispositions = rejectedDispositions == null ? Map.of() : Map.copyOf(rejectedDispositions);
            newFindings = newFindings == null ? List.of() : List.copyOf(newFindings);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PrReviewFinding(String id, FindingPriority priority, String path, Integer line, String message) {}
}
