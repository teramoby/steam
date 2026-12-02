package io.speedle.steam.pr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.speedle.steam.model.CoordinatorDecision.PrReviewFinding;
import io.speedle.steam.model.FindingDisposition;
import io.speedle.steam.model.FindingPriority;
import io.speedle.steam.model.PrFeedbackItem.SourceType;
import io.speedle.steam.model.PullRequestFeedback;
import io.speedle.steam.model.PullRequestInfo;
import io.speedle.steam.pr.GhCliPrClient.CommandResult;
import io.speedle.steam.pr.GitHubPrClient.CreatePrRequest;
import io.speedle.steam.pr.GitHubPrClient.PrAvailability;
import io.speedle.steam.pr.GitHubPrClient.PrMergeResult;
import io.speedle.steam.pr.GitHubPrClient.ReviewEvent;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class GhCliPrClientTest {
    private static final Path ROOT = Path.of(".");
    private static final String SHA = "abc123";
    private final List<List<String>> calls = new ArrayList<>();

    private GhCliPrClient client(Function<List<String>, CommandResult> handler) {
        return new GhCliPrClient((root, cmd) -> {
            calls.add(cmd);
            return handler.apply(cmd);
        });
    }

    private static CommandResult ok(String out) {
        return new CommandResult(0, out, "");
    }

    private static final String VIEW = """
            {"number":7,"url":"https://github.com/o/r/pull/7","headRefName":"feat","baseRefName":"main",
             "headRefOid":"abc123","state":"OPEN",
             "statusCheckRollup":[{"conclusion":"SUCCESS"},{"conclusion":"SKIPPED"}]}""";

    @Test
    void missingGhReported() {
        GhCliPrClient c = new GhCliPrClient((root, cmd) -> {
            throw new IOException("No such file");
        });
        PrAvailability a = c.checkAvailability(ROOT);
        assertThat(a.ghInstalled()).isFalse();
        assertThat(a.authenticated()).isFalse();
        assertThat(a.message()).containsIgnoringCase("install");
    }

    @Test
    void unauthenticatedGhReported() {
        GhCliPrClient c = client(cmd -> cmd.contains("auth") ? new CommandResult(1, "", "not logged in") : ok("gh 2.0"));
        PrAvailability a = c.checkAvailability(ROOT);
        assertThat(a.ghInstalled()).isTrue();
        assertThat(a.authenticated()).isFalse();
        assertThat(a.message()).contains("gh auth login");
    }

    @Test
    void authenticatedGhReported() {
        PrAvailability a = client(cmd -> ok("fine")).checkAvailability(ROOT);
        assertThat(a.ghInstalled()).isTrue();
        assertThat(a.authenticated()).isTrue();
    }

    @Test
    void createPullRequestParsesMetadata() {
        GhCliPrClient c = client(cmd -> cmd.get(2).equals("create") ? ok("https://github.com/o/r/pull/7\n") : ok(VIEW));
        PullRequestInfo info = c.createPullRequest(ROOT, new CreatePrRequest("feat", "main", "T", "B"));
        assertThat(calls.get(0)).containsSubsequence("gh", "pr", "create", "--head", "feat", "--base", "main",
                "--title", "T", "--body", "B");
        assertThat(info.number()).isEqualTo(7);
        assertThat(info.headSha()).isEqualTo(SHA);
        assertThat(info.state()).isEqualTo("OPEN");
        assertThat(info.checksPassed()).isTrue();
    }

    @Test
    void diffIsTruncated() {
        GhCliPrClient c = client(cmd -> ok("0123456789"));
        assertThat(c.getPullRequestDiff(ROOT, 7, 4)).isEqualTo("0123");
        assertThat(calls.get(0)).containsExactly("gh", "pr", "diff", "7");
        assertThat(c.getPullRequestDiff(ROOT, 7, 100)).isEqualTo("0123456789");
    }

    @Test
    void feedbackCollectsSourcesThreadsAndDispositions() {
        String disp = FindingDisposition.formatMarker(
                new FindingDisposition("IC_codex", FindingDisposition.Status.FIXED, FindingPriority.P1, "done", SHA, "steam", null));
        String reviews = "[[{\"node_id\":\"R1\",\"state\":\"COMMENTED\",\"body\":\"[P2] summary\",\"submitted_at\":\"2026-01-01T00:00:01Z\","
                + "\"user\":{\"login\":\"bob\",\"type\":\"User\"},\"commit_id\":\"abc123\"}]]";
        String issues = "[[{\"node_id\":\"IC_codex\",\"body\":\"![P1 Badge] bug\",\"created_at\":\"2026-01-01T00:00:02Z\","
                + "\"user\":{\"login\":\"chatgpt-codex-connector[bot]\",\"type\":\"Bot\"}},"
                + "{\"node_id\":\"IC_disp\",\"body\":" + json("done\n" + disp) + ",\"created_at\":\"2026-01-01T00:00:03Z\","
                + "\"user\":{\"login\":\"steam\",\"type\":\"User\"}},"
                + "{\"node_id\":\"IC_gh\",\"body\":\"P3: style\",\"created_at\":\"2026-01-01T00:00:04Z\","
                + "\"user\":{\"login\":\"github-actions[bot]\",\"type\":\"Bot\"}}]]";
        String threads = "[{\"data\":{\"repository\":{\"pullRequest\":{\"reviewThreads\":{\"nodes\":[{\"id\":\"T1\","
                + "\"isResolved\":true,\"path\":\"A.java\",\"line\":5,\"comments\":{\"commentPage\":{\"hasNextPage\":false},"
                + "\"nodes\":[{\"id\":\"C1\",\"body\":\"[P3] nit\",\"createdAt\":\"2026-01-01T00:00:05Z\","
                + "\"commit\":{\"oid\":\"abc123\"},\"author\":{\"login\":\"carol\",\"__typename\":\"User\"}}]}}]}}}}}]";
        GhCliPrClient c = client(cmd -> {
            if (cmd.contains("view")) return ok(VIEW);
            String joined = String.join(" ", cmd);
            if (joined.contains("graphql")) return ok(threads);
            if (joined.contains("/reviews")) return ok(reviews);
            return ok(issues);
        });
        PullRequestFeedback fb = c.getPullRequestFeedback(ROOT, 7);
        assertThat(fb.pr().headSha()).isEqualTo(SHA);
        assertThat(fb.dispositions()).containsKey("IC_codex");
        assertThat(fb.dispositions().get("IC_codex").status()).isEqualTo(FindingDisposition.Status.FIXED);
        assertThat(fb.items()).extracting(i -> i.id()).containsExactlyInAnyOrder("R1", "IC_codex", "IC_gh", "C1");
        assertThat(fb.items()).filteredOn(i -> i.id().equals("IC_codex")).extracting(i -> i.sourceType())
                .containsExactly(SourceType.CODEX);
        assertThat(fb.items()).filteredOn(i -> i.id().equals("IC_gh")).extracting(i -> i.sourceType())
                .containsExactly(SourceType.GITHUB_REVIEWER);
        var thread = fb.items().stream().filter(i -> i.id().equals("C1")).findFirst().orElseThrow();
        assertThat(thread.threadId()).isEqualTo("T1");
        assertThat(thread.threadResolved()).isTrue();
        assertThat(thread.priority()).isEqualTo(FindingPriority.P3);
        assertThat(fb.fingerprint()).isNotBlank();
    }

    private static String json(String s) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(s);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void submitReviewEmbedsFindingMarker() {
        GhCliPrClient c = client(cmd -> ok("{}"));
        c.submitReview(ROOT, 7, SHA, ReviewEvent.REQUEST_CHANGES, "needs work",
                List.of(new PrReviewFinding("f1", FindingPriority.P1, "A.java", 3, "bad")));
        String all = String.join(" ", calls.get(0));
        assertThat(all).contains("gh api").contains("event=REQUEST_CHANGES").contains("commit_id=" + SHA)
                .contains("<!-- steam-finding:").contains("\"id\":\"f1\"");
    }

    @ParameterizedTest
    @CsvSource({"APPROVE,Can not approve your own pull request",
            "REQUEST_CHANGES,Cannot request changes on your own pull request"})
    void selfReview422RetriesAsCommentWithIdenticalBodyAndHead(ReviewEvent event, String message) {
        GhCliPrClient c = client(cmd -> cmd.contains("event=COMMENT") ? ok("{}")
                : new CommandResult(1, "", "gh: " + message + " (HTTP 422)"));
        c.submitReview(ROOT, 7, SHA, event, "<!-- steam-coordinator -->\nSummary",
                List.of(new PrReviewFinding("f1", FindingPriority.P3, "A.java", 3, "bad")));

        assertThat(calls).hasSize(2);
        List<String> first = calls.getFirst();
        List<String> retry = calls.getLast();
        assertThat(first).contains("event=" + event, "commit_id=" + SHA);
        assertThat(retry).contains("event=COMMENT", "commit_id=" + SHA);
        assertThat(retry.getLast()).isEqualTo(first.getLast())
                .contains("<!-- steam-coordinator -->", "<!-- steam-finding:", "\"id\":\"f1\"");
    }

    @Test
    void acceptsNullFindingsAndOnlyRetriesTheSelfReviewError() {
        GhCliPrClient c = client(cmd -> new CommandResult(1, "", "gh: Invalid commit ID (HTTP 422)"));
        assertThatThrownBy(() -> c.submitReview(ROOT, 7, SHA, ReviewEvent.APPROVE, "Summary", null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Invalid commit ID");
        assertThat(calls).hasSize(1);
        assertThat(calls.getFirst().getLast()).contains("Summary").doesNotContain("steam-finding");

        calls.clear();
        GhCliPrClient comment = client(cmd -> new CommandResult(1, "", "gh: Cannot approve your own pull request (HTTP 422)"));
        assertThatThrownBy(() -> comment.submitReview(ROOT, 7, SHA, ReviewEvent.COMMENT, null, null))
                .isInstanceOf(IllegalStateException.class);
        assertThat(calls).hasSize(1);
    }

    @Test
    void finalApprovalDoesNotChangeFingerprintButOtherReviewsAndMarkerBearingCommentsDo() {
        var bodies = new ArrayList<String>();
        GhCliPrClient c = client(cmd -> {
            if (cmd.contains("view")) return ok(VIEW);
            if (cmd.contains("graphql")) {
                return ok("[{\"data\":{\"repository\":{\"pullRequest\":{\"reviewThreads\":{\"nodes\":[]}}}}}]");
            }
            if (cmd.contains("POST")) {
                bodies.add(cmd.getLast().substring("body=".length()));
                return ok("{}");
            }
            if (cmd.getLast().endsWith("/reviews")) {
                return bodies.isEmpty() ? ok("[]") : ok("""
                        [[{"node_id":"R1","state":"COMMENTED","commit_id":"abc123","body":%s}]]
                        """.formatted(json(bodies.getFirst())));
            }
            return bodies.size() < 2 ? ok("[]") : ok("""
                    [[{"node_id":"I1","body":%s}]]
                    """.formatted(json(bodies.getLast())));
        });
        var before = c.getPullRequestFeedback(ROOT, 7);
        c.submitReview(ROOT, 7, SHA, ReviewEvent.APPROVE,
                "<!-- steam-coordinator -->\n" + GitHubPrClient.FINAL_APPROVAL_MARKER + "\nApproved", null);
        var afterApproval = c.getPullRequestFeedback(ROOT, 7);
        assertThat(afterApproval.fingerprint()).isEqualTo(before.fingerprint());
        assertThat(afterApproval.items()).isEmpty();

        bodies.add(bodies.getFirst());
        var afterIssueComment = c.getPullRequestFeedback(ROOT, 7);
        assertThat(afterIssueComment.fingerprint()).isNotEqualTo(before.fingerprint());
        assertThat(afterIssueComment.items()).extracting(item -> item.id()).containsExactly("I1");

        bodies.clear();
        c.submitReview(ROOT, 7, SHA, ReviewEvent.APPROVE, "Cross-review passed", null);
        assertThat(c.getPullRequestFeedback(ROOT, 7).fingerprint()).isNotEqualTo(before.fingerprint());
    }

    @Test
    void recordDispositionPostsMarkerComment() {
        GhCliPrClient c = client(cmd -> ok("{}"));
        FindingDisposition d = new FindingDisposition("f1", FindingDisposition.Status.INAPPLICABLE, FindingPriority.P2,
                "dead code", SHA, "steam", null);
        c.recordDisposition(ROOT, 7, null, d);
        String all = String.join(" ", calls.get(0));
        assertThat(all).contains("gh pr comment 7").contains("<!-- steam-disposition:").contains("dead code")
                .contains("INAPPLICABLE");
    }

    @Test
    void recordDispositionRepliesToThread() {
        GhCliPrClient c = client(cmd -> ok("{\"data\":{\"addPullRequestReviewThreadReply\":{\"comment\":{\"id\":\"C9\"}}}}"));
        c.recordDisposition(ROOT, 7, "T1", new FindingDisposition("f1", FindingDisposition.Status.FIXED, null, null,
                SHA, "steam", null));
        assertThat(calls.get(0)).contains("graphql", "thread=T1");
    }

    @Test
    void mergeUsesMatchHeadCommit() {
        GhCliPrClient c = client(cmd -> cmd.contains("merge") ? ok("merged")
                : ok("{\"state\":\"MERGED\",\"headRefOid\":\"abc123\",\"mergeCommit\":{\"oid\":\"m1\"}}"));
        PrMergeResult r = c.mergePullRequest(ROOT, 7, SHA);
        assertThat(calls.get(0)).containsExactly("gh", "pr", "merge", "7", "--merge", "--match-head-commit", SHA);
        assertThat(r.merged()).isTrue();
        assertThat(r.headMismatch()).isFalse();
        assertThat(r.mergeCommitSha()).isEqualTo("m1");
    }

    @Test
    void mergeDetectsHeadMismatch() {
        GhCliPrClient c = client(cmd -> new CommandResult(1, "",
                "X Pull request is not mergeable: head branch was modified. Review and try the merge again."));
        PrMergeResult r = c.mergePullRequest(ROOT, 7, SHA);
        assertThat(r.merged()).isFalse();
        assertThat(r.headMismatch()).isTrue();
    }

    @Test
    void mergeOtherFailureIsNotMismatch() {
        PrMergeResult r = client(cmd -> new CommandResult(1, "", "checks failing")).mergePullRequest(ROOT, 7, SHA);
        assertThat(r.merged()).isFalse();
        assertThat(r.headMismatch()).isFalse();
        assertThatThrownBy(() -> client(cmd -> ok("")).mergePullRequest(ROOT, 7, " "))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void createOrReusePullRequestReusesOpenPr() {
        GhCliPrClient c = client(cmd -> {
            if (cmd.contains("list")) {
                return ok("[" + VIEW + "]");
            }
            throw new AssertionError("should reuse existing PR: " + cmd);
        });
        PullRequestInfo info = c.createOrReusePullRequest(ROOT, new CreatePrRequest("feat", "main", "T", "B"));
        assertThat(info.number()).isEqualTo(7);
        assertThat(calls.get(0)).containsSubsequence("gh", "pr", "list", "--state", "open", "--head", "feat", "--base", "main");
    }

    @Test
    void createOrReusePullRequestCreatesWhenMissing() {
        GhCliPrClient c = client(cmd -> {
            if (cmd.contains("list")) {
                return ok("[]");
            }
            if (cmd.contains("create")) {
                return ok("https://github.com/o/r/pull/7\n");
            }
            return ok(VIEW);
        });
        PullRequestInfo info = c.createOrReusePullRequest(ROOT, new CreatePrRequest("feat", "main", "T", "B"));
        assertThat(info.number()).isEqualTo(7);
        assertThat(calls.stream().anyMatch(c2 -> c2.contains("create"))).isTrue();
    }

}
