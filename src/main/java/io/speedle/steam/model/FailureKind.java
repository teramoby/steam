package io.speedle.steam.model;

/**
 * Normalized failure taxonomy used for circuit-breaking and automatic CLI failover.
 */
public enum FailureKind {
    NONE(false, false, 0),
    RATE_LIMITED(true, true, 90),
    QUOTA_EXHAUSTED(true, true, 1800),
    AUTH_REQUIRED(true, true, 3600),
    MODEL_UNAVAILABLE(true, false, 0),
    TIMEOUT(true, false, 0),
    UNAVAILABLE(true, true, 300),
    EXECUTION_ERROR(true, false, 0),
    CONFIGURATION_ERROR(true, false, 0),
    REVIEW_OUTPUT_REDACTED(true, false, 0),
    /** The calling thread was interrupted, so the run was cancelled rather than failed. */
    CANCELLED(false, false, 0);

    private final boolean failoverEligible;
    private final boolean cooldownEligible;
    private final long defaultCooldownSeconds;

    FailureKind(boolean failoverEligible, boolean cooldownEligible, long defaultCooldownSeconds) {
        this.failoverEligible = failoverEligible;
        this.cooldownEligible = cooldownEligible;
        this.defaultCooldownSeconds = defaultCooldownSeconds;
    }

    public boolean isFailoverEligible() {
        return failoverEligible;
    }

    public boolean isCooldownEligible() {
        return cooldownEligible;
    }

    public long defaultCooldownSeconds() {
        return defaultCooldownSeconds;
    }
}
