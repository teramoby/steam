package io.speedle.steam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record PrFeedbackItem(
        String id,
        SourceType sourceType,
        String author,
        String body,
        String path,
        Integer line,
        String threadId,
        boolean threadResolved,
        FindingPriority priority,
        String commitSha,
        String createdAt
) {
    public enum SourceType {
        GITHUB_REVIEWER, CODEX, CROSS_REVIEWER, COORDINATOR, INLINE_THREAD, REVIEW_SUMMARY, ISSUE_COMMENT
    }
}
