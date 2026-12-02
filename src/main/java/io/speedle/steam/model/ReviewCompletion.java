package io.speedle.steam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Authenticated evidence that an official automated reviewer finished reviewing one exact commit.
 * It is derived from the structured completion record of the bot, never from free-form feedback.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ReviewCompletion(Source source, String commitSha, String actor, String evidenceId, String createdAt) {
    public enum Source { REVIEWBOT, CODEX }
}
