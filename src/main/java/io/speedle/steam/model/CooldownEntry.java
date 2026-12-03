package io.speedle.steam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Persistent circuit-breaker entry when an LLM CLI hits quota, rate limits, or auth errors.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CooldownEntry(
        String agentId,
        FailureKind kind,
        String reason,
        long triggeredAtEpochSec,
        long untilEpochSec,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        String model
) {
    public CooldownEntry(String agentId, FailureKind kind, String reason, long triggeredAtEpochSec, long untilEpochSec) {
        this(agentId, kind, reason, triggeredAtEpochSec, untilEpochSec, null);
    }

    public boolean isModelLevel() {
        return model != null;
    }

    public boolean isActive(long nowEpochSec) {
        return untilEpochSec > nowEpochSec;
    }

    public long remainingSeconds(long nowEpochSec) {
        return Math.max(0L, untilEpochSec - nowEpochSec);
    }
}
