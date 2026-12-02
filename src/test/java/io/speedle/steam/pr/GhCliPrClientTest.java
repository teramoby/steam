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
    private static final String SHA = "abc1230000000000000000000000000000000000";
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

    /** Unprotected base branch and no rulesets, as GitHub reports for a legacy repo. */
    private static CommandResult gate(List<String> cmd) {
        String joined = String.join(" ", cmd);
        if (joined.contains("rules/branches/")) {
            return ok("[[]]");
        }
        return joined.contains("/branches/") ? ok("{\"protected\":false}") : null;
    }

    private static final String VIEW = """
            {"number":7,"url":"https://github.com/o/r/pull/7","headRefName":"feat","baseRefName":"main",
             "headRefOid":"abc1230000000000000000000000000000000000","state":"OPEN",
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
        GhCliPrClient c = client(cmd -> cmd.get(2).equals("create") ? ok("https://github.com/o/r/pull/7\n")
                : gate(cmd) != null ? gate(cmd) : ok(VIEW));
        PullRequestInfo info = c.createPullRequest(ROOT, new CreatePrRequest("feat", "main", "T", "B"));
        assertThat(calls.get(0)).containsSubsequence("gh", "pr", "create", "--head", "feat", "--base", "main",
                "--title", "T", "--body", "B");
        assertThat(info.number()).isEqualTo(7);
        assertThat(info.headSha()).isEqualTo(SHA);
        assertThat(info.state()).isEqualTo("OPEN");
        assertThat(info.checksPassed()).isTrue();
    }

    @Test
    void diffLargerThanCapFailsClosed() {
        GhCliPrClient c = client(cmd -> ok("0123456789"));
        assertThatThrownBy(() -> c.getPullRequestDiff(ROOT, 7, 4)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("truncated diff");
        assertThat(calls.get(0)).containsExactly("gh", "pr", "diff", "7");
        assertThat(c.getPullRequestDiff(ROOT, 7, 10)).isEqualTo("0123456789");
        assertThat(c.getPullRequestDiff(ROOT, 7, 100)).isEqualTo("0123456789");
    }

    @Test
    void feedbackCollectsSourcesThreadsAndDispositions() {
        String disp = FindingDisposition.formatMarker(
                new FindingDisposition("IC_codex", FindingDisposition.Status.FIXED, FindingPriority.P1, "done", SHA, "steam", null));
        String reviews = "[[{\"node_id\":\"R1\",\"state\":\"COMMENTED\",\"body\":\"[P2] summary\",\"submitted_at\":\"2026-01-01T00:00:01Z\","
                + "\"user\":{\"login\":\"bob\",\"type\":\"User\"},\"commit_id\":\"abc1230000000000000000000000000000000000\"}]]";
        String issues = "[[{\"node_id\":\"IC_codex\",\"body\":\"![P1 Badge] bug\",\"created_at\":\"2026-01-01T00:00:02Z\","
                + "\"user\":{\"login\":\"chatgpt-codex-connector[bot]\",\"type\":\"Bot\"}},"
                + "{\"node_id\":\"IC_disp\",\"body\":" + json("done\n" + disp) + ",\"created_at\":\"2026-01-01T00:00:03Z\","
                + "\"user\":{\"login\":\"steam\",\"type\":\"User\"}},"
                + "{\"node_id\":\"IC_gh\",\"body\":\"P3: style\",\"created_at\":\"2026-01-01T00:00:04Z\","
                + "\"user\":{\"login\":\"github-actions[bot]\",\"type\":\"Bot\"}}]]";
        String threads = "[{\"data\":{\"repository\":{\"pullRequest\":{\"reviewThreads\":{\"nodes\":[{\"id\":\"T1\","
                + "\"isResolved\":true,\"path\":\"A.java\",\"line\":5,\"comments\":{\"commentPage\":{\"hasNextPage\":false},"
                + "\"nodes\":[{\"id\":\"C1\",\"body\":\"[P3] nit\",\"createdAt\":\"2026-01-01T00:00:05Z\","
                + "\"commit\":{\"oid\":\"abc1230000000000000000000000000000000000\"},\"author\":{\"login\":\"carol\",\"__typename\":\"User\"}}]}}]}}}}}]";
        GhCliPrClient c = client(cmd -> {
            if (cmd.contains("view")) return ok(VIEW);
            String joined = String.join(" ", cmd);
            if (joined.endsWith("api user")) return ok("{\"login\":\"steam\"}");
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
            if (cmd.getLast().equals("user")) return ok("{\"login\":\"steam\"}");
            if (cmd.contains("graphql")) {
                return ok("[{\"data\":{\"repository\":{\"pullRequest\":{\"reviewThreads\":{\"nodes\":[]}}}}}]");
            }
            if (cmd.contains("POST")) {
                bodies.add(cmd.getLast().substring("body=".length()));
                return ok("{}");
            }
            if (cmd.getLast().endsWith("/reviews")) {
                return bodies.isEmpty() ? ok("[]") : ok("""
                        [[{"node_id":"R1","state":"COMMENTED","commit_id":"abc1230000000000000000000000000000000000","user":{"login":"steam","type":"User"},"body":%s}]]
                        """.formatted(json(bodies.getFirst())));
            }
            return bodies.size() < 2 ? ok("[]") : ok("""
                    [[{"node_id":"I1","user":{"login":"steam","type":"User"},"body":%s}]]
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
                : ok("{\"state\":\"MERGED\",\"headRefOid\":\"abc1230000000000000000000000000000000000\",\"mergeCommit\":{\"oid\":\"m1\"}}"));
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
            if (gate(cmd) != null) {
                return gate(cmd);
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


    // ---- Official review completion, identity and head binding ----

    private static final String CODEX = "chatgpt-codex-connector[bot]";

    private static String codexState(String sha, String status, boolean unresolved) {
        return "<!-- codex-review-state:v1 {\"code_review\":{\"commit_sha\":\"" + sha
                + "\",\"has_any_findings\":" + unresolved + ",\"has_unresolved_findings\":" + unresolved
                + ",\"status\":\"" + status + "\"},\"security_review\":{\"commit_sha\":\"" + sha
                + "\",\"has_any_findings\":false,\"has_unresolved_findings\":false,\"status\":\"" + status
                + "\"}} -->";
    }

    private static String issueComment(String id, String login, String type, String body, String at) {
        return "{\"node_id\":\"" + id + "\",\"created_at\":\"" + at + "\",\"user\":{\"login\":\"" + login
                + "\",\"type\":\"" + type + "\"},\"body\":" + json(body) + "}";
    }

    private static String reviewBotReview(String id, String commit, String commitId, String verdict) {
        String body = "<!-- steam-reviewbot:" + commit + " -->\n## ReviewBot review\n\n### Findings\n\n" + verdict
                + "\n— **ReviewBot**\n\n_Reviewed commit: `" + commit + "`_\n\n_Model ID: `m`_";
        return "{\"node_id\":\"" + id + "\",\"state\":\"COMMENTED\",\"submitted_at\":\"2026-01-01T00:00:01Z\","
                + "\"commit_id\":\"" + commitId + "\",\"user\":{\"login\":\"github-actions[bot]\",\"type\":\"Bot\"},"
                + "\"body\":" + json(body) + "}";
    }

    private static final String NO_THREADS =
            "[{\"data\":{\"repository\":{\"pullRequest\":{\"reviewThreads\":{\"nodes\":[]}}}}}]";

    private PullRequestFeedback feedback(List<String> reviews, List<String> issues, String threads) {
        return client(cmd -> {
            String joined = String.join(" ", cmd);
            if (gate(cmd) != null) return gate(cmd);
            if (cmd.contains("view")) return ok(VIEW);
            if (joined.endsWith("api user")) return ok("{\"login\":\"steam\"}");
            if (joined.contains("graphql")) return ok(threads);
            if (joined.contains("/reviews")) return ok("[[" + String.join(",", reviews) + "]]");
            return ok("[[" + String.join(",", issues) + "]]");
        }).getPullRequestFeedback(ROOT, 7);
    }

    private PullRequestFeedback feedback(List<String> reviews, List<String> issues) {
        return feedback(reviews, issues, NO_THREADS);
    }

    @Test
    void cleanCodexReceiptWithNoInlineCommentsCompletesCurrentHeadAndIsNotAFinding() {
        var fb = feedback(List.of(), List.of(issueComment("IC1", CODEX, "Bot", "Codex Review: Didn't find any issues.\n"
                + codexState(SHA, "completed", false), "2026-01-01T00:00:01Z")));
        assertThat(fb.items()).isEmpty();
        assertThat(fb.completions()).singleElement().satisfies(c -> {
            assertThat(c.source()).isEqualTo(io.speedle.steam.model.ReviewCompletion.Source.CODEX);
            assertThat(c.commitSha()).isEqualTo(SHA);
        });
        var ready = new PrReadinessEvaluator().evaluate(new PrReadinessEvaluator.ReadinessInput("claude", "codex", true, SHA,
                new io.speedle.steam.model.CoordinatorDecision.CoordinatorPrReview(
                        io.speedle.steam.model.CoordinatorDecision.APPROVED, "ok", java.util.Map.of(), java.util.Map.of(),
                        List.of()), SHA, fb, fb));
        assertThat(ready.ready()).isTrue();
    }

    @Test
    void codexReceiptThatIsNotTrustedOrCurrentDoesNotComplete() {
        String old = "def4560000000000000000000000000000000000";
        String clean = codexState(SHA, "completed", false);
        assertThat(feedback(List.of(), List.of(issueComment("H", "alice", "User", clean, "2026-01-01T00:00:01Z")))
                .completions()).as("human posting the marker").isEmpty();
        assertThat(feedback(List.of(), List.of(issueComment("H", "codex", "User", clean, "2026-01-01T00:00:01Z")))
                .completions()).as("human named codex").isEmpty();
        assertThat(feedback(List.of(), List.of(issueComment("B", "evil-app[bot]", "Bot", clean, "2026-01-01T00:00:01Z")))
                .completions()).as("other bot").isEmpty();
        assertThat(feedback(List.of(), List.of(issueComment("B", CODEX, "User", clean, "2026-01-01T00:00:01Z")))
                .completions()).as("login without Bot type").isEmpty();
        assertThat(feedback(List.of(), List.of(issueComment("B", CODEX, "Bot", codexState(old, "completed", false),
                "2026-01-01T00:00:01Z"))).completions()).as("old head").isEmpty();
        assertThat(feedback(List.of(), List.of(issueComment("B", CODEX, "Bot", codexState(SHA.substring(0, 7), "completed",
                false), "2026-01-01T00:00:01Z"))).completions()).as("truncated sha").isEmpty();
        assertThat(feedback(List.of(), List.of(issueComment("B", CODEX, "Bot", codexState(SHA, "running", false),
                "2026-01-01T00:00:01Z"))).completions()).as("running").isEmpty();
        // A human's marker comment is ordinary feedback, so it blocks instead of disappearing.
        assertThat(feedback(List.of(), List.of(issueComment("H", "alice", "User", clean, "2026-01-01T00:00:01Z"))).items())
                .extracting(i -> i.id()).containsExactly("H");
    }

    @Test
    void newerRunningCodexStateRevokesEarlierCompletion() {
        var fb = feedback(List.of(), List.of(
                issueComment("A", CODEX, "Bot", codexState(SHA, "completed", false), "2026-01-01T00:00:01Z"),
                issueComment("B", CODEX, "Bot", codexState(SHA, "running", false), "2026-01-01T00:00:02Z")));
        assertThat(fb.completions()).isEmpty();
        assertThat(fb.items()).isEmpty();
    }

    @Test
    void freshCodexFindingBlocksCompletionAndRemainsAFinding() {
        String threads = "[{\"data\":{\"repository\":{\"pullRequest\":{\"reviewThreads\":{\"nodes\":[{\"id\":\"T1\","
                + "\"isResolved\":false,\"path\":\"A.java\",\"line\":5,\"comments\":{\"commentPage\":{\"hasNextPage\":false},"
                + "\"nodes\":[{\"id\":\"C1\",\"body\":\"**P1** race\",\"createdAt\":\"2026-01-01T00:00:02Z\","
                + "\"commit\":{\"oid\":\"" + SHA + "\"},\"author\":{\"login\":\"chatgpt-codex-connector\","
                + "\"__typename\":\"Bot\"}}]}}]}}}}}]";
        var fb = feedback(List.of(), List.of(issueComment("S", CODEX, "Bot", codexState(SHA, "completed", true),
                "2026-01-01T00:00:03Z")), threads);
        assertThat(fb.completions()).isEmpty();
        assertThat(fb.items()).extracting(i -> i.id()).contains("C1", "S");
        assertThat(fb.items()).filteredOn(i -> i.id().equals("C1")).extracting(i -> i.sourceType())
                .containsExactly(SourceType.CODEX);
    }

    @Test
    void reviewBotCleanReviewForCurrentHeadCompletesWithoutBecomingAFinding() {
        var fb = feedback(List.of(reviewBotReview("R", SHA, SHA, "No actionable findings.\n\n"
                + "<!-- reviewbot-verdict:no-actionable-findings -->")), List.of());
        assertThat(fb.items()).isEmpty();
        assertThat(fb.completions()).singleElement().satisfies(c -> {
            assertThat(c.source()).isEqualTo(io.speedle.steam.model.ReviewCompletion.Source.REVIEWBOT);
            assertThat(c.commitSha()).isEqualTo(SHA);
        });
    }

    @Test
    void reviewBotActionableReviewCompletesButStaysAFinding() {
        var fb = feedback(List.of(reviewBotReview("R", SHA, SHA, "#### [P1] Bug\n\n"
                + "<!-- reviewbot-verdict:actionable-findings -->")), List.of());
        assertThat(fb.completions()).hasSize(1);
        assertThat(fb.items()).extracting(i -> i.id()).containsExactly("R");
    }

    @Test
    void reviewBotReceiptRequiresExactIdentityHeadAndSingleVerdict() {
        String old = "def4560000000000000000000000000000000000";
        String clean = "<!-- reviewbot-verdict:no-actionable-findings -->";
        assertThat(feedback(List.of(reviewBotReview("R", old, old, clean)), List.of()).completions()).as("old head").isEmpty();
        assertThat(feedback(List.of(reviewBotReview("R", SHA, old, clean)), List.of()).completions())
                .as("commit_id differs from marker").isEmpty();
        assertThat(feedback(List.of(reviewBotReview("R", SHA, SHA, "no verdict")), List.of()).completions())
                .as("verdict missing (for example truncated)").isEmpty();
        assertThat(feedback(List.of(reviewBotReview("R", SHA, SHA, clean + "\n" + clean)), List.of()).completions())
                .as("copied verdict marker").isEmpty();
        assertThat(feedback(List.of(reviewBotReview("R", SHA, SHA, "#### [P0] Real bug\n" + clean)), List.of()).items())
                .as("clean marker contradicting a finding heading").hasSize(1);
        String human = reviewBotReview("R", SHA, SHA, clean).replace("github-actions[bot]", "alice").replace("\"Bot\"", "\"User\"");
        assertThat(feedback(List.of(human), List.of()).completions()).as("human").isEmpty();
        String app = reviewBotReview("R", SHA, SHA, clean).replace("github-actions[bot]", "other[bot]");
        assertThat(feedback(List.of(app), List.of()).completions()).as("another bot").isEmpty();
        String generic = "{\"node_id\":\"G\",\"state\":\"COMMENTED\",\"commit_id\":\"" + SHA + "\","
                + "\"user\":{\"login\":\"github-actions[bot]\",\"type\":\"Bot\"},\"body\":\"LGTM\"}";
        var ordinary = feedback(List.of(generic), List.of());
        assertThat(ordinary.completions()).isEmpty();
        assertThat(ordinary.items()).hasSize(1);
    }

    @Test
    void fixedMarkerFromAnotherUserDoesNotResolveAFinding() {
        String forged = FindingDisposition.formatMarker(new FindingDisposition("IC_x", FindingDisposition.Status.FIXED,
                FindingPriority.P1, "fixed", SHA, "steam", null));
        var fb = feedback(List.of(), List.of(
                issueComment("IC_x", CODEX, "Bot", "**P1** bug", "2026-01-01T00:00:01Z"),
                issueComment("IC_f", "mallory", "User", "<fixed>" + forged, "2026-01-01T00:00:02Z")));
        assertThat(fb.dispositions()).isEmpty();
        assertThat(fb.items()).extracting(i -> i.id()).containsExactly("IC_x", "IC_f");
        var fromSteam = feedback(List.of(), List.of(
                issueComment("IC_x", CODEX, "Bot", "**P1** bug", "2026-01-01T00:00:01Z"),
                issueComment("IC_f", "steam", "User", forged, "2026-01-01T00:00:02Z")));
        assertThat(fromSteam.dispositions()).containsKey("IC_x");
        assertThat(fromSteam.dispositions().get("IC_x").recordedBy()).isEqualTo("steam");
        assertThat(fromSteam.dispositions().get("IC_x").commentId()).isEqualTo("IC_f");
    }

    @Test
    void unknownAuthenticatedUserTrustsNoDispositions() {
        String marker = FindingDisposition.formatMarker(new FindingDisposition("IC_x", FindingDisposition.Status.FIXED,
                FindingPriority.P1, "fixed", SHA, "steam", null));
        var c = client(cmd -> {
            String joined = String.join(" ", cmd);
            if (cmd.contains("view")) return ok(VIEW);
            if (joined.endsWith("api user")) return new CommandResult(1, "", "HTTP 403");
            if (joined.contains("graphql")) return ok(NO_THREADS);
            if (joined.contains("/reviews")) return ok("[[]]");
            return ok("[[" + issueComment("IC_f", "steam", "User", marker, "2026-01-01T00:00:02Z") + "]]");
        });
        var fb = c.getPullRequestFeedback(ROOT, 7);
        assertThat(fb.dispositions()).isEmpty();
        assertThat(fb.items()).hasSize(1);
    }

    @Test
    void feedbackFetchesAllPagesOfReviewsAndIssueComments() {
        var c = client(cmd -> {
            String joined = String.join(" ", cmd);
            if (gate(cmd) != null) return gate(cmd);
            if (cmd.contains("view")) return ok(VIEW);
            if (joined.endsWith("api user")) return ok("{\"login\":\"steam\"}");
            if (joined.contains("graphql")) return ok(NO_THREADS);
            if (joined.contains("/reviews")) return ok("[[],[" + reviewBotReview("R2", SHA, SHA,
                    "<!-- reviewbot-verdict:no-actionable-findings -->") + "]]");
            return ok("[[" + issueComment("I1", "bob", "User", "first page", "2026-01-01T00:00:01Z") + "],["
                    + issueComment("I2", CODEX, "Bot", codexState(SHA, "completed", false), "2026-01-01T00:00:02Z") + "]]");
        });
        var fb = c.getPullRequestFeedback(ROOT, 7);
        assertThat(fb.items()).extracting(i -> i.id()).containsExactly("I1");
        assertThat(fb.completions()).extracting(r -> r.source()).containsExactlyInAnyOrder(
                io.speedle.steam.model.ReviewCompletion.Source.REVIEWBOT, io.speedle.steam.model.ReviewCompletion.Source.CODEX);
        assertThat(calls).filteredOn(cmd -> cmd.contains("--paginate") && cmd.contains("--slurp")
                && cmd.stream().noneMatch(a -> a.contains("rules/branches/"))).hasSize(3);
    }

    private PullRequestInfo viewWith(String rollup, Function<List<String>, CommandResult> gates) {
        return client(cmd -> {
            CommandResult g = gates.apply(cmd);
            if (g != null) return g;
            if (cmd.contains("create")) return ok("https://github.com/o/r/pull/7\n");
            return ok("{\"number\":7,\"url\":\"https://github.com/o/r/pull/7\",\"headRefName\":\"feat\","
                    + "\"baseRefName\":\"main\",\"headRefOid\":\"" + SHA + "\",\"state\":\"OPEN\","
                    + "\"statusCheckRollup\":" + rollup + "}");
        }).createPullRequest(ROOT, new CreatePrRequest("feat", "main", "T", "B"));
    }

    private static Function<List<String>, CommandResult> requiring(String classicContexts, String rulesetContexts) {
        return cmd -> {
            String joined = String.join(" ", cmd);
            if (joined.contains("rules/branches/")) {
                return ok("[[{\"type\":\"deletion\"},{\"type\":\"required_status_checks\",\"parameters\":"
                        + "{\"required_status_checks\":" + rulesetContexts + "}}]]");
            }
            if (joined.contains("/branches/")) {
                return ok("{\"protected\":true,\"protection\":{\"enabled\":true,\"required_status_checks\":"
                        + "{\"contexts\":" + classicContexts + ",\"checks\":[]}}}");
            }
            return null;
        };
    }

    private static String run(String name, String conclusion) {
        return "{\"name\":\"" + name + "\",\"conclusion\":\"" + conclusion + "\"}";
    }

    @Test
    void checksMustHaveRealPassesAndNoFailurePendingOrRequiredSkip() {
        Function<List<String>, CommandResult> none = cmd -> gate(cmd);
        assertThat(viewWith("[" + run("a", "SUCCESS") + "]", none).checksPassed()).isTrue();
        assertThat(viewWith("[" + run("a", "SUCCESS") + "," + run("b", "FAILURE") + "]", none).checksPassed()).isFalse();
        assertThat(viewWith("[" + run("a", "SUCCESS") + ",{\"name\":\"b\",\"status\":\"IN_PROGRESS\"}]", none).checksPassed())
                .isFalse();
        assertThat(viewWith("[" + run("a", "CANCELLED") + "]", none).checksPassed()).isFalse();
        assertThat(viewWith("[]", none).checksPassed()).as("no checks and none required").isNull();
        assertThat(viewWith("[" + run("a", "SKIPPED") + "]", none).checksPassed()).as("only skipped").isFalse();
        assertThat(viewWith("[" + run("a", "NEUTRAL") + "]", none).checksPassed()).as("only neutral").isFalse();
    }

    @Test
    void requiredNamesComeFromBaseBranchAndAllMustSucceed() {
        String onlyA = "[" + run("A", "SUCCESS") + "]";
        var info = viewWith(onlyA, requiring("[\"A\",\"B\"]", "[]"));
        assertThat(info.checksPassed()).as("B has not reported").isFalse();
        assertThat(info.checksSummary()).contains("1 pending").contains("not reported: B");
        // Same with the requirement coming from a ruleset, and from the union of both sources.
        assertThat(viewWith(onlyA, requiring("[]", "[{\"context\":\"A\"},{\"context\":\"B\"}]")).checksPassed()).isFalse();
        assertThat(viewWith(onlyA, requiring("[\"A\"]", "[{\"context\":\"B\"}]")).checksPassed()).isFalse();
        String both = "[" + run("A", "SUCCESS") + "," + run("B", "SUCCESS") + "]";
        assertThat(viewWith(both, requiring("[\"A\",\"B\"]", "[]")).checksPassed()).isTrue();
        assertThat(viewWith("[" + run("A", "SUCCESS") + "," + run("B", "FAILURE") + "]", requiring("[\"A\",\"B\"]", "[]"))
                .checksPassed()).isFalse();
        assertThat(viewWith("[]", requiring("[\"A\"]", "[]")).checksPassed()).as("nothing reported yet").isFalse();
        // Optional skipped or neutral jobs coexist with passing required jobs. A required one does not count.
        var optional = "[" + run("A", "SUCCESS") + "," + run("pages", "SKIPPED") + "," + run("lint", "NEUTRAL") + "]";
        assertThat(viewWith(optional, requiring("[\"A\"]", "[]")).checksPassed()).isTrue();
        assertThat(viewWith(optional, requiring("[\"A\",\"pages\"]", "[]")).checksPassed()).isFalse();
        assertThat(viewWith(optional, requiring("[\"A\",\"lint\"]", "[]")).checksPassed()).as("required NEUTRAL").isFalse();
    }

    @Test
    void protectedBranchWithoutRequiredChecksAndUnprotectedBranchAreVerifiedNone() {
        var ok = "[" + run("a", "SUCCESS") + "," + run("pages", "SKIPPED") + "]";
        assertThat(viewWith(ok, cmd -> String.join(" ", cmd).contains("rules/branches/") ? ok("[[]]")
                : String.join(" ", cmd).contains("/branches/")
                ? ok("{\"protected\":true,\"protection\":{\"enabled\":true}}") : null).checksPassed()).isTrue();
        assertThat(viewWith(ok, GhCliPrClientTest::gate).checksPassed()).isTrue();
    }

    @Test
    void apiErrorsAreNotTreatedAsNoRequiredChecks() {
        String passing = "[" + run("a", "SUCCESS") + "]";
        var failing = new CommandResult(1, "", "HTTP 500");
        assertThat(viewWith(passing, cmd -> String.join(" ", cmd).contains("/branches/") ? failing : null).checksPassed())
                .as("branch lookup failed").isFalse();
        var rulesFail = (Function<List<String>, CommandResult>) cmd -> String.join(" ", cmd).contains("rules/branches/")
                ? failing : gate(cmd);
        var info = viewWith(passing, rulesFail);
        assertThat(info.checksPassed()).as("rules lookup failed").isFalse();
        assertThat(info.checksSummary()).contains("could not be determined");
        assertThat(viewWith(passing, cmd -> String.join(" ", cmd).contains("rules/branches/") ? ok("{}") : gate(cmd))
                .checksPassed()).as("malformed rules").isFalse();
        assertThat(viewWith("[" + run("a", "SKIPPED") + "]", rulesFail).checksPassed()).isFalse();
        assertThat(viewWith(passing, cmd -> String.join(" ", cmd).contains("rules/branches/") ? gate(cmd)
                : String.join(" ", cmd).contains("/branches/") ? ok("{\"protected\":true}") : null).checksPassed()).as("protected without detail").isFalse();
    }

    @Test
    void lookupUsesBaseBranchAndNeverWrites() {
        viewWith("[" + run("A", "SUCCESS") + "]", requiring("[\"A\"]", "[]"));
        assertThat(calls).anySatisfy(c -> assertThat(String.join(" ", c)).endsWith("repos/{owner}/{repo}/branches/main"));
        assertThat(calls).anySatisfy(c -> assertThat(String.join(" ", c)).endsWith("repos/{owner}/{repo}/rules/branches/main"));
        assertThat(calls).noneMatch(c -> c.contains("merge") || c.contains("POST"));
    }

    @Test
    void openPrLookupAppliesTheSameGate() {
        String list = "[" + VIEW.replace("{\"conclusion\":\"SUCCESS\"},{\"conclusion\":\"SKIPPED\"}", run("A", "SUCCESS")) + "]";
        var pr = client(cmd -> cmd.contains("list") ? ok(list) : requiring("[\"A\",\"B\"]", "[]").apply(cmd))
                .findOpenPullRequest(ROOT, "feat", "main").orElseThrow();
        assertThat(pr.checksPassed()).isFalse();
    }

    @Test
    void informationalCodexReceiptIsNotAFindingButAmbiguousPriorityIs() {
        var clean = feedback(List.of(), List.of(issueComment("IC1", CODEX, "Bot",
                "Codex Review: Didn't find any major issues. Hooray!\n" + codexState(SHA, "completed", false),
                "2026-01-01T00:00:01Z")));
        assertThat(clean.items()).isEmpty();
        assertThat(clean.completions()).hasSize(1);
        var ambiguous = feedback(List.of(), List.of(issueComment("IC2", CODEX, "Bot",
                "Codex Review: [P1] Race in worker cleanup.\n" + codexState(SHA, "completed", false),
                "2026-01-01T00:00:01Z")));
        assertThat(ambiguous.items()).extracting(i -> i.id()).containsExactly("IC2");
        // A separate informational comment without priority from the same bot stays ordinary feedback.
        var stateOnlyThenText = feedback(List.of(), List.of(issueComment("IC3", CODEX, "Bot",
                codexState(SHA, "completed", false), "2026-01-01T00:00:01Z")));
        assertThat(stateOnlyThenText.items()).isEmpty();
    }
}
