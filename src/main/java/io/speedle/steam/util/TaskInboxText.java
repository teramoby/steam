package io.speedle.steam.util;

import io.speedle.steam.agent.TerminalText;
import io.speedle.steam.orchestrator.TaskInboxStore.InboxStatus;
import java.nio.file.Path;
import java.util.List;

/** Shared terminal rendering for the CLI and REPL inbox commands. */
public final class TaskInboxText {
    private TaskInboxText() {}

    public static String sent(int sequence, Path path) {
        return TerminalText.sanitize("Sent directive #" + sequence + " to " + path);
    }

    public static String withdrawn(String taskId, int sequence, boolean alreadyWithdrawn) {
        return TerminalText.sanitize((alreadyWithdrawn ? "Directive #" + sequence + " was already withdrawn for "
                : "Withdrew directive #" + sequence + " for ") + taskId);
    }

    public static String format(String runId, List<InboxStatus> statuses) {
        StringBuilder text = new StringBuilder("Run ").append(runId).append('\n');
        if (statuses.isEmpty()) text.append("No task inboxes (0 pending).\n");
        for (InboxStatus status : statuses) {
            text.append(status.taskId()).append(" (").append(status.pending().size()).append(" pending")
                    .append(status.withdrawn().isEmpty() ? "" : ", " + status.withdrawn().size() + " withdrawn")
                    .append(status.closed() ? ", closed" : "").append(") — ")
                    .append(status.inboxPath()).append('\n');
            for (var message : status.messages()) {
                var ack = status.acks().get(message.sequence());
                text.append("  ").append(message.sequence()).append(". ").append(message.timestampUtc()).append(' ')
                        .append(message.instruction()).append(" [");
                if (ack != null) {
                    text.append("ACK ").append(ack.timestampText()).append(' ').append(ack.summary());
                } else if (status.isWithdrawn(message.sequence())) {
                    text.append("WITHDRAWN");
                } else {
                    text.append("PENDING");
                }
                text.append("]\n");
            }
        }
        return TerminalText.sanitize(text.toString());
    }
}
