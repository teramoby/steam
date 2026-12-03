package io.speedle.steam.merge;

/** A reviewed local branch and its position-independent scheduling attributes. */
public record MergeQueueItem(
        String id, String branch, String baseBranch, String reviewedHeadSha, String reviewedPatchId,
        boolean priority, boolean held, String holdReason, long enqueuedAtEpochSec, String summary
) {
    MergeQueueItem withPriority(boolean value) {
        return new MergeQueueItem(id, branch, baseBranch, reviewedHeadSha, reviewedPatchId,
                value, held, holdReason, enqueuedAtEpochSec, summary);
    }

    MergeQueueItem withHold(boolean value, String reason) {
        return new MergeQueueItem(id, branch, baseBranch, reviewedHeadSha, reviewedPatchId,
                priority, value, reason, enqueuedAtEpochSec, summary);
    }
}
