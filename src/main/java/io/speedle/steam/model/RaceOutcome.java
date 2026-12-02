package io.speedle.steam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;
import java.util.Map;

/**
 * Outcome and nested candidate/judge models for multi-CLI parallel competition ("race" mode).
 */
public record RaceOutcome(
        String goal,
        String winnerAgentId,
        String judgeAgentId,
        String rationale,
        Map<String, Integer> scores,
        List<CandidateResult> candidates,
        boolean appliedToWorkspace
) {
    public record CandidateResult(
            String agentId,
            String vendor,
            boolean succeeded,
            long durationMs,
            String summaryText,
            String diffPatch,
            String branchName,
            String worktreePath,
            String failureReason
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record JudgeDecision(
            String winner,
            String rationale,
            Map<String, Integer> scores
    ) {
        public JudgeDecision {
            scores = scores == null ? Map.of() : Map.copyOf(scores);
        }
    }
}
