package io.speedle.steam.model;

import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

public enum FindingPriority {
    P0, P1, P2, P3;

    private static final Pattern MARKER = Pattern.compile(
            "\\[(P[0-3])\\]|\\b(P[0-3])\\s*:|!\\[(P[0-3])\\s+Badge\\]"
                    + "|\\b(?:priority|label)[\"']?\\s*[:=/]\\s*[\"']?(P[0-3])\\b"
                    + "|\\A\\s*(P[0-3])\\s*\\z",
            Pattern.CASE_INSENSITIVE);

    /** Returns the most urgent explicit priority if the text contains several markers. */
    public static Optional<FindingPriority> parseFromText(String text) {
        if (text == null) {
            return Optional.empty();
        }
        var matcher = MARKER.matcher(text);
        FindingPriority priority = null;
        while (matcher.find()) {
            for (int group = 1; group <= matcher.groupCount(); group++) {
                String token = matcher.group(group);
                if (token != null) {
                    FindingPriority candidate = valueOf(token.toUpperCase(Locale.ROOT));
                    if (priority == null || candidate.compareTo(priority) < 0) {
                        priority = candidate;
                    }
                }
            }
        }
        return Optional.ofNullable(priority);
    }
}
