package io.speedle.steam.patrol;

import io.speedle.steam.agent.TerminalText;

public record PatrolFinding(Severity severity, String category, String subject, String message,
                            String suggestedAction) {
    public enum Severity { CRITICAL, WARN, INFO }

    /** Bound for every field that can carry untrusted text, above all GitHub PR titles. */
    private static final int MAX_LENGTH = 160;

    public PatrolFinding {
        category = singleLine(category);
        subject = singleLine(subject);
        message = singleLine(message);
        suggestedAction = singleLine(suggestedAction);
    }

    /**
     * Strips Unicode format characters (bidi overrides, zero-width joiners and spaces, BOM, soft
     * hyphens) so an untrusted PR title cannot reorder or hide text, then escapes any remaining
     * control characters and caps the length of both text and JSON output.
     */
    private static String singleLine(String text) {
        String safe = TerminalText.sanitize(withoutFormatCharacters(text))
                .replace("\n", "\\n").replace("\t", "\\t");
        return truncate(safe);
    }

    private static String withoutFormatCharacters(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(text.length());
        text.codePoints()
                .filter(cp -> Character.getType(cp) != Character.FORMAT)
                .forEach(out::appendCodePoint);
        return out.toString();
    }

    private static String truncate(String text) {
        if (text.codePointCount(0, text.length()) <= MAX_LENGTH) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, MAX_LENGTH - 3)) + "...";
    }
}
