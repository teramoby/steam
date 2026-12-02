package io.speedle.steam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;

/**
 * Verdict emitted by an independent heterogeneous reviewer CLI.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ReviewVerdict(
        Decision decision,
        String summary,
        List<String> issues,
        String reviewerAgentId,
        String authorAgentId
) {
    public enum Decision {
        APPROVE,
        REVISE
    }

    public ReviewVerdict {
        decision = decision == null ? Decision.REVISE : decision;
        summary = summary == null ? "" : summary;
        issues = issues == null ? List.of() : List.copyOf(issues);
    }

    public boolean isApproved() {
        return decision == Decision.APPROVE;
    }

    public ReviewVerdict withParticipants(String reviewer, String author) {
        return new ReviewVerdict(decision, summary, issues, reviewer, author);
    }
}
