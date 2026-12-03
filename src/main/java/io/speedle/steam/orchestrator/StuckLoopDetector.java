package io.speedle.steam.orchestrator;

import java.util.Locale;

/**
 * Detects repeated identical failure / review-feedback signatures across task rounds.
 *
 * <p>Default threshold: {@code 2} consecutive identical normalized signatures triggers
 * {@link Action#OFFER_GUIDANCE}. The same signature again after guidance was issued triggers
 * {@link Action#ESCALATE} so the orchestrator can halt instead of burning remaining review rounds.
 */
public final class StuckLoopDetector {
    public enum Action {
        /** Signature is new or has not yet reached the repeat threshold. */
        CONTINUE,
        /** Same issue repeated enough times; orchestrator should request one guided retry. */
        OFFER_GUIDANCE,
        /** Same issue persisted after guidance; orchestrator should halt cleanly. */
        ESCALATE
    }

    private final int repeatThreshold;
    private String lastSignature = "";
    private int consecutive;
    private boolean guidanceIssued;

    public StuckLoopDetector() {
        this(2);
    }

    public StuckLoopDetector(int repeatThreshold) {
        this.repeatThreshold = Math.max(1, repeatThreshold);
    }

    public Action evaluate(String rawFeedback) {
        String signature = normalize(rawFeedback);
        if (signature.isEmpty()) {
            return Action.CONTINUE;
        }
        if (signature.equals(lastSignature)) {
            consecutive++;
        } else {
            lastSignature = signature;
            consecutive = 1;
            guidanceIssued = false;
        }
        if (consecutive < repeatThreshold) {
            return Action.CONTINUE;
        }
        if (!guidanceIssued) {
            return Action.OFFER_GUIDANCE;
        }
        return Action.ESCALATE;
    }

    public void markGuidanceIssued() {
        guidanceIssued = true;
    }

    public boolean guidanceIssued() {
        return guidanceIssued;
    }

    public int consecutiveCount() {
        return consecutive;
    }

    public String lastSignature() {
        return lastSignature;
    }

    public void reset() {
        lastSignature = "";
        consecutive = 0;
        guidanceIssued = false;
    }

    /**
     * Normalizes whitespace, case, and volatile hex/SHA-like tokens plus standalone numbers so
     * transient ids do not defeat stuck detection.
     */
    public static String normalize(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String s = raw.trim().toLowerCase(Locale.ROOT);
        s = s.replaceAll("\\s+", " ");
        // UUID form before generic hex so dashed UUIDs normalize as a single token
        s = s.replaceAll(
                "\\b[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}\\b",
                "<id>");
        // Long hex sequences (git SHAs, uuids without dashes) → placeholder
        s = s.replaceAll("\\b[a-f0-9]{7,}\\b", "<id>");
        // Standalone integers (line numbers, ports, counts) → placeholder
        s = s.replaceAll("\\b\\d+\\b", "<n>");
        return s.trim();
    }
}
