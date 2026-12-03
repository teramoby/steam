package io.speedle.steam.patrol;

import io.speedle.steam.agent.TerminalText;

public record PatrolFinding(Severity severity, String category, String subject, String message,
                            String suggestedAction) {
    public enum Severity { CRITICAL, WARN, INFO }

    public PatrolFinding {
        category = singleLine(category);
        subject = singleLine(subject);
        message = singleLine(message);
        suggestedAction = singleLine(suggestedAction);
    }

    private static String singleLine(String text) {
        return TerminalText.sanitize(text).replace("\n", "\\n").replace("\t", "\\t");
    }
}
