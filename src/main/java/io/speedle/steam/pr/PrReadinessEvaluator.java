package io.speedle.steam.pr;

import io.speedle.steam.model.CoordinatorDecision;
import io.speedle.steam.model.CoordinatorDecision.CoordinatorPrReview;
import io.speedle.steam.model.FindingDisposition;
import io.speedle.steam.model.FindingPriority;
import io.speedle.steam.model.PrFeedbackItem;
import io.speedle.steam.model.PullRequestFeedback;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class PrReadinessEvaluator {
    public record ReadinessInput(
            String authorAgentId,
            String crossReviewerAgentId,
            boolean crossReviewApproved,
            String crossReviewedHeadSha,
            CoordinatorPrReview coordinatorReview,
            String coordinatorReviewedHeadSha,
            PullRequestFeedback reviewedFeedback,
            PullRequestFeedback latestFeedback
    ) {}

    public record ReadinessResult(
            boolean ready,
            boolean needsReassessment,
            List<String> blockingReasons,
            List<PrFeedbackItem> unresolvedFindings,
            List<PrFeedbackItem> untriagedFindings
    ) {
        public ReadinessResult {
            blockingReasons = List.copyOf(blockingReasons);
            unresolvedFindings = List.copyOf(unresolvedFindings);
            untriagedFindings = List.copyOf(untriagedFindings);
        }
    }

    public ReadinessResult evaluate(ReadinessInput input) {
        List<String> reasons = new ArrayList<>();
        List<PrFeedbackItem> unresolved = new ArrayList<>();
        List<PrFeedbackItem> untriaged = new ArrayList<>();
        String author = input.authorAgentId();
        String reviewer = input.crossReviewerAgentId();
        if (isBlank(author) || isBlank(reviewer)) {
            reasons.add("Author and cross-reviewer identities are required.");
        } else if (author.strip().equalsIgnoreCase(reviewer.strip())) {
            reasons.add("Self-review is forbidden. An independent cross-reviewer must approve.");
        }

        PullRequestFeedback reviewed = input.reviewedFeedback();
        String head = reviewed == null ? null : reviewed.pr().headSha();
        if (isBlank(head)) {
            reasons.add("The reviewed PR head SHA is required.");
        }
        if (!input.crossReviewApproved() || !Objects.equals(head, input.crossReviewedHeadSha())) {
            reasons.add("Cross-review approval is required for the reviewed PR head.");
        }
        CoordinatorPrReview coordinator = input.coordinatorReview();
        if (coordinator == null || coordinator.decision() != CoordinatorDecision.APPROVED
                || !Objects.equals(head, input.coordinatorReviewedHeadSha())) {
            reasons.add("Coordinator approval is required for the reviewed PR head.");
        }
        if (reviewed != null && !"OPEN".equalsIgnoreCase(reviewed.pr().state())) {
            reasons.add("The pull request must be open to merge.");
        }
        if (reviewed != null && !Boolean.TRUE.equals(reviewed.pr().checksPassed())) {
            reasons.add("CI checks must pass for the reviewed PR head before merge.");
        }
        if (reviewed != null && !hasOfficialBotReview(reviewed, head)) {
            reasons.add("An official current-head ReviewBot or Codex review is required before merge.");
        }
        Map<String, FindingPriority> triaged = coordinator == null ? Map.of() : coordinator.triagedPriorities();
        Map<String, String> rejected = coordinator == null ? Map.of() : coordinator.rejectedDispositions();
        if (coordinator != null && !coordinator.newFindings().isEmpty()) {
            reasons.add("The Coordinator reported new findings.");
        }
        if (!rejected.isEmpty()) {
            reasons.add("The Coordinator rejected finding dispositions.");
        }

        if (reviewed != null) {
            for (PrFeedbackItem item : reviewed.items()) {
                String id = item.id();
                FindingPriority priority = id == null ? null : triaged.get(id);
                FindingDisposition disposition = id == null ? null : reviewed.dispositions().get(id);
                if (priority == null) {
                    priority = item.priority();
                }
                if (priority == null && disposition != null && !rejected.containsKey(id)) {
                    priority = disposition.priority();
                }
                if (priority == null) {
                    untriaged.add(item);
                    reasons.add("Finding " + id + " needs a priority.");
                } else if (!isResolved(id, disposition, rejected)) {
                    unresolved.add(item);
                    reasons.add(priority + " finding " + id + " needs a valid disposition.");
                }
            }
        }

        PullRequestFeedback latest = input.latestFeedback();
        boolean needsReassessment = reviewed == null || latest == null || feedbackChanged(reviewed, latest);
        if (needsReassessment) {
            reasons.add("Review the latest PR head and feedback before merging.");
        }
        return new ReadinessResult(reasons.isEmpty(), needsReassessment, reasons, unresolved, untriaged);
    }

    private static boolean isResolved(String id, FindingDisposition disposition, Map<String, String> rejected) {
        return disposition != null && id.equals(disposition.findingId()) && !rejected.containsKey(id)
                && (disposition.status() == FindingDisposition.Status.FIXED && !isBlank(disposition.commitSha())
                || (disposition.status() == FindingDisposition.Status.INAPPLICABLE && !isBlank(disposition.reason())));
    }

    private static boolean feedbackChanged(PullRequestFeedback reviewed, PullRequestFeedback latest) {
        return reviewed.pr().number() != latest.pr().number()
                || !Objects.equals(reviewed.pr().headSha(), latest.pr().headSha())
                || !reviewed.fingerprint().equals(latest.fingerprint())
                || !reviewed.dispositions().equals(latest.dispositions())
                || !new HashSet<>(reviewed.completions()).equals(new HashSet<>(latest.completions()))
                || reviewed.items().size() != latest.items().size()
                || !new HashSet<>(reviewed.items()).equals(new HashSet<>(latest.items()));
    }

    /** Only verified structured completion records for the exact current head count. */
    private static boolean hasOfficialBotReview(PullRequestFeedback feedback, String head) {
        if (isBlank(head)) {
            return false;
        }
        return feedback.completions().stream().anyMatch(completion -> completion.source() != null
                && head.equalsIgnoreCase(completion.commitSha()));
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
