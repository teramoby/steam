package io.speedle.steam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Persistent circuit-breaker entry when an LLM CLI hits quota, rate limits, or auth errors.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CooldownEntry(
        String agentId,
        FailureKind kind,
        String reason,
        long triggeredAtEpochSec,
        long untilEpochSec
) {
    public boolean isActive(long nowEpochSec) {
        return untilEpochSec > nowEpochSec;
    }

    public long remainingSeconds(long nowEpochSec) {
        return Math.max(0L, untilEpochSec - nowEpochSec);
    }
}
