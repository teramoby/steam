package io.speedle.steam.pr;

import static org.assertj.core.api.Assertions.assertThat;

import io.speedle.steam.model.CoordinatorDecision;
import io.speedle.steam.model.CoordinatorDecision.CoordinatorPrReview;
import io.speedle.steam.model.CoordinatorDecision.PrReviewFinding;
import io.speedle.steam.model.FindingDisposition;
import io.speedle.steam.model.FindingDisposition.Status;
import io.speedle.steam.model.FindingPriority;
import io.speedle.steam.model.PrFeedbackItem;
import io.speedle.steam.model.PrFeedbackItem.SourceType;
import io.speedle.steam.model.PullRequestFeedback;
import io.speedle.steam.model.PullRequestInfo;
import io.speedle.steam.pr.PrReadinessEvaluator.ReadinessInput;
import io.speedle.steam.pr.PrReadinessEvaluator.ReadinessResult;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class PrReadinessEvaluatorTest {
    private static final String SHA = "abc123";
    private final PrReadinessEvaluator evaluator = new PrReadinessEvaluator();

    private static PullRequestInfo pr(String sha) {
        return new PullRequestInfo(7, "https://github.com/o/r/pull/7", "feat", "main", sha, "OPEN", true, "ok");
    }

    private static PrFeedbackItem item(String id, FindingPriority priority, boolean resolved) {
        return new PrFeedbackItem(id, SourceType.INLINE_THREAD, "alice", "body " + id, "A.java", 3, "T_" + id,
                resolved, priority, SHA, "2026-01-01T00:00:00Z");
    }

    private static FindingDisposition disp(String id, Status status, String reason) {
        return new FindingDisposition(id, status, FindingPriority.P3, reason, SHA, "steam", "c1");
    }

    private static PullRequestFeedback feedback(String sha, List<PrFeedbackItem> items,
                                                Map<String, FindingDisposition> dispositions) {
        java.util.ArrayList<PrFeedbackItem> all = new java.util.ArrayList<>(items);
        java.util.HashMap<String, FindingDisposition> disp = new java.util.HashMap<>(dispositions);
        boolean hasBot = all.stream().anyMatch(item ->
                (item.sourceType() == SourceType.CODEX || item.sourceType() == SourceType.GITHUB_REVIEWER)
                        && sha.equalsIgnoreCase(item.commitSha()));
        if (!hasBot) {
            String botId = "bot-" + sha;
            all.add(new PrFeedbackItem(botId, SourceType.CODEX, "chatgpt-codex-connector[bot]",
                    "Official Codex review", null, null, null, true, FindingPriority.P3, sha, null));
            disp.putIfAbsent(botId, new FindingDisposition(botId, Status.FIXED, FindingPriority.P3,
                    "Official bot review present for the current head.", sha, "bot", null));
        }
        return new PullRequestFeedback(pr(sha), all, disp, null);
    }

    private static CoordinatorPrReview approved() {
        return new CoordinatorPrReview(CoordinatorDecision.APPROVED, "ok", Map.of(), Map.of(), List.of());
    }

    private ReadinessResult eval(PullRequestFeedback fb, CoordinatorPrReview review) {
        return evaluator.evaluate(new ReadinessInput("claude", "codex", true, SHA, review, SHA, fb, fb));
    }

    @Test
    void readyWhenNoFindingsAndAllApproved() {
        ReadinessResult r = eval(feedback(SHA, List.of(), Map.of()), approved());
        assertThat(r.ready()).isTrue();
        assertThat(r.needsReassessment()).isFalse();
        assertThat(r.blockingReasons()).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(FindingPriority.class)
    void anyUnresolvedPriorityBlocks(FindingPriority p) {
        ReadinessResult r = eval(feedback(SHA, List.of(item("f1", p, false)), Map.of()), approved());
        assertThat(r.ready()).isFalse();
        assertThat(r.unresolvedFindings()).extracting(PrFeedbackItem::id).containsExactly("f1");
    }

    @Test
    void unresolvedP3BlocksDespiteResolvedThreadPassingCiAndApproval() {
        PullRequestFeedback fb = feedback(SHA, List.of(item("f1", FindingPriority.P3, true)), Map.of());
        assertThat(fb.pr().checksPassed()).isTrue();
        ReadinessResult r = eval(fb, approved());
        assertThat(r.ready()).isFalse();
        assertThat(r.unresolvedFindings()).hasSize(1);
    }

    @Test
    void untriagedFindingBlocks() {
        ReadinessResult r = eval(feedback(SHA, List.of(item("f1", null, true)), Map.of()), approved());
        assertThat(r.ready()).isFalse();
        assertThat(r.untriagedFindings()).extracting(PrFeedbackItem::id).containsExactly("f1");
    }

    @Test
    void coordinatorTriageSuppliesPriorityButStillNeedsDisposition() {
        CoordinatorPrReview review = new CoordinatorPrReview(CoordinatorDecision.APPROVED, "ok",
                Map.of("f1", FindingPriority.P2), Map.of(), List.of());
        ReadinessResult r = eval(feedback(SHA, List.of(item("f1", null, false)), Map.of()), review);
        assertThat(r.untriagedFindings()).isEmpty();
        assertThat(r.unresolvedFindings()).hasSize(1);
        assertThat(r.ready()).isFalse();
    }

    @Test
    void priorityFromAnEarlierTriageSurvivesInTheVerifiedDisposition() {
        List<PrFeedbackItem> items = List.of(item("f1", null, false));
        var disposition = disp("f1", Status.FIXED, null);
        var fb = feedback(SHA, items, Map.of("f1", disposition));
        assertThat(eval(fb, approved()).ready()).isTrue();

        var rejected = new CoordinatorPrReview(CoordinatorDecision.APPROVED, "ok",
                Map.of(), Map.of("f1", "The fix does not cover this path"), List.of());
        assertThat(eval(fb, rejected).untriagedFindings()).containsExactlyElementsOf(items);
        assertThat(eval(fb, rejected).ready()).isFalse();
    }

    @Test
    void coordinatorTriageOverridesTheOriginalPriority() {
        var fb = feedback(SHA, List.of(item("f1", FindingPriority.P1, true)), Map.of());
        var review = new CoordinatorPrReview(CoordinatorDecision.APPROVED, "",
                Map.of("f1", FindingPriority.P2), Map.of(), List.of());
        assertThat(eval(fb, review).blockingReasons()).containsExactly("P2 finding f1 needs a valid disposition.");
    }

    @Test
    void fixedDispositionResolves() {
        ReadinessResult r = eval(feedback(SHA, List.of(item("f1", FindingPriority.P0, false)),
                Map.of("f1", disp("f1", Status.FIXED, null))), approved());
        assertThat(r.ready()).isTrue();
    }

    @Test
    void inapplicableDispositionRequiresReason() {
        List<PrFeedbackItem> items = List.of(item("f1", FindingPriority.P1, false));
        assertThat(eval(feedback(SHA, items, Map.of("f1", disp("f1", Status.INAPPLICABLE, "not reachable"))),
                approved()).ready()).isTrue();
        assertThat(eval(feedback(SHA, items, Map.of("f1", disp("f1", Status.INAPPLICABLE, "  "))),
                approved()).ready()).isFalse();
        assertThat(eval(feedback(SHA, items, Map.of("f1", disp("f1", Status.INAPPLICABLE, null))),
                approved()).ready()).isFalse();
    }

    @Test
    void rejectedDispositionBlocks() {
        CoordinatorPrReview review = new CoordinatorPrReview(CoordinatorDecision.APPROVED, "ok", Map.of(),
                Map.of("f1", "reason is weak"), List.of());
        ReadinessResult r = eval(feedback(SHA, List.of(item("f1", FindingPriority.P2, false)),
                Map.of("f1", disp("f1", Status.FIXED, null))), review);
        assertThat(r.ready()).isFalse();
        assertThat(r.unresolvedFindings()).hasSize(1);
    }

    @Test
    void coordinatorNewFindingsAndNonApprovalBlock() {
        PullRequestFeedback fb = feedback(SHA, List.of(), Map.of());
        CoordinatorPrReview withNew = new CoordinatorPrReview(CoordinatorDecision.APPROVED, "ok", Map.of(), Map.of(),
                List.of(new PrReviewFinding("n1", FindingPriority.P3, "A.java", 1, "nit")));
        assertThat(eval(fb, withNew).ready()).isFalse();
        for (CoordinatorDecision d : CoordinatorDecision.values()) {
            if (d != CoordinatorDecision.APPROVED) {
                assertThat(eval(fb, new CoordinatorPrReview(d, "x", null, null, null)).ready()).isFalse();
            }
        }
        assertThat(eval(fb, null).ready()).isFalse();
    }

    @Test
    void selfReviewRejectedCaseInsensitively() {
        PullRequestFeedback fb = feedback(SHA, List.of(), Map.of());
        assertThat(evaluator.evaluate(new ReadinessInput("Codex", "codex", true, SHA, approved(), SHA, fb, fb))
                .ready()).isFalse();
        assertThat(evaluator.evaluate(new ReadinessInput(" ", "codex", true, SHA, approved(), SHA, fb, fb))
                .ready()).isFalse();
    }

    @Test
    void crossReviewMustBeApprovedForReviewedHead() {
        PullRequestFeedback fb = feedback(SHA, List.of(), Map.of());
        assertThat(evaluator.evaluate(new ReadinessInput("claude", "codex", false, SHA, approved(), SHA, fb, fb))
                .ready()).isFalse();
        assertThat(evaluator.evaluate(new ReadinessInput("claude", "codex", true, "old", approved(), SHA, fb, fb))
                .ready()).isFalse();
    }

    @Test
    void newHeadShaRequiresReassessment() {
        PullRequestFeedback reviewed = feedback(SHA, List.of(), Map.of());
        PullRequestFeedback latest = feedback("def456", List.of(), Map.of());
        ReadinessResult r = evaluator.evaluate(
                new ReadinessInput("claude", "codex", true, SHA, approved(), SHA, reviewed, latest));
        assertThat(r.ready()).isFalse();
        assertThat(r.needsReassessment()).isTrue();
    }

    @Test
    void newFeedbackItemRequiresReassessment() {
        PullRequestFeedback reviewed = feedback(SHA, List.of(), Map.of());
        PullRequestFeedback latest = feedback(SHA, List.of(item("late", FindingPriority.P3, false)), Map.of());
        assertThat(reviewed.fingerprint()).isNotEqualTo(latest.fingerprint());
        ReadinessResult r = evaluator.evaluate(
                new ReadinessInput("claude", "codex", true, SHA, approved(), SHA, reviewed, latest));
        assertThat(r.ready()).isFalse();
        assertThat(r.needsReassessment()).isTrue();
    }

    @Test
    void fingerprintIsDeterministicAndOrderIndependent() {
        PrFeedbackItem a = item("a", FindingPriority.P1, false);
        PrFeedbackItem b = item("b", FindingPriority.P2, false);
        assertThat(feedback(SHA, List.of(a, b), Map.of()).fingerprint())
                .isEqualTo(feedback(SHA, List.of(b, a), Map.of()).fingerprint());
        assertThat(feedback(SHA, List.of(a), Map.of()).fingerprint())
                .isNotEqualTo(feedback("other", List.of(a), Map.of()).fingerprint());
    }

    @Test
    void dispositionMarkerRoundTripsAndPriorityParses() {
        FindingDisposition d = disp("f1", Status.INAPPLICABLE, "uses --> arrows <b>");
        String comment = "Human text\n" + FindingDisposition.formatMarker(d);
        assertThat(FindingDisposition.parseMarker(comment)).contains(d);
        assertThat(FindingPriority.parseFromText("[P0] boom")).contains(FindingPriority.P0);
        assertThat(FindingPriority.parseFromText("P2: nit")).contains(FindingPriority.P2);
        assertThat(FindingPriority.parseFromText("![P1 Badge](x)")).contains(FindingPriority.P1);
        assertThat(FindingPriority.parseFromText("no marker")).isEmpty();
        assertThat(Stream.of("a").count()).isEqualTo(1);
    }

    @Test
    void ciMustPassBeforeMerge() {
        PullRequestInfo failing = new PullRequestInfo(7, "https://github.com/o/r/pull/7", "feat", "main", SHA, "OPEN",
                false, "1 failed");
        PullRequestFeedback fb = new PullRequestFeedback(failing, List.of(), Map.of(), null);
        ReadinessResult r = eval(fb, approved());
        assertThat(r.ready()).isFalse();
        assertThat(r.blockingReasons()).anyMatch(s -> s.contains("CI checks"));
    }

    @Test
    void officialCurrentHeadBotReviewIsRequired() {
        PullRequestFeedback fb = new PullRequestFeedback(pr(SHA), List.of(), Map.of(), null);
        ReadinessResult r = eval(fb, approved());
        assertThat(r.ready()).isFalse();
        assertThat(r.blockingReasons()).anyMatch(s -> s.contains("ReviewBot") || s.contains("Codex"));
    }
}
