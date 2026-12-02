package io.speedle.steam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

@JsonIgnoreProperties(ignoreUnknown = true)
public record PullRequestFeedback(
        PullRequestInfo pr,
        List<PrFeedbackItem> items,
        Map<String, FindingDisposition> dispositions,
        String fingerprint,
        List<ReviewCompletion> completions
) {
    private static final ObjectMapper JSON = new ObjectMapper();

    public PullRequestFeedback {
        Objects.requireNonNull(pr, "pr");
        items = items == null ? List.of() : List.copyOf(items);
        dispositions = dispositions == null ? Map.of() : Map.copyOf(dispositions);
        completions = completions == null ? List.of() : List.copyOf(completions);
        if (fingerprint == null || fingerprint.isBlank()) {
            fingerprint = computeFingerprint(pr, items, dispositions, completions);
        }
    }

    /** Feedback without verified official-review completion evidence, so it can never satisfy that gate. */
    public PullRequestFeedback(PullRequestInfo pr, List<PrFeedbackItem> items,
                               Map<String, FindingDisposition> dispositions, String fingerprint) {
        this(pr, items, dispositions, fingerprint, List.of());
    }

    public static String computeFingerprint(
            PullRequestInfo pr, List<PrFeedbackItem> items, Map<String, FindingDisposition> dispositions
    ) {
        return computeFingerprint(pr, items, dispositions, List.of());
    }

    public static String computeFingerprint(
            PullRequestInfo pr, List<PrFeedbackItem> items, Map<String, FindingDisposition> dispositions,
            List<ReviewCompletion> completions
    ) {
        // A JSON array provides unambiguous boundaries. Sorting makes paging and arrival order immaterial.
        List<String> sortedItems = items.stream().map(PullRequestFeedback::encode).sorted().toList();
        List<String> sortedCompletions = completions.stream().map(PullRequestFeedback::encode).sorted().toList();
        String snapshot = sortedCompletions.isEmpty()
                ? encode(new Object[] {pr.headSha(), sortedItems, new TreeMap<>(dispositions)})
                : encode(new Object[] {pr.headSha(), sortedItems, new TreeMap<>(dispositions), sortedCompletions});
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(snapshot.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static String encode(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not encode PR feedback", e);
        }
    }
}
