package io.speedle.steam.pr;

import io.speedle.steam.model.CoordinatorDecision.PrReviewFinding;
import io.speedle.steam.model.FindingDisposition;
import io.speedle.steam.model.PullRequestFeedback;
import io.speedle.steam.model.PullRequestInfo;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

public interface GitHubPrClient {
    // Informational approval emitted after readiness. It does not add feedback to reassess.
    String FINAL_APPROVAL_MARKER = "<!-- steam-final-approval -->";

    record PrAvailability(boolean ghInstalled, boolean authenticated, String message) {}

    record CreatePrRequest(String headBranch, String baseBranch, String title, String body) {}

    enum ReviewEvent { APPROVE, REQUEST_CHANGES, COMMENT }

    record PrMergeResult(boolean merged, boolean headMismatch, String mergeCommitSha, String message) {}

    PrAvailability checkAvailability(Path repoRoot);

    /** Creates a PR, or reuses an existing open PR for the same head/base when one already exists. */
    default PullRequestInfo createOrReusePullRequest(Path repoRoot, CreatePrRequest request) {
        return findOpenPullRequest(repoRoot, request.headBranch(), request.baseBranch())
                .orElseGet(() -> createPullRequest(repoRoot, request));
    }

    Optional<PullRequestInfo> findOpenPullRequest(Path repoRoot, String headBranch, String baseBranch);

    PullRequestInfo createPullRequest(Path repoRoot, CreatePrRequest request);

    /** Returns the complete diff. Throws when it exceeds {@code maxChars}; it never returns a clipped diff. */
    String getPullRequestDiff(Path repoRoot, int prNumber, int maxChars);

    PullRequestFeedback getPullRequestFeedback(Path repoRoot, int prNumber);

    void submitReview(Path repoRoot, int prNumber, String commitSha, ReviewEvent event, String body,
                      List<PrReviewFinding> findings);

    void recordDisposition(Path repoRoot, int prNumber, String threadId, FindingDisposition disposition);

    PrMergeResult mergePullRequest(Path repoRoot, int prNumber, String expectedHeadSha);

    /** Posts an English progress comment on the tracking issue. No-op when issueNumber is null. */
    default void commentOnIssue(Path repoRoot, Integer issueNumber, String body) {
        // Optional for clients that only drive the PR path in tests.
    }
}
