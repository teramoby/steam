package io.speedle.steam.model;

/**
 * Runtime discovery and circuit-breaker health snapshot of an LLM CLI tool.
 */
public record AgentHealth(
        AgentSpec spec,
        String resolvedPath,
        String version,
        boolean installed,
        CooldownEntry cooldown
) {
    public boolean isHealthy(long nowEpochSec) {
        return spec.enabled()
                && installed
                && resolvedPath != null
                && !resolvedPath.isBlank()
                && (cooldown == null || !cooldown.isActive(nowEpochSec));
    }
}
